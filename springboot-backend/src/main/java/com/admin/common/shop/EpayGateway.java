package com.admin.common.shop;

import com.alibaba.fastjson2.JSON;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

@Slf4j
@Component
public class EpayGateway {
    public static final String NOTIFY_PATH = "/api/v1/shop/epay/notify";
    private static final String RSA_SIGNATURE = "SHA256withRSA";

    enum Protocol {
        V1("MD5", "/submit.php", Set.of("alipay", "wxpay", "qqpay")),
        V2("RSA", "/api/pay/submit", Set.of("alipay", "wxpay"));

        final String signType;
        final String submitPath;
        final Set<String> channels;

        Protocol(String signType, String submitPath, Set<String> channels) {
            this.signType = signType;
            this.submitPath = submitPath;
            this.channels = channels;
        }

        static Protocol parse(String value) {
            if (value == null || value.isBlank() || "V2".equalsIgnoreCase(value)) return V2;
            if ("V1".equalsIgnoreCase(value)) return V1;
            throw new IllegalArgumentException("请选择支持的易支付版本");
        }
    }

    private final State environment;
    private final EpaySettingsStore store;
    private volatile State cached;

    public EpayGateway(Environment environment) {
        this(environment, null);
    }

    @Autowired
    EpayGateway(Environment environment, EpaySettingsStore store) {
        this.environment = readEnvironment(environment);
        this.store = store;
    }

    public boolean configured() {
        return checkoutSettings() != null;
    }

    Settings checkoutSettings() {
        State state = current();
        return state.enabled() ? state.settings() : null;
    }

    OrderVerifier legacyVerifier() {
        // Previously deployed versions could issue only RSA orders.
        Settings settings = environment.settings();
        return settings == null || settings.protocol() != Protocol.V2 ? null : settings.verifier();
    }

    public GatewayStatus status() {
        return view(current());
    }

    public GatewayStatus save(Setup input) {
        if (store == null || !store.ready()) throw new IllegalArgumentException("支付设置存储暂不可用");
        if (input == null || input.revision() == null || input.revision() < 0 || input.enabled() == null) {
            throw new IllegalArgumentException("请重新加载支付设置");
        }
        State previous = current();
        if (input.revision() != previous.revision()) throw new IllegalArgumentException("支付设置已更新，请重新加载");
        Protocol protocol = Protocol.parse(input.protocol());
        Settings old = previous.settings();
        if (old != null && old.protocol() != protocol) old = null;
        String merchantKey = blank(input.merchantKey()) && old != null ? old.merchantKey() : input.merchantKey();
        String privateKey = blank(input.merchantPrivateKey()) && old != null && old.privateKey() != null
                ? encode(old.privateKey().getEncoded()) : input.merchantPrivateKey();
        String platformKey = blank(input.platformPublicKey()) && old != null && old.platformKey() != null
                ? encode(old.platformKey().getEncoded()) : input.platformPublicKey();
        Settings settings = parse(protocol, input.gatewayUrl(), input.publicOrigin(), input.merchantId(),
                input.paymentType(), merchantKey, privateKey, platformKey);
        var saved = new Saved(input.enabled(), protocol.name(), settings.gatewayUrl(), settings.origin(), settings.pid(),
                settings.type(), settings.merchantKey(),
                settings.privateKey() == null ? null : encode(settings.privateKey().getEncoded()),
                settings.platformKey() == null ? null : encode(settings.platformKey().getEncoded()));
        if (!store.save(previous.revision(), JSON.toJSONString(saved))) {
            throw new IllegalArgumentException("支付设置已更新，请重新加载");
        }
        State updated = new State(previous.revision() + 1, input.enabled(), "panel", settings);
        cached = updated;
        return view(updated);
    }

    private State current() {
        if (store == null) return environment;
        if (!store.ready()) return new State(0, false, "unavailable", null);
        EpaySettingsStore.Stored stored = store.read();
        if (stored.payload() == null) return environment;
        State saved = cached;
        if (saved != null && saved.revision() == stored.revision()) return saved;
        try {
            Saved row = JSON.parseObject(store.decryptSecret(stored.payload()), Saved.class);
            Settings settings = parse(Protocol.parse(row.protocol()), row.gatewayUrl(), row.publicOrigin(),
                    row.merchantId(), row.paymentType(), row.merchantKey(), row.merchantPrivateKey(), row.platformPublicKey());
            saved = new State(stored.revision(), row.enabled(), "panel", settings);
        } catch (RuntimeException invalid) {
            log.warn("已保存的易支付设置无法读取，购买入口保持关闭");
            saved = new State(stored.revision(), false, "panel", null);
        }
        cached = saved;
        return saved;
    }

    private GatewayStatus view(State state) {
        Settings settings = state.settings();
        return new GatewayStatus(state.revision(), state.source(), store != null && store.ready(),
                state.enabled() && settings != null, settings == null ? "V1" : settings.protocol().name(),
                settings == null ? "" : settings.gatewayUrl(), settings == null ? "" : settings.origin(),
                settings == null ? "" : settings.pid(), settings == null ? "" : settings.type(),
                settings != null && settings.merchantKey() != null, settings != null && settings.privateKey() != null,
                settings != null && settings.platformKey() != null,
                settings == null ? "" : settings.origin() + NOTIFY_PATH);
    }

    String storeOrderKey(OrderVerifier verifier) {
        if (verifier.protocol() == Protocol.V2) return verifier.verificationKey();
        return store.encryptSecret(verifier.verificationKey());
    }

    OrderVerifier readOrderKey(OrderVerifier stored) {
        if (stored.protocol() == Protocol.V2) return stored;
        try {
            return new OrderVerifier(stored.protocol(), stored.merchant(), stored.channel(),
                    store.decryptSecret(stored.verificationKey()), stored.binding());
        } catch (RuntimeException unreadable) {
            log.warn("订单的易支付验签密钥无法读取");
            return null;
        }
    }

    static Checkout checkout(Settings settings, String orderId, String name, String amount, long nowSeconds) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("pid", settings.pid());
        fields.put("out_trade_no", orderId);
        fields.put("name", name.replace('&', '＆'));
        fields.put("money", amount);
        fields.put("notify_url", settings.origin() + NOTIFY_PATH);
        fields.put("return_url", settings.origin() + "/shop");
        if (settings.protocol() == Protocol.V2) fields.put("timestamp", Long.toString(nowSeconds));
        if (!settings.type().isEmpty()) fields.put("type", settings.type());
        try {
            fields.put("sign", settings.protocol() == Protocol.V1
                    ? HexFormat.of().formatHex(legacyDigest(fields, settings.merchantKey()))
                    : sign(fields, settings.privateKey()));
            fields.put("sign_type", settings.protocol().signType);
            return new Checkout(settings.gatewayUrl() + settings.protocol().submitPath, Map.copyOf(fields));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("支付签名不可用", e);
        }
    }

    static boolean verify(OrderVerifier verifier, Map<String, String> fields) {
        if (verifier == null || !verifier.protocol().signType.equals(fields.get("sign_type"))
                || !verifier.merchant().equals(fields.get("pid"))
                || !verifier.protocol().channels.contains(fields.getOrDefault("type", ""))
                || (!verifier.channel().isEmpty() && !verifier.channel().equals(fields.get("type")))) return false;
        String currency = fields.get("currency");
        if (currency != null && !"CNY".equals(currency)) return false;
        String encoded = fields.getOrDefault("sign", "");
        try {
            if (verifier.protocol() == Protocol.V1) {
                return encoded.matches("[0-9A-Fa-f]{32}") && MessageDigest.isEqual(HexFormat.of().parseHex(encoded),
                        legacyDigest(fields, verifier.verificationKey()));
            }
            if (encoded.length() < 256 || encoded.length() > 1500) return false;
            Signature signature = Signature.getInstance(RSA_SIGNATURE);
            signature.initVerify(KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(
                    decodeKey(verifier.verificationKey(), "PUBLIC KEY"))));
            signature.update(canonical(fields).getBytes(StandardCharsets.UTF_8));
            return signature.verify(Base64.getDecoder().decode(encoded));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    static String sign(Map<String, String> fields, PrivateKey key) throws GeneralSecurityException {
        Signature signature = Signature.getInstance(RSA_SIGNATURE);
        signature.initSign(key);
        signature.update(canonical(fields).getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(signature.sign());
    }

    private static byte[] legacyDigest(Map<String, String> fields, String key) throws GeneralSecurityException {
        return MessageDigest.getInstance("MD5").digest((canonical(fields) + key).getBytes(StandardCharsets.UTF_8));
    }

    private static String canonical(Map<String, String> fields) {
        return new TreeMap<>(fields).entrySet().stream()
                .filter(e -> !"sign".equals(e.getKey()) && !"sign_type".equals(e.getKey()) && !e.getValue().isEmpty())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("&"));
    }

    private static State readEnvironment(Environment env) {
        boolean enabled = "true".equalsIgnoreCase(env.getProperty("EPAY_ENABLED", "false").trim());
        String url = env.getProperty("EPAY_GATEWAY_URL");
        if (!enabled && blank(url)) return new State(0, false, "none", null);
        try {
            Settings settings = parse(Protocol.parse(env.getProperty("EPAY_PROTOCOL")), url,
                    env.getProperty("EPAY_PUBLIC_ORIGIN"), env.getProperty("EPAY_PID"),
                    env.getProperty("EPAY_PAYMENT_TYPE"), env.getProperty("EPAY_MERCHANT_KEY"),
                    env.getProperty("EPAY_MERCHANT_PRIVATE_KEY"), env.getProperty("EPAY_PLATFORM_PUBLIC_KEY"));
            return new State(0, enabled, "environment", settings);
        } catch (IllegalArgumentException invalid) {
            log.warn("易支付环境配置不完整或无效，购买入口保持关闭");
            return new State(0, false, "environment", null);
        }
    }

    private static Settings parse(Protocol protocol, String gatewayUrl, String publicOrigin, String merchantId,
                                  String channel, String merchantKey, String merchantPrivateKey, String platformKeyText) {
        URI gateway = httpsUri(gatewayUrl);
        URI origin = httpsUri(publicOrigin);
        String url = withoutSlash(gateway.toASCIIString());
        String path = withoutSlash(gateway.getRawPath());
        if (path.endsWith(protocol.submitPath)) {
            path = path.substring(0, path.length() - protocol.submitPath.length());
            url = url.substring(0, url.length() - protocol.submitPath.length());
        } else if (protocol == Protocol.V1 && path.endsWith(Protocol.V2.submitPath)) {
            throw new IllegalArgumentException("易支付 V1 请填写网关基址或 submit.php 地址");
        }
        if (!path.matches("(?:/[A-Za-z0-9_-]+)*") || !(origin.getPath().isEmpty() || "/".equals(origin.getPath()))) {
            throw new IllegalArgumentException("请填写易支付网关基址和面板公开 HTTPS 地址");
        }
        String pid = Objects.toString(merchantId, "").trim();
        String type = Objects.toString(channel, "").trim();
        if (!pid.matches("[0-9]{1,32}") || (!type.isEmpty() && !protocol.channels.contains(type))) {
            throw new IllegalArgumentException("请填写正确的商户号并选择支持的支付渠道");
        }
        String normalizedOrigin = withoutSlash(origin.toASCIIString());
        if (protocol == Protocol.V1) {
            String key = Objects.toString(merchantKey, "").trim();
            if (!key.matches("[!-~]{16,512}")) {
                throw new IllegalArgumentException("请填写网关提供的易支付 V1 商户密钥（16 至 512 个字符）");
            }
            return new Settings(protocol, url, normalizedOrigin, pid, type, key, null, null);
        }
        if (blank(merchantPrivateKey) || blank(platformKeyText)) {
            throw new IllegalArgumentException("请填写商户私钥和平台公钥");
        }
        try {
            var factory = KeyFactory.getInstance("RSA");
            PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(
                    decodeKey(merchantPrivateKey, "PRIVATE KEY")));
            PublicKey platformKey = factory.generatePublic(new X509EncodedKeySpec(
                    decodeKey(platformKeyText, "PUBLIC KEY")));
            RSAKey merchantRsa = (RSAKey) privateKey;
            RSAKey platformRsa = (RSAKey) platformKey;
            if (merchantRsa.getModulus().bitLength() < 2048 || platformRsa.getModulus().bitLength() < 2048
                    || merchantRsa.getModulus().equals(platformRsa.getModulus())) {
                throw new IllegalArgumentException("要求不同的 2048 位或更高 RSA 密钥");
            }
            return new Settings(protocol, url, normalizedOrigin, pid, type, null, privateKey, platformKey);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("请核对 RSA 商户私钥和平台公钥的格式");
        }
    }

    private static URI httpsUri(String value) {
        if (blank(value) || value.length() > 512) throw new IllegalArgumentException("请填写有效的 HTTPS 地址");
        URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("请填写有效的 HTTPS 地址");
        }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null
                || uri.getPort() == 0 || uri.getPort() > 65_535
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPath().contains("&") || uri.getPath().contains("\\") || !uri.equals(uri.normalize())) {
            throw new IllegalArgumentException("支付配置需要固定 HTTPS 地址");
        }
        return uri;
    }

    private static String withoutSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static byte[] decodeKey(String encoded, String kind) {
        if (encoded.length() > 18_000) throw new IllegalArgumentException("支付密钥长度无效");
        String value = encoded.replace("\\n", "\n")
                .replace("-----BEGIN " + kind + "-----", "")
                .replace("-----END " + kind + "-----", "")
                .replaceAll("\\s", "");
        if (value.length() > 16_384) throw new IllegalArgumentException("支付密钥长度无效");
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("请核对 RSA 密钥的格式");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String encode(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    record Settings(Protocol protocol, String gatewayUrl, String origin, String pid, String type,
                    String merchantKey, PrivateKey privateKey, PublicKey platformKey) {
        OrderVerifier verifier() {
            String key = protocol == Protocol.V1 ? merchantKey : encode(platformKey.getEncoded());
            try {
                byte[] profile = String.join("\n", protocol.name(), gatewayUrl, origin, pid, type, key)
                        .getBytes(StandardCharsets.UTF_8);
                String binding = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(profile));
                return new OrderVerifier(protocol, pid, type, key, binding);
            } catch (GeneralSecurityException unavailable) {
                throw new IllegalStateException("支付配置无法校验", unavailable);
            }
        }

        @Override public String toString() { return "EpaySettings[redacted]"; }
    }

    private record State(long revision, boolean enabled, String source, Settings settings) {}

    record Saved(boolean enabled, String protocol, String gatewayUrl, String publicOrigin, String merchantId,
                 String paymentType, String merchantKey, String merchantPrivateKey, String platformPublicKey) {
        @Override public String toString() { return "EpaySavedSettings[redacted]"; }
    }

    record OrderVerifier(Protocol protocol, String merchant, String channel, String verificationKey, String binding) {
        @Override public String toString() { return "EpayOrderVerifier[redacted]"; }
    }

    public record Setup(Long revision, Boolean enabled, String protocol, String gatewayUrl, String publicOrigin,
                        String merchantId, String paymentType, String merchantKey, String merchantPrivateKey,
                        String platformPublicKey) {
        @Override public String toString() { return "EpaySetup[redacted]"; }
    }

    public record GatewayStatus(long revision, String source, boolean configurable, boolean enabled, String protocol,
                                String gatewayUrl, String publicOrigin, String merchantId, String paymentType,
                                boolean hasMerchantKey, boolean hasMerchantPrivateKey, boolean hasPlatformPublicKey,
                                String notifyUrl) {}
    public record Checkout(String action, Map<String, String> fields) {}
}
