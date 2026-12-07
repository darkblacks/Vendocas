package com.platform.billing;

import com.platform.shared.Ids;
import com.platform.shared.api.ApiException;
import com.platform.shared.api.ErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Discount coupons. Created and managed by the operator (Control Center); merchants only type a code when subscribing.
 * <ul>
 *   <li>100% off = complimentary plan: the subscription is activated locally, no payment provider involved.</li>
 *   <li>Partial discounts are applied by the payment provider at checkout and need the linked Stripe coupon id.</li>
 *   <li>Every use is recorded in coupon_redemptions; max_redemptions is enforced atomically.</li>
 * </ul>
 */
@Service
public class CouponService {
    static final Pattern CODE = Pattern.compile("^[A-Z0-9][A-Z0-9_-]{2,39}$");
    private final JdbcTemplate jdbc;
    private final Catalog catalog;
    private final Clock clock;

    public CouponService(JdbcTemplate jdbc, Catalog catalog, Clock clock) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.clock = clock;
    }

    public record Coupon(UUID id, String code, String description, int percentOff, List<String> planCodes, Integer maxRedemptions,
                         int timesRedeemed, Instant expiresAt, String stripeCouponId, boolean active, String createdBy, Instant createdAt) {
        /** Empty plan list = every plan. */
        public boolean appliesTo(String planCode) { return planCodes.isEmpty() || planCodes.contains(planCode); }
        public boolean complimentary() { return percentOff == 100; }
    }

    /** What the merchant sees after typing a code. */
    public record Quote(String code, int percentOff, String planCode, boolean complimentary) {}

    public record CreateCoupon(String code, String description, int percentOff, List<String> planCodes, Integer maxRedemptions,
                               Instant expiresAt, String stripeCouponId) {}

    public record UpdateCoupon(Boolean active, String description, Integer maxRedemptions, Instant expiresAt, Boolean clearExpiry,
                               String stripeCouponId) {}

    private static final String COLUMNS = """
            id, code, description, percent_off, plan_codes, max_redemptions, times_redeemed, expires_at, stripe_coupon_id, active, created_by, created_at""";

    private static final RowMapper<Coupon> ROW = (rs, n) -> new Coupon(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("description"),
            rs.getInt("percent_off"), splitPlans(rs.getString("plan_codes")), (Integer) rs.getObject("max_redemptions"), rs.getInt("times_redeemed"),
            inst(rs.getTimestamp("expires_at")), rs.getString("stripe_coupon_id"), rs.getBoolean("active"), rs.getString("created_by"),
            inst(rs.getTimestamp("created_at")));

    public static String normalize(String code) {
        String c = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (!CODE.matcher(c).matches()) throw ApiException.badRequest("Coupon codes have 3 to 40 letters, digits, '-' or '_'");
        return c;
    }

    /** Shown to merchants: enough to recognise the coupon, not enough to reuse it (members other than the one who typed it see it too). */
    public static String mask(String code) {
        if (code == null || code.length() <= 5) return code;
        return code.substring(0, 3) + "•••" + code.substring(code.length() - 2);
    }

    public Optional<Coupon> find(String code) {
        return jdbc.query("SELECT " + COLUMNS + " FROM coupons WHERE upper(code) = ?", ROW, normalize(code)).stream().findFirst();
    }

    /** Validates a code for a plan; every failure reads the same to the merchant except "not for this plan". */
    public Coupon requireUsable(String code, String planCode) {
        Coupon c = find(code).orElseThrow(CouponService::invalid);
        if (!c.active()) throw invalid();
        if (c.expiresAt() != null && !c.expiresAt().isAfter(clock.instant())) throw invalid();
        if (c.maxRedemptions() != null && c.timesRedeemed() >= c.maxRedemptions()) throw invalid();
        if (!c.appliesTo(planCode)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "This coupon is not valid for the chosen plan", Map.of("fields", Map.of("couponCode", "plan")));
        }
        if (!c.complimentary() && (c.stripeCouponId() == null || c.stripeCouponId().isBlank())) {
            // A partial discount can only be honoured by the payment provider; never charge the full price silently.
            throw new ApiException(ErrorCode.INVALID_STATE, "This coupon is not available yet");
        }
        return c;
    }

    public Quote quote(String code, String planCode) {
        catalog.plan(planCode);
        Coupon c = requireUsable(code, planCode);
        return new Quote(c.code(), c.percentOff(), planCode, c.complimentary());
    }

    /** Records one use. Fails (and the caller's transaction rolls back) when the coupon was exhausted concurrently. */
    @Transactional
    public void redeem(Coupon c, UUID orgId, UUID subscriptionId, String planCode, UUID userId) {
        int n = jdbc.update("""
                UPDATE coupons SET times_redeemed = times_redeemed + 1, updated_at = now()
                WHERE id = ? AND active AND (max_redemptions IS NULL OR times_redeemed < max_redemptions)""", c.id());
        if (n != 1) throw invalid();
        jdbc.update("""
                INSERT INTO coupon_redemptions (id, coupon_id, organization_id, subscription_id, plan_code, percent_off, redeemed_by)
                VALUES (?,?,?,?,?,?,?)""", Ids.newId(), c.id(), orgId, subscriptionId, planCode, c.percentOff(), userId);
    }

    /** Coupon used by a subscription, if any. */
    public Optional<Coupon> forSubscription(UUID subscriptionId) {
        return jdbc.query("SELECT c.* FROM coupons c JOIN coupon_redemptions r ON r.coupon_id = c.id WHERE r.subscription_id = ?", ROW, subscriptionId)
                .stream().findFirst();
    }

    // ---------------------------------------------------------------- operator (Control Center)

    public List<Coupon> list() { return jdbc.query("SELECT " + COLUMNS + " FROM coupons ORDER BY created_at DESC", ROW); }

    public Coupon get(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM coupons WHERE id = ?", ROW, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Coupon"));
    }

    @Transactional
    public Coupon create(CreateCoupon in, String actor) {
        String code = normalize(in.code());
        if (in.percentOff() < 1 || in.percentOff() > 100) throw ApiException.badRequest("percentOff must be between 1 and 100");
        if (in.maxRedemptions() != null && in.maxRedemptions() < 1) throw ApiException.badRequest("maxRedemptions must be positive");
        List<String> plans = validPlans(in.planCodes());
        UUID id = Ids.newId();
        try {
            jdbc.update("""
                    INSERT INTO coupons (id, code, description, percent_off, plan_codes, max_redemptions, expires_at, stripe_coupon_id, created_by)
                    VALUES (?,?,?,?,?,?,?,?,?)""", id, code, blankToNull(in.description()), in.percentOff(), plans.isEmpty() ? null : String.join(",", plans),
                    in.maxRedemptions(), ts(in.expiresAt()), blankToNull(in.stripeCouponId()), actor);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("A coupon with this code already exists");
        }
        return get(id);
    }

    @Transactional
    public Coupon update(UUID id, UpdateCoupon in) {
        Coupon c = get(id);
        if (in.maxRedemptions() != null && in.maxRedemptions() < 1) throw ApiException.badRequest("maxRedemptions must be positive");
        Instant expires = Boolean.TRUE.equals(in.clearExpiry()) ? null : in.expiresAt() != null ? in.expiresAt() : c.expiresAt();
        jdbc.update("""
                UPDATE coupons SET active = ?, description = ?, max_redemptions = ?, expires_at = ?, stripe_coupon_id = ?, updated_at = now() WHERE id = ?""",
                in.active() != null ? in.active() : c.active(),
                in.description() != null ? blankToNull(in.description()) : c.description(),
                in.maxRedemptions() != null ? in.maxRedemptions() : c.maxRedemptions(),
                ts(expires),
                in.stripeCouponId() != null ? blankToNull(in.stripeCouponId()) : c.stripeCouponId(), id);
        return get(id);
    }

    public List<Map<String, Object>> redemptions(UUID couponId) {
        return jdbc.queryForList("""
                SELECT r.created_at, r.plan_code, r.percent_off, o.id AS organization_id, o.trade_name, s.status AS subscription_status
                FROM coupon_redemptions r JOIN organizations o ON o.id = r.organization_id JOIN subscriptions s ON s.id = r.subscription_id
                WHERE r.coupon_id = ? ORDER BY r.created_at DESC LIMIT 500""", couponId);
    }

    private List<String> validPlans(List<String> codes) {
        if (codes == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : codes) {
            String code = p == null ? "" : p.trim().toUpperCase(Locale.ROOT);
            if (code.isEmpty() || out.contains(code)) continue;
            catalog.plan(code); // 404 for unknown plans
            out.add(code);
        }
        return out;
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "Invalid or expired coupon", Map.of("fields", Map.of("couponCode", "invalid")));
    }

    private static List<String> splitPlans(String s) {
        return s == null || s.isBlank() ? List.of() : Arrays.stream(s.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }

    private static Instant inst(Timestamp t) { return t == null ? null : t.toInstant(); }
}
