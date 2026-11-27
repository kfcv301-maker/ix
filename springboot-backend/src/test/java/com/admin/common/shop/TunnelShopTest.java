package com.admin.common.shop;

import com.admin.controller.EpayShopController;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TunnelShopTest {
    private static KeyPair merchant;
    private static KeyPair platform;
    private JdbcTemplate jdbc;
    private TunnelShop shop;
    private MockEnvironment config;
    private MutableClock clock;
    private TunnelShop.Product product;

    @BeforeAll
    static void generateKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        merchant = generator.generateKeyPair();
        platform = generator.generateKeyPair();
    }

    @BeforeEach
    void init() {
        config = new MockEnvironment()
                .withProperty("EPAY_ENABLED", "true")
                .withProperty("EPAY_GATEWAY_URL", "https://pay.example.invalid/epay")
                .withProperty("EPAY_PUBLIC_ORIGIN", "https://panel.example.invalid/")
                .withProperty("EPAY_PID", "10001")
                .withProperty("EPAY_MERCHANT_PRIVATE_KEY", encode(merchant.getPrivate().getEncoded()))
                .withProperty("EPAY_PLATFORM_PUBLIC_KEY", encode(platform.getPublic().getEncoded()));
        JdbcDataSource data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(data);
        jdbc.execute("CREATE TABLE \u0060user\u0060(id INT PRIMARY KEY, role_id INT, status INT)");
        jdbc.execute("CREATE TABLE tunnel(id INT PRIMARY KEY, owner_user_id INT, status INT, name VARCHAR(96))");
        jdbc.execute("CREATE TABLE tunnel_entry_domain (id INT PRIMARY KEY,tunnel_id INT,is_default INT,status INT)");
        jdbc.execute("""
                CREATE TABLE user_tunnel (
                    id INT AUTO_INCREMENT PRIMARY KEY,user_id INT,tunnel_id INT,num INT,flow BIGINT,
                    in_flow BIGINT,out_flow BIGINT,flow_reset_time BIGINT,exp_time BIGINT,status INT,
                    entry_address_mode VARCHAR(16),tls_policy VARCHAR(16),allow_udp INT,
                    protocol_sync_pending INT,protocol_policy_revision BIGINT,
                    UNIQUE(user_id,tunnel_id))
                """);
        jdbc.update("INSERT INTO \u0060user\u0060 VALUES(1,0,1),(2,2,1),(3,1,1),(4,2,0)");
        jdbc.update("INSERT INTO tunnel VALUES(10,NULL,1,'共享隧道'),(11,2,1,'私有隧道'),(12,NULL,0,'停用隧道'),(13,NULL,1,'无默认域名')");
        jdbc.update("INSERT INTO tunnel_entry_domain VALUES(1,10,1,1),(2,11,1,1),(3,12,1,1),(4,13,0,1)");
        clock = new MutableClock();
        shop = new TunnelShop(jdbc, new DataSourceTransactionManager(data), new EpayGateway(config), clock);
        shop.initializeTables();
        assertDoesNotThrow(shop::initializeTables);
        product = shop.save(input(null, 10, 2500, true));
    }

    @Test
    void disabledOrIncompleteGatewayHasNoCheckout() {
        assertFalse(new EpayGateway(new MockEnvironment()).configured());
        assertFalse(new EpayGateway(new MockEnvironment().withProperty("EPAY_ENABLED", "true")).configured());
        config.setProperty("EPAY_GATEWAY_URL", "http://pay.example.invalid");
        assertFalse(new EpayGateway(config).configured());
        config.setProperty("EPAY_GATEWAY_URL", "https://pay.example.invalid");
        config.setProperty("EPAY_PLATFORM_PUBLIC_KEY", encode(merchant.getPublic().getEncoded()));
        assertFalse(new EpayGateway(config).configured());
    }

    @Test
    void storefrontFulfillsOnlySharedActiveTunnelWithDefaultDomain() {
        assertEquals(1, shop.catalog().products().size());
        assertEquals(List.of(new TunnelShop.SellableTunnel(10, "共享隧道")), shop.adminCatalog().tunnels());
        assertThrows(IllegalArgumentException.class, () -> shop.save(input(null, 11, 100, true)));
        assertThrows(IllegalArgumentException.class, () -> shop.save(input(null, 11, 100, false)));
        assertThrows(IllegalArgumentException.class, () -> shop.save(input(null, 12, 100, true)));
        assertThrows(IllegalArgumentException.class, () -> shop.save(input(null, 13, 100, true)));
        assertThrows(IllegalArgumentException.class, () -> shop.createOrder(1, product.id(), null));
        assertThrows(IllegalArgumentException.class, () -> shop.createOrder(4, product.id(), null));
        jdbc.update("UPDATE tunnel_entry_domain SET status=0 WHERE tunnel_id=10");
        assertTrue(shop.catalog().products().isEmpty());
        assertTrue(shop.adminCatalog().tunnels().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> shop.createOrder(2, product.id(), null));
    }

    @Test
    void checkoutUsesConfiguredHttpsAndSignedServerQuote() throws Exception {
        var result = shop.createOrder(2, product.id(), null);
        assertEquals("https://pay.example.invalid/epay/api/pay/submit", result.checkout().action());
        var fields = result.checkout().fields();
        assertEquals("https://panel.example.invalid" + EpayGateway.NOTIFY_PATH, fields.get("notify_url"));
        assertEquals("https://panel.example.invalid/shop", fields.get("return_url"));
        assertEquals("25.00", fields.get("money"));
        assertEquals("RSA", fields.get("sign_type"));
        assertFalse(fields.containsKey("key"));
        String canonical = "money=25.00&name=测试商品&notify_url=https://panel.example.invalid" + EpayGateway.NOTIFY_PATH
                + "&out_trade_no=" + result.order().id() + "&pid=10001&return_url=https://panel.example.invalid/shop"
                + "&timestamp=" + clock.instant().getEpochSecond();
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(merchant.getPublic());
        verifier.update(canonical.getBytes(StandardCharsets.UTF_8));
        assertTrue(verifier.verify(Base64.getDecoder().decode(fields.get("sign"))));
    }

    @Test
    void serializedCheckoutForSameTunnelReusesOneQuote() throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        Callable<TunnelShop.Purchase> purchase = () -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test coordination failed");
            return shop.createOrder(2, product.id(), null);
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = pool.submit(purchase);
            var two = pool.submit(purchase);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(one.get(10, TimeUnit.SECONDS).order().id(), two.get(10, TimeUnit.SECONDS).order().id());
        }
        assertEquals(1, shop.orders(2).size());
        assertTrue(shop.orders(3).isEmpty());
        shop.save(input(product.id(), 10, 9000, true));
        assertThrows(IllegalArgumentException.class, () -> shop.createOrder(2, product.id(), 9000));
        assertThrows(IllegalArgumentException.class, () -> shop.createOrder(3, product.id(), 2500));
        assertEquals(2500, shop.createOrder(2, product.id(), 2500).order().amountFen());
        assertTrue(shop.orders(3).isEmpty());
        var alternative = shop.save(input(null, 10, 1500, true));
        assertThrows(IllegalArgumentException.class, () -> shop.createOrder(2, alternative.id(), null));
    }

    @Test
    void onlyVerifiedMerchantAmountAndStateGrantAScopedEntitlement() throws Exception {
        var order = shop.createOrder(2, product.id(), null).order();
        var callback = notification(order, "gateway-0001");
        callback.put("sign_type", "MD5");
        assertFalse(shop.applyVerifiedNotification(callback));
        var wrongAmount = notification(order, "gateway-0001");
        wrongAmount.put("money", "1.00");
        resign(wrongAmount);
        assertFalse(shop.applyVerifiedNotification(wrongAmount));
        var wrongMerchant = notification(order, "gateway-0001");
        wrongMerchant.put("pid", "998081");
        resign(wrongMerchant);
        assertFalse(shop.applyVerifiedNotification(wrongMerchant));
        var wrongCurrency = notification(order, "gateway-0001");
        wrongCurrency.put("currency", "USD");
        resign(wrongCurrency);
        assertFalse(shop.applyVerifiedNotification(wrongCurrency));
        var invalidState = notification(order, "gateway-0001");
        invalidState.put("trade_status", "WAIT_BUYER_PAY");
        resign(invalidState);
        assertFalse(shop.applyVerifiedNotification(invalidState));
        assertEquals(0L, grants(2));

        // The quote survives a price change and a storefront pause while it is already at the gateway.
        shop.save(input(product.id(), 10, 6500, false));
        assertTrue(shop.applyVerifiedNotification(notification(order, "gateway-0001")));
        assertTrue(shop.applyVerifiedNotification(notification(order, "gateway-0001")));
        assertFalse(shop.applyVerifiedNotification(notification(order, "gateway-0002")));
        assertEquals(1L, grants(2));
        assertEquals("PAID", shop.orders(2).getFirst().state());
        assertEquals("DEFAULT", jdbc.queryForObject("SELECT entry_address_mode FROM user_tunnel WHERE user_id=2", String.class));
        assertEquals(30L, jdbc.queryForObject("SELECT flow FROM user_tunnel WHERE user_id=2", Long.class));
        assertEquals(2, jdbc.queryForObject("SELECT num FROM user_tunnel WHERE user_id=2", Integer.class));
        assertEquals(clock.millis() + Duration.ofDays(7).toMillis(),
                jdbc.queryForObject("SELECT exp_time FROM user_tunnel WHERE user_id=2", Long.class));
        assertEquals(2, jdbc.queryForObject("SELECT role_id FROM \u0060user\u0060 WHERE id=2", Integer.class));
    }

    @Test
    void formCallbackAcknowledgesOnlyCommittedDelivery() throws Exception {
        var order = shop.createOrder(2, product.id(), null).order();
        var callback = notification(order, "gateway-http");
        var mvc = MockMvcBuilders.standaloneSetup(new EpayShopController(shop)).build();
        var duplicateMoney = post(EpayGateway.NOTIFY_PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED);
        callback.forEach(duplicateMoney::param);
        duplicateMoney.param("money", "1.00");
        mvc.perform(duplicateMoney).andExpect(status().isBadRequest()).andExpect(content().string("fail"));
        assertEquals(0L, grants(2));

        var valid = post(EpayGateway.NOTIFY_PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED);
        callback.forEach(valid::param);
        mvc.perform(valid).andExpect(status().isOk()).andExpect(content().string("success"));
        assertEquals(1L, grants(2));
    }

    @Test
    void aDelayedCallbackCanStillHonorASignedInWindowPayment() throws Exception {
        var order = shop.createOrder(2, product.id(), null).order();
        clock.now = clock.now.plus(Duration.ofMinutes(25));
        var callback = notification(order, "gateway-delayed");
        callback.put("endtime", "2026-11-27 09:08:00");
        resign(callback);
        assertTrue(shop.applyVerifiedNotification(callback));
        assertEquals(1L, grants(2));
        assertEquals("PAID", shop.orders(2).getFirst().state());
    }

    @Test
    void onePlatformTradeCannotGrantTwoOrders() throws Exception {
        var first = shop.createOrder(2, product.id(), null).order();
        var second = shop.createOrder(3, product.id(), null).order();
        assertTrue(shop.applyVerifiedNotification(notification(first, "gateway-unique")));
        assertFalse(shop.applyVerifiedNotification(notification(second, "gateway-unique")));
        assertEquals(0L, grants(3));
        assertEquals("PENDING", shop.orders(3).getFirst().state());
    }

    @Test
    void manualGrantAndLatePaymentAreReviewedWithoutOverwritingAccess() throws Exception {
        var order = shop.createOrder(2, product.id(), null).order();
        jdbc.update("INSERT INTO user_tunnel (user_id,tunnel_id,flow,num) VALUES (2,10,400,80)");
        assertTrue(shop.applyVerifiedNotification(notification(order, "gateway-manual")));
        assertTrue(shop.applyVerifiedNotification(notification(order, "gateway-manual")));
        assertEquals("REVIEW", shop.orders(2).getFirst().state());
        assertEquals("EXISTING_GRANT", shop.allOrders().getFirst().reviewReason());
        assertEquals(400L, jdbc.queryForObject("SELECT flow FROM user_tunnel WHERE user_id=2", Long.class));

        var late = shop.createOrder(3, product.id(), null).order();
        Map<String, String> earlyNotification = notification(late, "gateway-early");
        clock.now = clock.now.plus(Duration.ofMinutes(16));
        assertEquals("EXPIRED", shop.orders(3).getFirst().state());
        assertTrue(shop.applyVerifiedNotification(notification(late, "gateway-late")));
        assertEquals(0L, grants(3));
        assertEquals("ORDER_EXPIRED", shop.allOrders().stream().filter(o -> o.userId() == 3).findFirst().orElseThrow().reviewReason());
        assertFalse(shop.applyVerifiedNotification(earlyNotification));
    }

    @Test
    void disabledBuyerOrRemovedDefaultDomainCannotBeGrantedByCallback() throws Exception {
        var disabled = shop.createOrder(2, product.id(), null).order();
        var domainRemoved = shop.createOrder(3, product.id(), null).order();
        jdbc.update("UPDATE \u0060user\u0060 SET status=0 WHERE id=2");
        jdbc.update("UPDATE tunnel_entry_domain SET status=0 WHERE tunnel_id=10");
        assertTrue(shop.applyVerifiedNotification(notification(disabled, "gateway-disabled")));
        assertTrue(shop.applyVerifiedNotification(notification(domainRemoved, "gateway-removed")));
        assertEquals(0L, grants(2));
        assertEquals(0L, grants(3));
        assertEquals("REVIEW", shop.orders(2).getFirst().state());
        assertEquals("REVIEW", shop.orders(3).getFirst().state());
    }

    private long grants(int buyer) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_tunnel WHERE user_id=?", Long.class, buyer);
    }

    private Map<String, String> notification(TunnelShop.OrderView order, String trade) throws Exception {
        var result = new HashMap<>(Map.of("pid", "10001", "out_trade_no", order.id(), "trade_no", trade,
                "type", "alipay", "money", "25.00", "trade_status", "TRADE_SUCCESS",
                "timestamp", Long.toString(clock.instant().getEpochSecond()), "sign_type", "RSA"));
        resign(result);
        return result;
    }

    private static void resign(Map<String, String> fields) throws Exception {
        fields.put("sign", EpayGateway.sign(fields, platform.getPrivate()));
    }

    private static TunnelShop.ProductInput input(String id, int tunnel, int amount, boolean enabled) {
        return new TunnelShop.ProductInput(id, tunnel, "测试商品", amount, 7, 30L, 2, enabled);
    }

    private static String encode(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-27T01:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
