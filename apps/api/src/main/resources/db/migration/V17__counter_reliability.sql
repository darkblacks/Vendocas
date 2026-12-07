-- =====================================================================
-- V17: reliable counter (PDV)
-- * Idempotent sale registration: the cash register sends an Idempotency-Key per sale attempt and reuses it when it has
--   to resend (lost response). One row per (store, key); request_hash detects the same key with different data.
-- * Stable keyset pagination of the sales history (occurred_at, id).
-- * Cancellation reverses the stock movements linked to the order, so they are looked up by order.
-- =====================================================================
CREATE TABLE sale_requests (
    organization_id  uuid         NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    idempotency_key  varchar(100) NOT NULL,
    request_hash     char(64)     NOT NULL,                 -- SHA-256 of the normalized sale input
    order_id         uuid REFERENCES orders(id) ON DELETE SET NULL,
    created_by       uuid REFERENCES users(id),
    created_at       timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id, idempotency_key)
);

DROP INDEX IF EXISTS ix_orders_sales;
CREATE INDEX ix_orders_sales ON orders(organization_id, occurred_at DESC, id DESC) WHERE sales_channel IS NOT NULL;

CREATE INDEX ix_stock_movements_order ON stock_movements(order_id) WHERE order_id IS NOT NULL;

-- Server-side catalogue search for the counter (name / SKU prefix and contains) keeps a stable order.
CREATE INDEX ix_products_org_name ON products(organization_id, lower(name), id);
