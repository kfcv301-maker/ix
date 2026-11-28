package com.admin.common.shop;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

@Slf4j
@Component
public class EpayGateway {
    public static final String NOTIFY_PATH = "/api/v1/shop/epay/notify";
    private static final String SIGNATURE = "SHA256withRSA";
    private static final Set<String> PAYMENT_TYPES = Set.of("alipay", "wxpay");
    private final Settings settings;

    public EpayGateway(Environment environment) {
        settings = readSettings(environment);
    }

    public boolean configured() {
        return settings != null;
    }

    String merchant() {
        return settings.pid();
    }

    Checkout checkout(String orderId, String name, String amount, long nowSeconds) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("pid", settings.pid());
        fields.put("out_trade_no", orderId);
        fields.put("name", name);
        fields.put("money", amount);
        fields.put("notify_url", settings.origin() + NOTIFY_PATH);
        fields.put("return_url", settings.origin() + "/shop");
        fields.put("timestamp", Long.toString(nowSeconds));
        if (!settings.type().isEmpty()) fields.put("type", settings.type());
        try {
            fields.put("sign", sign(fields, settings.privateKey()));
            fields.put("sign_type", "RSA");
            return new Checkout(settings.submitUrl(), Map.copyOf(fields));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("支付签名不可用", e);
        }
    }

    boolean verify(Map<String, String> fields) {
        if (!configured() || !"RSA".equals(fields.get("sign_type"))
                || !merchant().equals(fields.get("pid"))
                || !PAYMENT_TYPES.contains(fields.getOrDefault("type", ""))
                || (!settings.type().isEmpty() && !settings.type().equals(fields.get("type")))) return false;
        String currency = fields.get("currency");
        if (currency != null && !"CNY".equals(currency)) return false;
        String encoded = fields.getOrDefault("sign", "");
        if (encoded.length() < 256 || encoded.length() > 1500) return false;
        try {
            Signature signature = Signature.getInstance(SIGNATURE);
            signature.initVerify(settings.platformKey());
            signature.update(canonical(fields).getBytes(StandardCharsets.UTF_8));
            return signature.verify(Base64.getDecoder().decode(encoded));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    static String sign(Map<String, String> fields, PrivateKey key) throws GeneralSecurityException {
        Signature signature = Signature.getInstance(SIGNATURE);
        signature.initSign(key);
        signature.update(canonical(fields).getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(signature.sign());
    }

    private static String canonical(Map<String, String> fields) {
        return new TreeMap<>(fields).entrySet().stream()
                .filter(e -> !"sign".equals(e.getKey()) && !"sign_type".equals(e.getKey()) && !e.getValue().isEmpty())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("&"));
    }

    private static Settings readSettings(Environment env) {
        if (!"true".equalsIgnoreCase(env.getProperty("EPAY_ENABLED", "false").trim())) return null;
        try {
            URI gateway = httpsUri(env.getRequiredProperty("EPAY_GATEWAY_URL"));
            URI origin = httpsUri(env.getRequiredProperty("EPAY_PUBLIC_ORIGIN"));
            if (!gateway.getRawPath().matches("(?:/[A-Za-z0-9_-]+)*/?")
                    || !rootPath(origin)) {
                throw new IllegalArgumentException("支付网关基址或面板原点无效");
            }
            String pid = env.getRequiredProperty("EPAY_PID").trim();
            String type = env.getProperty("EPAY_PAYMENT_TYPE", "").trim();
            if (!pid.matches("[0-9]{1,32}") || (!type.isEmpty() && !PAYMENT_TYPES.contains(type))) {
                throw new IllegalArgumentException("商户号或渠道无效");
            }
            var factory = KeyFactory.getInstance("RSA");
            PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(
                    decodeKey(env.getRequiredProperty("EPAY_MERCHANT_PRIVATE_KEY"), "PRIVATE KEY")));
            PublicKey platformKey = factory.generatePublic(new X509EncodedKeySpec(
                    decodeKey(env.getRequiredProperty("EPAY_PLATFORM_PUBLIC_KEY"), "PUBLIC KEY")));
            RSAKey merchantRsa = (RSAKey) privateKey;
            RSAKey platformRsa = (RSAKey) platformKey;
            if (merchantRsa.getModulus().bitLength() < 2048 || platformRsa.getModulus().bitLength() < 2048
                    || merchantRsa.getModulus().equals(platformRsa.getModulus())) {
                throw new IllegalArgumentException("要求不同的 2048 位或更高 RSA 密钥");
            }
            return new Settings(withoutSlash(gateway.toASCIIString()) + "/api/pay/submit",
                    withoutSlash(origin.toASCIIString()), pid, type, privateKey, platformKey);
        } catch (GeneralSecurityException | IllegalArgumentException | IllegalStateException e) {
            log.warn("易支付配置不完整或无效，购买入口保持关闭");
            return null;
        }
    }

    private static URI httpsUri(String value) {
        URI uri = URI.create(value.trim());
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPath().contains("&") || uri.getPath().contains("\\") || !uri.equals(uri.normalize())) {
            throw new IllegalArgumentException("支付配置需要固定 HTTPS 地址");
        }
        return uri;
    }

    private static String withoutSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static boolean rootPath(URI uri) {
        return uri.getPath().isEmpty() || "/".equals(uri.getPath());
    }

    private static byte[] decodeKey(String encoded, String kind) {
        String value = encoded.replace("\\n", "\n")
                .replace("-----BEGIN " + kind + "-----", "")
                .replace("-----END " + kind + "-----", "")
                .replaceAll("\\s", "");
        if (value.length() > 16_384) throw new IllegalArgumentException("支付密钥长度无效");
        return Base64.getDecoder().decode(value);
    }

    private record Settings(String submitUrl, String origin, String pid, String type,
                            PrivateKey privateKey, PublicKey platformKey) {}
    public record Checkout(String action, Map<String, String> fields) {}
}
