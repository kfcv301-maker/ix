package com.admin.common.shop;

import com.admin.common.utils.WebSocketServer;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@DependsOn("userTunnelUniquenessMigration")
public class TunnelShop {
    private static final long ORDER_LIFETIME_MS = Duration.ofMinutes(15).toMillis();
    private static final long ORDER_WINDOW_MS = Duration.ofDays(1).toMillis();
    private static final long CLOCK_SKEW_MS = Duration.ofMinutes(2).toMillis();
    private static final DateTimeFormatter PROVIDER_TIME = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private static final String PRODUCT_COLUMNS = "id,tunnel_id,name,amount_fen,duration_days,traffic_gb,forward_limit,enabled";
    private static final String ORDER_COLUMNS = "id,user_id,product_id,tunnel_id,product_name,amount_fen,duration_days,"
            + "traffic_gb,forward_limit,merchant_id,gateway_trade_no,state,review_reason,created_at,expires_at";
    private static final String SELLABLE_TUNNEL = """
            t.status=1 AND t.owner_user_id IS NULL AND EXISTS
            (SELECT 1 FROM tunnel_entry_domain d WHERE d.tunnel_id=t.id AND d.is_default=1 AND d.status=1)
            """;
    private static final RowMapper<Product> PRODUCT = (rs, i) -> new Product(
            rs.getString("id"), rs.getInt("tunnel_id"), rs.getString("name"), rs.getInt("amount_fen"),
            rs.getInt("duration_days"), rs.getLong("traffic_gb"), rs.getInt("forward_limit"), rs.getBoolean("enabled"));
    private static final RowMapper<Order> ORDER = (rs, i) -> mapOrder(rs);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final EpayGateway gateway;
    private final Clock clock;
    private volatile boolean schemaReady;

    @Autowired
    public TunnelShop(JdbcTemplate jdbc, PlatformTransactionManager manager, EpayGateway gateway) {
        this(jdbc, manager, gateway, Clock.systemUTC());
    }

    TunnelShop(JdbcTemplate jdbc, PlatformTransactionManager manager, EpayGateway gateway, Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.gateway = gateway;
        this.clock = clock;
    }

    @PostConstruct
    void initializeTables() {
        try {
            createTables();
            schemaReady = true;
        } catch (org.springframework.dao.DataAccessException unavailable) {
            log.warn("商品和订单数据库未就绪，购物功能保持关闭");
        }
    }

    private void createTables() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS relay_shop_product (
                    id CHAR(32) NOT NULL PRIMARY KEY, tunnel_id INT NOT NULL, name VARCHAR(96) NOT NULL,
                    amount_fen INT NOT NULL, duration_days INT NOT NULL, traffic_gb BIGINT NOT NULL,
                    forward_limit INT NOT NULL, enabled BOOLEAN NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS relay_shop_order (
                    id CHAR(32) NOT NULL PRIMARY KEY, user_id INT NOT NULL, product_id CHAR(32) NOT NULL,
                    tunnel_id INT NOT NULL, product_name VARCHAR(96) NOT NULL, amount_fen INT NOT NULL,
                    duration_days INT NOT NULL, traffic_gb BIGINT NOT NULL, forward_limit INT NOT NULL,
                    merchant_id VARCHAR(32) NOT NULL, gateway_trade_no VARCHAR(64) NULL,
                    state VARCHAR(16) NOT NULL, review_reason VARCHAR(40) NULL,
                    created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, paid_at BIGINT NULL,
                    CONSTRAINT uq_relay_shop_gateway_trade UNIQUE (merchant_id,gateway_trade_no),
                    KEY idx_relay_shop_order_user (user_id,created_at),
                    KEY idx_relay_shop_order_created (created_at,id),
                    KEY idx_relay_shop_order_tunnel (user_id,tunnel_id,state,expires_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS relay_shop_order_gateway (
                    order_id CHAR(32) NOT NULL PRIMARY KEY, merchant_id VARCHAR(32) NOT NULL,
                    protocol VARCHAR(8) NOT NULL, payment_type VARCHAR(16) NOT NULL,
                    verification_key TEXT NOT NULL, checkout_binding CHAR(64) NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    public Catalog catalog() {
        if (!schemaReady || !gateway.configured()) return new Catalog(false, List.of());
        var rows = jdbc.query("SELECT " + PRODUCT_COLUMNS + " FROM relay_shop_product p"
                + " WHERE p.enabled=1 AND EXISTS (SELECT 1 FROM tunnel t WHERE t.id=p.tunnel_id AND "
                + SELLABLE_TUNNEL + ") ORDER BY p.amount_fen,p.id LIMIT 100", PRODUCT);
        return new Catalog(true, rows.stream().map(Product::summary).toList());
    }

    public AdminCatalog adminCatalog() {
        if (!schemaReady) return new AdminCatalog(false, List.of(), List.of());
        List<Product> products = jdbc.query("SELECT " + PRODUCT_COLUMNS
                + " FROM relay_shop_product ORDER BY enabled DESC,amount_fen,id LIMIT 100", PRODUCT);
        List<SellableTunnel> tunnels = jdbc.query("SELECT t.id,t.name FROM tunnel t WHERE " + SELLABLE_TUNNEL
                + " ORDER BY t.name,t.id", (rs, row) -> new SellableTunnel(rs.getInt("id"), rs.getString("name")));
        return new AdminCatalog(gateway.configured(), products, tunnels);
    }

    public Product save(ProductInput input) {
        if (!schemaReady) throw reject("商品数据库未就绪，请检查后端日志");
        String name = input.name().trim();
        if (name.isEmpty() || name.indexOf('&') >= 0 || name.codePoints().anyMatch(Character::isISOControl)
                || name.getBytes(StandardCharsets.UTF_8).length > 120
                || (input.id() != null && !validId(input.id()))) throw reject("商品名称或标识无效");
        return transaction.execute(tx -> {
            String id = input.id();
            Product previous = id == null ? null : product(id);
            if (id != null && previous == null) throw reject("商品不存在");
            boolean disablingExisting = !input.enabled() && previous != null && previous.tunnelId() == input.tunnelId();
            if (!disablingExisting && !lockSellableTunnel(input.tunnelId())) {
                throw reject("请选择已启用、已设置默认入口域名的共享隧道");
            }
            if (id == null) {
                id = newId();
                jdbc.update("INSERT INTO relay_shop_product (" + PRODUCT_COLUMNS + ") VALUES (?,?,?,?,?,?,?,?)",
                        id, input.tunnelId(), name, input.amountFen(), input.durationDays(),
                        input.trafficGb(), input.forwardLimit(), input.enabled());
            } else {
                jdbc.update("""
                        UPDATE relay_shop_product
                        SET tunnel_id=?,name=?,amount_fen=?,duration_days=?,traffic_gb=?,forward_limit=?,enabled=?
                        WHERE id=?
                        """, input.tunnelId(), name, input.amountFen(), input.durationDays(),
                        input.trafficGb(), input.forwardLimit(), input.enabled(), id);
            }
            return product(id);
        });
    }

    public Purchase createOrder(int userId, String productId, Integer expectedAmountFen) {
        if (!schemaReady || !validId(productId)) throw reject("当前商品不可购买");
        EpayGateway.Settings payment = gateway.checkoutSettings();
        if (payment == null) throw reject("当前商品不可购买");
        EpayGateway.OrderVerifier verifier = payment.verifier();
        Order order = transaction.execute(tx -> {
            if (!lockActiveCustomer(userId)) throw reject("当前账号无法购买");
            Product advertised = product(productId);
            if (advertised == null || !advertised.enabled() || !lockSellableTunnel(advertised.tunnelId())) {
                throw reject("当前商品不可购买");
            }
            Product product = first(jdbc.query("SELECT " + PRODUCT_COLUMNS
                    + " FROM relay_shop_product WHERE id=? FOR UPDATE", PRODUCT, productId));
            if (product == null || !product.enabled() || product.tunnelId() != advertised.tunnelId()) {
                throw reject("当前商品不可购买");
            }
            long now = clock.millis();
            if (hasGrant(userId, product.tunnelId())) {
                throw reject("这个隧道已有授权，请联系管理员处理续期");
            }
            Order existing = first(jdbc.query("SELECT " + ORDER_COLUMNS
                            + " FROM relay_shop_order WHERE user_id=? AND tunnel_id=? AND state='PENDING'"
                            + " AND expires_at>? ORDER BY created_at DESC LIMIT 1",
                    ORDER, userId, product.tunnelId(), now));
            if (existing != null) {
                if (!product.id().equals(existing.productId()) || !verifier.merchant().equals(existing.merchant())) {
                    throw reject("这个隧道已有待付款订单，请先处理原订单");
                }
                EpayGateway.OrderVerifier previous = orderVerifier(existing.id());
                if (previous == null || !verifier.binding().equals(previous.binding())) {
                    throw reject("此订单的收款配置已变更。订单仍待确认时请联系管理员");
                }
                if (expectedAmountFen != null && expectedAmountFen != existing.amountFen()) {
                    throw reject("已有待付款订单，请从订单记录确认原金额后继续付款");
                }
                return existing;
            }
            if (expectedAmountFen != null && expectedAmountFen != product.amountFen()) {
                throw reject("商品价格已更新，请刷新后重新确认金额");
            }
            Integer recent = jdbc.queryForObject("SELECT COUNT(*) FROM relay_shop_order WHERE user_id=? AND created_at>?",
                    Integer.class, userId, now - ORDER_WINDOW_MS);
            if (recent == null || recent >= 12) throw reject("下单次数已达上限，请稍后再试");
            var created = new Order(newId(), userId, product.id(), product.tunnelId(), product.name(), product.amountFen(),
                    product.durationDays(), product.trafficGb(), product.forwardLimit(), verifier.merchant(), null,
                    "PENDING", null, now, now + ORDER_LIFETIME_MS);
            jdbc.update("INSERT INTO relay_shop_order (" + ORDER_COLUMNS
                            + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    created.id(), userId, created.productId(), created.tunnelId(), created.productName(), created.amountFen(),
                    created.durationDays(), created.trafficGb(), created.forwardLimit(), created.merchant(), null,
                    created.state(), null, created.createdAt(), created.expiresAt());
            jdbc.update("""
                    INSERT INTO relay_shop_order_gateway
                    (order_id,merchant_id,protocol,payment_type,verification_key,checkout_binding) VALUES (?,?,?,?,?,?)
                    """, created.id(), verifier.merchant(), verifier.protocol().name(), verifier.channel(),
                    gateway.storeOrderKey(verifier), verifier.binding());
            return created;
        });
        long now = clock.millis();
        return new Purchase(order.view(now), EpayGateway.checkout(payment, order.id(), order.productName(),
                BigDecimal.valueOf(order.amountFen(), 2).toPlainString(), now / 1000));
    }

    private EpayGateway.OrderVerifier orderVerifier(String orderId) {
        EpayGateway.OrderVerifier verifier = first(jdbc.query("""
                SELECT merchant_id,protocol,payment_type,verification_key,checkout_binding
                FROM relay_shop_order_gateway WHERE order_id=?
                """, (rs, row) -> new EpayGateway.OrderVerifier(EpayGateway.Protocol.valueOf(rs.getString("protocol")),
                rs.getString("merchant_id"), rs.getString("payment_type"), rs.getString("verification_key"),
                rs.getString("checkout_binding")), orderId));
        return verifier == null ? gateway.legacyVerifier() : gateway.readOrderKey(verifier);
    }

    public List<OrderView> orders(int userId) {
        if (!schemaReady) return List.of();
        long now = clock.millis();
        return jdbc.query("SELECT " + ORDER_COLUMNS
                        + " FROM relay_shop_order WHERE user_id=? ORDER BY created_at DESC,id DESC LIMIT 50", ORDER, userId)
                .stream().map(o -> o.view(now)).toList();
    }

    public List<AdminOrder> allOrders() {
        if (!schemaReady) return List.of();
        long now = clock.millis();
        return jdbc.query("SELECT " + ORDER_COLUMNS + " FROM relay_shop_order ORDER BY created_at DESC,id DESC LIMIT 100", ORDER)
                .stream().map(o -> new AdminOrder(o.id(), o.userId(), o.productId(), o.tunnelId(), o.productName(), o.amountFen(),
                        "CNY", o.view(now).state(), o.reviewReason(), o.createdAt(), o.expiresAt())).toList();
    }

    /**
     * Callback outcome is committed before the acknowledgement. An accepted late payment keeps
     * its receipt and stops automatic retries while an administrator reconciles it.
     */
    public boolean applyVerifiedNotification(Map<String, String> fields) {
        if (!schemaReady) return false;
        String id = fields.get("out_trade_no");
        String trade = fields.get("trade_no");
        String timestamp = fields.getOrDefault("timestamp", "");
        if (!validId(id) || trade == null || !trade.matches("[A-Za-z0-9_-]{1,64}")
                || !"TRADE_SUCCESS".equals(fields.get("trade_status"))) return false;
        EpayGateway.OrderVerifier verifier = orderVerifier(id);
        if (!EpayGateway.verify(verifier, fields)) return false;

        long now = clock.millis();
        // The V1 callback may omit the payment time. Treat late undated payments
        // as reviewable receipts using the time the panel first saw the callback.
        long issued;
        if (timestamp.isEmpty() && verifier.protocol() == EpayGateway.Protocol.V1) issued = now;
        else if (timestamp.matches("[0-9]{10}")) issued = Long.parseLong(timestamp) * 1000;
        else return false;
        if (issued > now + CLOCK_SKEW_MS) return false;
        Long paidAt = paidAt(fields.get("endtime"), issued);
        if (paidAt == null || paidAt > issued + CLOCK_SKEW_MS) return false;
        PaymentResult result;
        try {
            result = transaction.execute(tx -> {
                Order order = first(jdbc.query("SELECT " + ORDER_COLUMNS
                        + " FROM relay_shop_order WHERE id=? FOR UPDATE", ORDER, id));
                if (order == null || !verifier.merchant().equals(order.merchant())
                        || !sameAmount(fields.get("money"), order.amountFen()) || issued < order.createdAt() - CLOCK_SKEW_MS
                        || paidAt < order.createdAt() - CLOCK_SKEW_MS) return PaymentResult.REJECTED;
                if (order.trade() != null) {
                    return order.trade().equals(trade) ? PaymentResult.ACCEPTED : PaymentResult.REJECTED;
                }
                // Match the normal forwarding lifecycle order: lock user first, then tunnel.
                String review = null;
                if (paidAt > order.expiresAt()) review = "ORDER_EXPIRED";
                else if (!lockActiveCustomer(order.userId())) review = "ACCOUNT_UNAVAILABLE";
                else if (!lockSellableTunnel(order.tunnelId())) review = "TUNNEL_UNAVAILABLE";
                else if (!insertGrant(order, now)) review = "EXISTING_GRANT";

                String state = review == null ? "PAID" : "REVIEW";
                jdbc.update("UPDATE relay_shop_order SET gateway_trade_no=?,state=?,review_reason=?,paid_at=? WHERE id=?",
                        trade, state, review, paidAt, id);
                return review == null ? new PaymentResult(true, order.userId()) : PaymentResult.ACCEPTED;
            });
        } catch (DuplicateKeyException reusedTrade) {
            // A trade already linked to another order cannot grant entitlements. Rollback also
            // undoes any new grant attempted before detecting the duplicate platform trade.
            return false;
        }
        if (result == null || !result.accepted()) return false;
        if (result.grantedUser() != null) {
            try {
                WebSocketServer.closeUserSessions(result.grantedUser().longValue());
            } catch (RuntimeException failure) {
                log.warn("支付已确认，用户实时会话将在下次连接时重新获取授权");
            }
        }
        return true;
    }

    private boolean insertGrant(Order order, long now) {
        try {
            return jdbc.update("""
                    INSERT INTO user_tunnel
                    (user_id,tunnel_id,num,flow,in_flow,out_flow,flow_reset_time,exp_time,status,
                    entry_address_mode,tls_policy,allow_udp,protocol_sync_pending,protocol_policy_revision)
                    VALUES (?,?,?,?,0,0,0,?,1,'DEFAULT','UNRESTRICTED',1,0,0)
                    """, order.userId(), order.tunnelId(), order.forwardLimit(), order.trafficGb(),
                    now + Duration.ofDays(order.durationDays()).toMillis()) == 1;
        } catch (DuplicateKeyException existing) {
            return false;
        }
    }

    private boolean lockActiveCustomer(int userId) {
        Boolean usable = first(jdbc.query("SELECT role_id,status FROM `user` WHERE id=? FOR UPDATE",
                (rs, i) -> rs.getInt("role_id") > 0 && rs.getInt("status") == 1, userId));
        return Boolean.TRUE.equals(usable);
    }

    private boolean lockSellableTunnel(int tunnelId) {
        Boolean activeShared = first(jdbc.query("SELECT owner_user_id,status FROM tunnel WHERE id=? FOR UPDATE",
                (rs, i) -> rs.getObject("owner_user_id") == null && rs.getInt("status") == 1, tunnelId));
        return Boolean.TRUE.equals(activeShared) && !jdbc.queryForList("""
                SELECT id FROM tunnel_entry_domain
                WHERE tunnel_id=? AND is_default=1 AND status=1 ORDER BY id LIMIT 1 FOR UPDATE
                """, Long.class, tunnelId).isEmpty();
    }

    private boolean hasGrant(int userId, int tunnelId) {
        return !jdbc.queryForList("SELECT id FROM user_tunnel WHERE user_id=? AND tunnel_id=?",
                Integer.class, userId, tunnelId).isEmpty();
    }

    private Product product(String id) {
        return first(jdbc.query("SELECT " + PRODUCT_COLUMNS + " FROM relay_shop_product WHERE id=?", PRODUCT, id));
    }

    private static Order mapOrder(ResultSet rs) throws SQLException {
        return new Order(rs.getString("id"), rs.getInt("user_id"), rs.getString("product_id"),
                rs.getInt("tunnel_id"), rs.getString("product_name"), rs.getInt("amount_fen"),
                rs.getInt("duration_days"), rs.getLong("traffic_gb"), rs.getInt("forward_limit"),
                rs.getString("merchant_id"), rs.getString("gateway_trade_no"), rs.getString("state"),
                rs.getString("review_reason"), rs.getLong("created_at"), rs.getLong("expires_at"));
    }

    private static Long paidAt(String value, long signedTime) {
        if (value == null || value.isEmpty()) return signedTime;
        try {
            return LocalDateTime.parse(value, PROVIDER_TIME).toInstant(ZoneOffset.ofHours(8)).toEpochMilli();
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    private static boolean sameAmount(String amount, int expectedFen) {
        if (amount == null || !amount.matches("[0-9]{1,8}(\\.[0-9]{1,2})?")) return false;
        return BigDecimal.valueOf(expectedFen, 2).compareTo(new BigDecimal(amount)) == 0;
    }

    private static String newId() { return UUID.randomUUID().toString().replace("-", ""); }
    private static boolean validId(String id) { return id != null && id.matches("[0-9a-f]{32}"); }
    private static <T> T first(List<T> rows) { return rows.isEmpty() ? null : rows.getFirst(); }
    private static IllegalArgumentException reject(String message) { return new IllegalArgumentException(message); }

    public record ProductInput(String id, @NotNull @Positive Integer tunnelId, @NotBlank @Size(max=48) String name,
                               @NotNull @Min(1) @Max(100_000_000) Integer amountFen,
                               @NotNull @Min(1) @Max(3650) Integer durationDays,
                               @NotNull @Min(1) @Max(1_048_576) Long trafficGb,
                               @NotNull @Min(1) @Max(500) Integer forwardLimit, @NotNull Boolean enabled) {}
    public record Catalog(boolean enabled, List<ProductSummary> products) {}
    public record AdminCatalog(boolean configured, List<Product> products, List<SellableTunnel> tunnels) {}
    public record SellableTunnel(int id, String name) {}
    public record ProductSummary(String id, String name, int amountFen, String currency, int durationDays,
                                 long trafficGb, int forwardLimit) {}
    public record Product(String id, int tunnelId, String name, int amountFen, int durationDays,
                          long trafficGb, int forwardLimit, boolean enabled) {
        @JsonProperty("currency")
        public String currency() { return "CNY"; }

        ProductSummary summary() {
            return new ProductSummary(id, name, amountFen, currency(), durationDays, trafficGb, forwardLimit);
        }
    }
    public record Purchase(OrderView order, EpayGateway.Checkout checkout) {}
    public record OrderView(String id, String productId, String productName, int amountFen, String currency,
                            String state, long createdAt, long expiresAt) {}
    public record AdminOrder(String id, int userId, String productId, int tunnelId, String productName, int amountFen,
                             String currency,
                             String state, String reviewReason, long createdAt, long expiresAt) {}
    private record Order(String id, int userId, String productId, int tunnelId, String productName, int amountFen,
                         int durationDays, long trafficGb, int forwardLimit, String merchant, String trade,
                         String state, String reviewReason, long createdAt, long expiresAt) {
        OrderView view(long now) {
            return new OrderView(id, productId, productName, amountFen, "CNY",
                    "PENDING".equals(state) && now >= expiresAt ? "EXPIRED" : state, createdAt, expiresAt);
        }
    }
    private record PaymentResult(boolean accepted, Integer grantedUser) {
        static final PaymentResult REJECTED = new PaymentResult(false, null);
        static final PaymentResult ACCEPTED = new PaymentResult(true, null);
    }
}
