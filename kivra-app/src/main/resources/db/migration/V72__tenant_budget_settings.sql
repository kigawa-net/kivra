CREATE TABLE tenant_budget_settings (
    tenant_id       VARCHAR(64)   NOT NULL PRIMARY KEY,
    daily_limit_jpy DECIMAL(12,0) NULL,
    updated_at      DATETIME(6)   NOT NULL,
    updated_by      VARCHAR(256)  NOT NULL,
    CONSTRAINT ck_tenant_budget_daily_limit CHECK (daily_limit_jpy IS NULL OR daily_limit_jpy > 0)
);
