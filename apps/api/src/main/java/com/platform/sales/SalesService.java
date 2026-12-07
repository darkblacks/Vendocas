package com.platform.sales;

import com.platform.audit.AuditService;
import com.platform.billing.EntitlementService;
import com.platform.commerce.CommerceService;
import com.platform.consent.ConsentService;
import com.platform.contacts.ContactDtos.ContactInput;
import com.platform.contacts.ContactService;
import com.platform.shared.Ids;
import com.platform.shared.api.ApiException;
import com.platform.shared.api.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Vendocas PDV (sales registry). The Vendocas does not sell: the store registers what a customer bought elsewhere (counter,
 * WhatsApp, Instagram) so the CRM learns the customer's behaviour. Each sale becomes a COMPLETED order of the customer — the
 * B2C stage, the "thank you" alert and the reports treat it exactly like an online purchase.
 *
 * <ul>
 *   <li>Every plan: "venda seca" — customer + amount paid (enough for average ticket and repurchase window).</li>
 *   <li>PRODUCT_CATALOG (Alerta + Vendas and up): products and items, so the CRM knows <i>what</i> each customer buys.
 *       Catalogue prices come from the server, never from the client. Products with stock control lose the units sold;
 *       cancelling puts back exactly the units the sale moved (the ledger rows linked to the order).</li>
 *   <li>Idempotent: the cash register sends an {@code Idempotency-Key} per sale attempt and reuses it when it resends
 *       (lost response), so a retry returns the same sale instead of registering it twice.</li>
 *   <li>Messages: a sale grants message consent only for the channels <i>and</i> purposes the operator explicitly ticked
 *       for that customer, never over an existing withdrawal or suppression. Anonymous sales touch no contact.</li>
 * </ul>
 */
@Service
public class SalesService {
    static final Set<String> CHANNELS = Set.of("STORE", "WHATSAPP", "INSTAGRAM", "ONLINE", "PHONE", "OTHER");
    static final Set<String> PAYMENTS = Set.of("PIX", "CARD", "CASH", "BOLETO", "TRANSFER", "OTHER");
    static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[A-Za-z0-9_-]{8,100}$");
    private final JdbcTemplate jdbc;
    private final EntitlementService entitlements;
    private final CommerceService commerce;
    private final ContactService contacts;
    private final ConsentService consents;
    private final AuditService audit;
    private final ProductService products;

    public SalesService(JdbcTemplate jdbc, EntitlementService entitlements, CommerceService commerce, ContactService contacts,
                        ConsentService consents, AuditService audit, ProductService products) {
        this.products = products;
        this.jdbc = jdbc;
        this.entitlements = entitlements;
        this.commerce = commerce;
        this.contacts = contacts;
        this.consents = consents;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ sales

    public record NewCustomer(@Size(max = 250) String name, @Size(max = 30) String phone, @Email @Size(max = 254) String email) {}

    public record ItemInput(UUID productId, @Size(max = 200) String description, @Min(1) @Max(10000) int quantity, @PositiveOrZero Long unitAmountMinor) {}

    public record SaleInput(UUID contactId, @Valid NewCustomer customer, @Size(max = 100) List<@Valid ItemInput> items,
                            /* "venda seca": amount paid, used when there are no items */ @Positive Long amountMinor,
                            @jakarta.validation.constraints.Pattern(regexp = "[A-Z]{3}") String currency, @NotBlank String paymentMethod,
                            @NotBlank String salesChannel, Instant occurredAt, @Size(max = 500) String notes,
                            /* discount on the items' total (catalogue sales) */ @PositiveOrZero Long discountMinor,
                            /* channels the customer explicitly agreed to receive messages on (ticked at the counter) */
                            @Size(max = 3) List<@jakarta.validation.constraints.Pattern(regexp = "EMAIL|WHATSAPP|SMS") String> alertConsents,
                            /* purposes the customer agreed to on those channels — required together with alertConsents */
                            @Size(max = 4) List<@jakarta.validation.constraints.Pattern(regexp = "TRANSACTIONAL|SERVICE_REMINDER|MARKETING|REACTIVATION") String> alertPurposes) {
        /** Older callers (before alertPurposes) keep compiling. */
        public SaleInput(UUID contactId, NewCustomer customer, List<ItemInput> items, Long amountMinor, String currency, String paymentMethod,
                         String salesChannel, Instant occurredAt, String notes, Long discountMinor, List<String> alertConsents) {
            this(contactId, customer, items, amountMinor, currency, paymentMethod, salesChannel, occurredAt, notes, discountMinor, alertConsents, null);
        }
    }

    /** A channel/purpose the operator ticked but that was not granted, and why (WITHDRAWN, DENIED, SUPPRESSED, NO_ADDRESS). */
    public record ConsentSkipped(String channel, String purpose, String reason) {}

    /** {@code replayed}: this request repeated an already registered sale (same Idempotency-Key); nothing new was written. */
    public record SaleResult(UUID orderId, UUID contactId, long totalMinor, String currency, boolean replayed, List<ConsentSkipped> consentNotGranted) {}

    public SaleResult register(UUID org, UUID userId, SaleInput in) { return register(org, userId, in, null); }

    @Transactional
    public SaleResult register(UUID org, UUID userId, SaleInput in, String idempotencyKey) {
        entitlements.require(org, EntitlementService.SALES_REGISTRY);
        if (!PAYMENTS.contains(in.paymentMethod())) throw ApiException.badRequest("Invalid payment method");
        if (!CHANNELS.contains(in.salesChannel())) throw ApiException.badRequest("Invalid sales channel");
        if (in.occurredAt() != null && in.occurredAt().isAfter(Instant.now().plusSeconds(300))) throw ApiException.badRequest("Sale date is in the future");
        if (idempotencyKey != null && !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) throw ApiException.badRequest("Invalid Idempotency-Key");
        List<String> consentChannels = distinct(in.alertConsents()), consentPurposes = distinct(in.alertPurposes());
        if (!consentChannels.isEmpty() && consentPurposes.isEmpty()) {
            throw ApiException.badRequest("Choose which messages the customer agreed to receive (alertPurposes)");
        }
        if (consentChannels.isEmpty() && !consentPurposes.isEmpty()) throw ApiException.badRequest("Choose the channels the customer agreed to (alertConsents)");

        // ---- items (catalogue plans) or just the amount paid ("venda seca") ----
        record Line(UUID productId, String description, int quantity, long unit, String currency, Long cost, boolean track) {}
        List<Line> lines = new ArrayList<>();
        List<ItemInput> items = in.items() == null ? List.of() : in.items();
        if (items.isEmpty() && (in.amountMinor() == null || in.amountMinor() <= 0)) throw ApiException.badRequest("Inform the amount paid or the items");
        if (!items.isEmpty()) entitlements.require(org, EntitlementService.PRODUCT_CATALOG);
        for (ItemInput it : items) {
            if (it.productId() != null) {
                var p = jdbc.queryForList("SELECT name, price_minor, currency, cost_minor, track_stock FROM products WHERE id = ? AND organization_id = ? AND active",
                        it.productId(), org);
                if (p.isEmpty()) throw ApiException.notFound("Product");
                var row = p.getFirst();
                lines.add(new Line(it.productId(), (String) row.get("name"), it.quantity(), ((Number) row.get("price_minor")).longValue(), (String) row.get("currency"),
                        row.get("cost_minor") == null ? null : ((Number) row.get("cost_minor")).longValue(), (Boolean) row.get("track_stock")));
            } else {
                if (it.description() == null || it.description().isBlank() || it.unitAmountMinor() == null) {
                    throw ApiException.badRequest("Items without a product need a description and a unit amount");
                }
                lines.add(new Line(null, it.description().trim(), it.quantity(), it.unitAmountMinor(), null, null, false));
            }
        }
        String currency = in.currency() != null ? in.currency()
                : lines.stream().map(Line::currency).filter(Objects::nonNull).findFirst()
                .orElseGet(() -> jdbc.queryForObject("SELECT billing_currency FROM organizations WHERE id = ?", String.class, org));
        if (lines.stream().anyMatch(l -> l.currency() != null && !l.currency().equals(currency))) throw ApiException.badRequest("All items must use the sale currency");
        long total = 0;
        for (Line l : lines) total = Math.addExact(total, Math.multiplyExact(l.unit(), (long) l.quantity()));
        long discount = in.discountMinor() == null ? 0 : in.discountMinor();
        if (discount > 0 && lines.isEmpty()) throw ApiException.badRequest("A discount needs the sale items");
        if (discount > total) throw ApiException.badRequest("The discount is larger than the sale");
        total -= discount;
        if (lines.isEmpty()) total = in.amountMinor();

        // ---- idempotency: claim the key before any side effect ----
        // A concurrent request with the same key waits on the primary key until this transaction ends, then replays it.
        if (idempotencyKey != null) {
            String hash = fingerprint(in);
            int claimed = jdbc.update("""
                    INSERT INTO sale_requests (organization_id, idempotency_key, request_hash, created_by) VALUES (?,?,?,?)
                    ON CONFLICT (organization_id, idempotency_key) DO NOTHING""", org, idempotencyKey, hash, userId);
            if (claimed == 0) return replay(org, idempotencyKey, hash);
        }

        // ---- customer ----
        UUID contactId = in.contactId();
        if (contactId != null) {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM contacts WHERE id = ? AND organization_id = ? AND status = 'ACTIVE'", Integer.class, contactId, org);
            if (n == null || n == 0) throw ApiException.notFound("Contact");
        } else if (in.customer() != null && (notBlank(in.customer().phone()) || notBlank(in.customer().email()))) {
            contactId = contacts.upsert(org, new ContactInput(null, in.customer().name(), in.customer().email(), in.customer().phone(), null, null, null, null,
                    null, null, null, null, null, null, List.of(), null), "MANUAL", "sales-registry").getKey().id();
        }

        Instant at = in.occurredAt() == null ? Instant.now() : in.occurredAt();
        String externalId = "sale:" + (idempotencyKey != null ? idempotencyKey : Ids.newId().toString());
        UUID orderId = commerce.upsertOrder(org, new CommerceService.OrderInput(externalId, contactId, "COMPLETED", total, currency, at), "MANUAL");
        jdbc.update("UPDATE orders SET sales_channel = ?, payment_method = ?, registered_by = ?, notes = ?, discount_minor = ? WHERE id = ?",
                in.salesChannel(), in.paymentMethod(), userId, in.notes(), discount, orderId);
        if (idempotencyKey != null) jdbc.update("UPDATE sale_requests SET order_id = ? WHERE organization_id = ? AND idempotency_key = ?", orderId, org, idempotencyKey);
        // Lock tracked products in a fixed order so two sales of the same products never deadlock.
        lines.stream().filter(Line::track).map(Line::productId).distinct().sorted().forEach(id -> products.lock(org, id));
        for (Line l : lines) {
            jdbc.update("INSERT INTO order_items (id, order_id, organization_id, product_id, description, quantity, unit_amount_minor, unit_cost_minor) VALUES (?,?,?,?,?,?,?,?)",
                    Ids.newId(), orderId, org, l.productId(), l.description(), l.quantity(), l.unit(), l.cost());
            if (l.track()) products.move(org, userId, l.productId(), "SALE", -l.quantity(), l.cost(), orderId, null);
        }
        List<ConsentSkipped> skipped = contactId == null || consentChannels.isEmpty() ? List.of()
                : grantAtCounter(org, userId, contactId, consentChannels, consentPurposes, at);
        audit.user(org, userId, "sale.registered", "order", orderId, Map.of("totalMinor", total, "currency", currency));
        return new SaleResult(orderId, contactId, total, currency, false, skipped);
    }

    /** Same key again: the same data returns the sale already registered; different data is a conflict (never a second sale). */
    private SaleResult replay(UUID org, String key, String hash) {
        var prev = jdbc.queryForMap("SELECT request_hash, order_id FROM sale_requests WHERE organization_id = ? AND idempotency_key = ?", org, key);
        if (!hash.equals(prev.get("request_hash"))) {
            throw new ApiException(ErrorCode.CONFLICT, "This sale attempt was already registered with different data; start a new sale",
                    Map.of("reason", "IDEMPOTENCY_KEY_REUSED"));
        }
        UUID orderId = (UUID) prev.get("order_id");
        if (orderId == null) throw ApiException.conflict("This sale attempt is no longer available; start a new sale");
        var o = jdbc.queryForMap("SELECT contact_id, amount_minor, currency FROM orders WHERE id = ? AND organization_id = ?", orderId, org);
        return new SaleResult(orderId, (UUID) o.get("contact_id"), ((Number) o.get("amount_minor")).longValue(), (String) o.get("currency"), true, List.of());
    }

    /**
     * Grants exactly the ticked channel × purpose pairs. Never overrides a withdrawal/denial already on record nor a
     * suppression of the contact's address (STOP, unsubscribe, complaint), and skips channels without an address.
     */
    private List<ConsentSkipped> grantAtCounter(UUID org, UUID userId, UUID contactId, List<String> channels, List<String> purposes, Instant at) {
        var c = jdbc.queryForMap("SELECT phone_e164, email::text AS email FROM contacts WHERE id = ?", contactId);
        Map<String, String> current = new HashMap<>();
        jdbc.query("SELECT channel, purpose, status FROM contact_consents WHERE contact_id = ?",
                rs -> { current.put(rs.getString(1) + ":" + rs.getString(2), rs.getString(3)); }, contactId);
        var ev = new ConsentService.Evidence("SALES_REGISTRY", "user:" + userId, null, null,
                "Customer agreed at the point of sale to receive " + String.join(", ", purposes) + " messages on " + String.join(", ", channels), null, at);
        List<ConsentSkipped> skipped = new ArrayList<>();
        for (String ch : channels) {
            String address = "EMAIL".equals(ch) ? (String) c.get("email") : (String) c.get("phone_e164");
            List<String> scopes = address == null ? List.of()
                    : jdbc.queryForList("SELECT scope FROM suppression_list WHERE organization_id = ? AND channel = ? AND address = ?", String.class, org, ch, address);
            for (String purpose : purposes) {
                String prev = current.get(ch + ":" + purpose);
                boolean promotional = "MARKETING".equals(purpose) || "REACTIVATION".equals(purpose);
                String reason = address == null ? "NO_ADDRESS"
                        : "WITHDRAWN".equals(prev) || "DENIED".equals(prev) ? prev
                        : scopes.contains("ALL") || (promotional && scopes.contains("MARKETING")) ? "SUPPRESSED" : null;
                if (reason != null) skipped.add(new ConsentSkipped(ch, purpose, reason));
                else if (!"GRANTED".equals(prev)) consents.set(org, contactId, ch, purpose, "GRANTED", "CONSENT", ev);
            }
        }
        return skipped;
    }

    public record CancelInput(@Size(max = 300) String reason) {}

    /**
     * Cancels a registered sale: the order becomes CANCELED (it leaves the totals, the customer's stage is recalculated and
     * the attribution to a message is undone), the customer's lifetime value is reduced and the stock movements this sale
     * produced are reversed — whatever the products' stock control setting is today. The SALE / SALE_CANCELED rows stay
     * in the ledger as the audit trail.
     */
    @Transactional
    public SaleDetail cancel(UUID org, UUID userId, UUID orderId, CancelInput in) {
        entitlements.require(org, EntitlementService.SALES_REGISTRY);
        var rows = jdbc.queryForList("SELECT external_id, contact_id, status, amount_minor, currency, occurred_at FROM orders WHERE id = ? AND organization_id = ? AND sales_channel IS NOT NULL FOR UPDATE",
                orderId, org);
        if (rows.isEmpty()) throw ApiException.notFound("Sale");
        var o = rows.getFirst();
        if (!"COMPLETED".equals(o.get("status"))) throw ApiException.conflict("This sale is already cancelled");
        UUID contactId = (UUID) o.get("contact_id");
        long amount = ((Number) o.get("amount_minor")).longValue();
        String currency = (String) o.get("currency");
        commerce.upsertOrder(org, new CommerceService.OrderInput((String) o.get("external_id"), contactId, "CANCELED", amount, currency,
                ((Timestamp) o.get("occurred_at")).toInstant()), "MANUAL");
        jdbc.update("UPDATE orders SET canceled_at = now(), canceled_by = ?, cancel_reason = ? WHERE id = ?", userId, in == null ? null : in.reason(), orderId);
        if (contactId != null) {
            jdbc.update("UPDATE contacts SET lifetime_value_minor = GREATEST(COALESCE(lifetime_value_minor, 0) - ?, 0) WHERE id = ? AND lifetime_value_currency = ?",
                    amount, contactId, currency);
        }
        // Net units this order still holds out of stock: its SALE rows minus what earlier reversals already returned.
        var back = jdbc.queryForList("""
                SELECT product_id, -sum(quantity) AS qty, max(unit_cost_minor) FILTER (WHERE kind = 'SALE') AS cost FROM stock_movements
                WHERE order_id = ? AND organization_id = ? AND kind IN ('SALE', 'SALE_CANCELED') GROUP BY product_id
                HAVING sum(quantity) < 0 ORDER BY product_id""", orderId, org);
        for (var b : back) {
            UUID pid = (UUID) b.get("product_id");
            products.lock(org, pid);
            products.move(org, userId, pid, "SALE_CANCELED", ((Number) b.get("qty")).intValue(), b.get("cost") == null ? null : ((Number) b.get("cost")).longValue(),
                    orderId, "Sale canceled");
        }
        audit.user(org, userId, "sale.canceled", "order", orderId, Map.of("totalMinor", amount, "reason", in == null || in.reason() == null ? "" : in.reason(),
                "stockReturned", back.size()));
        return detail(org, orderId);
    }

    public record SaleItemView(UUID productId, String description, int quantity, long unitAmountMinor, Long unitCostMinor, String unit) {}

    public record SaleDetail(UUID id, Instant occurredAt, UUID contactId, String contactName, String status, long totalMinor, long discountMinor,
                             String currency, String salesChannel, String paymentMethod, String notes, String registeredBy, Instant canceledAt,
                             String canceledBy, String cancelReason, List<SaleItemView> items) {}

    public SaleDetail detail(UUID org, UUID orderId) {
        entitlements.require(org, EntitlementService.SALES_REGISTRY);
        var items = jdbc.query("""
                SELECT i.product_id, i.description, i.quantity, i.unit_amount_minor, i.unit_cost_minor, p.unit FROM order_items i
                LEFT JOIN products p ON p.id = i.product_id WHERE i.order_id = ? AND i.organization_id = ? ORDER BY i.description""",
                (rs, i) -> new SaleItemView(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), rs.getLong(4), (Long) rs.getObject(5), rs.getString(6)),
                orderId, org);
        var list = jdbc.query("""
                SELECT o.id, o.occurred_at, o.contact_id, c.name, o.status, o.amount_minor, o.discount_minor, o.currency, o.sales_channel, o.payment_method,
                       o.notes, ru.full_name, o.canceled_at, cu.full_name, o.cancel_reason
                FROM orders o LEFT JOIN contacts c ON c.id = o.contact_id LEFT JOIN users ru ON ru.id = o.registered_by LEFT JOIN users cu ON cu.id = o.canceled_by
                WHERE o.id = ? AND o.organization_id = ? AND o.sales_channel IS NOT NULL""",
                (rs, i) -> new SaleDetail(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
                        rs.getLong(6), rs.getLong(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12),
                        rs.getTimestamp(13) == null ? null : rs.getTimestamp(13).toInstant(), rs.getString(14), rs.getString(15), items), orderId, org);
        if (list.isEmpty()) throw ApiException.notFound("Sale");
        return list.getFirst();
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }

    private static String like(String q) { return q == null || q.isBlank() ? null : "%" + q.trim().toLowerCase(Locale.ROOT) + "%"; }

    private static List<String> distinct(List<String> l) { return l == null ? List.of() : List.copyOf(new TreeSet<>(l)); }

    /** SHA-256 of the sale input in a fixed field order (same data ⇒ same hash, whatever the JSON key order was). */
    static String fingerprint(SaleInput in) {
        StringBuilder s = new StringBuilder();
        s.append(in.contactId()).append('|');
        var c = in.customer();
        s.append(c == null ? "" : trim(c.name()) + "/" + trim(c.phone()) + "/" + trim(c.email())).append('|');
        for (ItemInput it : in.items() == null ? List.<ItemInput>of() : in.items()) {
            s.append(it.productId()).append('/').append(trim(it.description())).append('/').append(it.quantity()).append('/').append(it.unitAmountMinor()).append(';');
        }
        s.append('|').append(in.amountMinor()).append('|').append(in.currency()).append('|').append(in.paymentMethod()).append('|').append(in.salesChannel())
                .append('|').append(in.occurredAt()).append('|').append(trim(in.notes())).append('|').append(in.discountMinor() == null ? 0 : in.discountMinor())
                .append('|').append(distinct(in.alertConsents())).append('|').append(distinct(in.alertPurposes()));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String trim(String s) { return s == null ? "" : s.trim(); }

    public record SaleView(UUID id, Instant occurredAt, UUID contactId, String contactName, String status, long totalMinor, String currency,
                           String salesChannel, String paymentMethod, int items, String firstItem, String notes, long discountMinor) {}

    public List<SaleView> list(UUID org, Instant from, Instant to, String salesChannel) {
        return list(org, from, to, salesChannel, null, null, null, null, 1000);
    }

    public List<SaleView> list(UUID org, Instant from, Instant to, String salesChannel, String status, String q) {
        return list(org, from, to, salesChannel, status, q, null, null, 1000);
    }

    /**
     * Sales of the period, newest first, optionally filtered by channel, status (COMPLETED / CANCELED) and customer
     * name/phone/e-mail. Keyset pagination: pass the last row's (occurredAt, id) as {@code before} to get the next page —
     * the order (occurred_at, id) is total, so rows never repeat or vanish between pages.
     */
    public List<SaleView> list(UUID org, Instant from, Instant to, String salesChannel, String status, String q, Instant beforeAt, UUID beforeId, int limit) {
        entitlements.require(org, EntitlementService.SALES_REGISTRY);
        if ((beforeAt == null) != (beforeId == null)) throw ApiException.badRequest("Invalid page cursor");
        Timestamp bAt = beforeAt == null ? null : Timestamp.from(beforeAt);
        return jdbc.query("""
                SELECT o.id, o.occurred_at, o.contact_id, c.name, o.status, o.amount_minor, o.currency, o.sales_channel, o.payment_method,
                       (SELECT COALESCE(sum(quantity), 0) FROM order_items i WHERE i.order_id = o.id),
                       (SELECT description FROM order_items i WHERE i.order_id = o.id ORDER BY i.unit_amount_minor DESC LIMIT 1), o.notes, o.discount_minor
                FROM orders o LEFT JOIN contacts c ON c.id = o.contact_id
                WHERE o.organization_id = ? AND o.sales_channel IS NOT NULL AND o.occurred_at >= ? AND o.occurred_at < ?
                  AND (?::text IS NULL OR o.sales_channel = ?) AND (?::text IS NULL OR o.status = ?)
                  AND (?::text IS NULL OR lower(COALESCE(c.name,'')) LIKE ? OR c.phone_e164 LIKE ? OR lower(COALESCE(c.email::text,'')) LIKE ?)
                  AND (?::timestamptz IS NULL OR (o.occurred_at, o.id) < (?::timestamptz, ?::uuid))
                ORDER BY o.occurred_at DESC, o.id DESC LIMIT ?""",
                (rs, i) -> new SaleView(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(), rs.getObject(3, UUID.class), rs.getString(4),
                        rs.getString(5), rs.getLong(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getInt(10), rs.getString(11), rs.getString(12), rs.getLong(13)),
                org, Timestamp.from(from), Timestamp.from(to), salesChannel, salesChannel, status, status, like(q), like(q), like(q), like(q),
                bAt, bAt, beforeId, Math.min(Math.max(limit, 1), 1000));
    }

    /** Totals of one currency: channel and payment splits never mix currencies. */
    public record CurrencyTotals(String currency, long totalMinor, long sales, Long averageTicketMinor, Map<String, Long> byChannel, Map<String, Long> byPayment) {}

    /**
     * {@code currency}, {@code totalMinor}, {@code averageTicketMinor}, {@code byChannel} and {@code byPayment} describe the
     * store's single currency (the usual case; with no sales, the store's billing currency). When the period has sales in
     * more than one currency they are null and {@code multiCurrency} is true — read {@code byCurrency}, never a mixed sum.
     */
    public record SalesSummary(Instant from, Instant to, String currency, Long totalMinor, long sales, Long averageTicketMinor, long newCustomers,
                               Map<String, Long> byChannel, Map<String, Long> byPayment, boolean multiCurrency, List<CurrencyTotals> byCurrency,
                               long canceled) {}

    /** Totals of registered sales (COMPLETED) in the period, per currency; new customers = first purchase inside the period. */
    public SalesSummary summary(UUID org, Instant from, Instant to) {
        entitlements.require(org, EntitlementService.SALES_REGISTRY);
        Map<String, Map<String, Long>> channel = new TreeMap<>(), payment = new TreeMap<>();
        Map<String, long[]> totals = new TreeMap<>();
        jdbc.query("""
                SELECT currency, sales_channel, payment_method, sum(amount_minor), count(*) FROM orders WHERE organization_id = ? AND sales_channel IS NOT NULL
                  AND status = 'COMPLETED' AND occurred_at >= ? AND occurred_at < ? GROUP BY 1, 2, 3""", rs -> {
            String cur = rs.getString(1);
            long sum = rs.getLong(4), n = rs.getLong(5);
            channel.computeIfAbsent(cur, k -> new TreeMap<>()).merge(rs.getString(2), sum, Long::sum);
            payment.computeIfAbsent(cur, k -> new TreeMap<>()).merge(rs.getString(3), sum, Long::sum);
            long[] t = totals.computeIfAbsent(cur, k -> new long[2]);
            t[0] += sum;
            t[1] += n;
        }, org, Timestamp.from(from), Timestamp.from(to));
        List<CurrencyTotals> byCurrency = totals.entrySet().stream().map(e -> new CurrencyTotals(e.getKey(), e.getValue()[0], e.getValue()[1],
                e.getValue()[1] == 0 ? null : e.getValue()[0] / e.getValue()[1], channel.get(e.getKey()), payment.get(e.getKey()))).toList();
        Long newCustomers = jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT contact_id FROM orders WHERE organization_id = ? AND status = 'COMPLETED' AND contact_id IS NOT NULL
                  GROUP BY contact_id HAVING min(occurred_at) >= ? AND min(occurred_at) < ?) x""", Long.class, org, Timestamp.from(from), Timestamp.from(to));
        Long canceled = jdbc.queryForObject("""
                SELECT count(*) FROM orders WHERE organization_id = ? AND sales_channel IS NOT NULL AND status = 'CANCELED' AND occurred_at >= ? AND occurred_at < ?""",
                Long.class, org, Timestamp.from(from), Timestamp.from(to));
        long sales = byCurrency.stream().mapToLong(CurrencyTotals::sales).sum();
        long nc = newCustomers == null ? 0 : newCustomers, cc = canceled == null ? 0 : canceled;
        if (byCurrency.size() > 1) return new SalesSummary(from, to, null, null, sales, null, nc, null, null, true, byCurrency, cc);
        CurrencyTotals one = byCurrency.isEmpty()
                ? new CurrencyTotals(jdbc.queryForObject("SELECT billing_currency FROM organizations WHERE id = ?", String.class, org), 0, 0, null, Map.of(), Map.of())
                : byCurrency.getFirst();
        return new SalesSummary(from, to, one.currency(), one.totalMinor(), sales, one.averageTicketMinor(), nc, one.byChannel(), one.byPayment(), false,
                byCurrency, cc);
    }
}
