-- =====================================================================
-- V16: discount coupons (managed by the operator in the Control Center)
-- percent_off = 100 is a complimentary plan: the subscription becomes ACTIVE without any payment provider.
-- Partial discounts are applied at checkout through the linked Stripe coupon (stripe_coupon_id).
-- =====================================================================
CREATE TABLE coupons (
    id               uuid PRIMARY KEY,
    code             varchar(40)  NOT NULL,
    description      varchar(200),
    percent_off      int          NOT NULL CHECK (percent_off BETWEEN 1 AND 100),
    plan_codes       varchar(400),          -- comma-separated plan codes; NULL = every plan
    max_redemptions  int CHECK (max_redemptions IS NULL OR max_redemptions > 0),  -- NULL = unlimited
    times_redeemed   int          NOT NULL DEFAULT 0,
    expires_at       timestamptz,           -- NULL = never
    stripe_coupon_id varchar(120),          -- required for partial discounts (set by the operator after creating it in Stripe)
    active           boolean      NOT NULL DEFAULT true,
    created_by       varchar(254) NOT NULL,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    updated_at       timestamptz  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_coupons_code ON coupons (upper(code));

CREATE TABLE coupon_redemptions (
    id               uuid PRIMARY KEY,
    coupon_id        uuid        NOT NULL REFERENCES coupons(id),
    organization_id  uuid        NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    subscription_id  uuid        NOT NULL UNIQUE REFERENCES subscriptions(id) ON DELETE CASCADE,
    plan_code        varchar(40) NOT NULL,
    percent_off      int         NOT NULL,
    redeemed_by      uuid,
    created_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_coupon_redemptions_coupon ON coupon_redemptions (coupon_id, created_at DESC);
