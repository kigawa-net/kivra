-- V73: P3 activity hierarchy_budgets (2026-12-10).
-- Activity-local hierarchy_budgets with hierarchical allocation, reservations, cost entries,
-- increase requests and change history. TEXT columns stay nullable (MariaDB has no
-- TEXT defaults); readers treat a missing budget list as empty.

CREATE TABLE hierarchy_budgets (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    activity_id VARCHAR(64) NOT NULL,
    limit_minor BIGINT NOT NULL,
    currency VARCHAR(16) NOT NULL,
    period VARCHAR(16) NOT NULL,
    policy TEXT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_budgets_activity ON hierarchy_budgets (activity_id);

CREATE TABLE hierarchy_budget_periods (
    budget_id VARCHAR(64) NOT NULL PRIMARY KEY,
    period_start TIMESTAMP NULL,
    period_end TIMESTAMP NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE hierarchy_budget_allocations (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    parent_activity_id VARCHAR(64) NOT NULL,
    child_activity_id VARCHAR(64) NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency VARCHAR(16) NOT NULL,
    period VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_budget_allocations_parent ON hierarchy_budget_allocations (parent_activity_id);
CREATE INDEX idx_budget_allocations_child ON hierarchy_budget_allocations (child_activity_id);

CREATE TABLE hierarchy_budget_reservations (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    activity_id VARCHAR(64) NOT NULL,
    executor_kind VARCHAR(16) NOT NULL,
    executor_id VARCHAR(64) NOT NULL,
    estimated_minor BIGINT NOT NULL,
    currency VARCHAR(16) NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_budget_reservations_activity ON hierarchy_budget_reservations (activity_id);

CREATE TABLE hierarchy_cost_entries (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    activity_id VARCHAR(64) NOT NULL,
    executor_kind VARCHAR(16) NOT NULL,
    executor_id VARCHAR(64) NOT NULL,
    cost_type VARCHAR(16) NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_cost_entries_activity ON hierarchy_cost_entries (activity_id);

CREATE TABLE hierarchy_budget_requests (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    activity_id VARCHAR(64) NOT NULL,
    budget_id VARCHAR(64) NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency VARCHAR(16) NOT NULL,
    reason TEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_budget_requests_activity ON hierarchy_budget_requests (activity_id);

CREATE TABLE hierarchy_budget_revisions (
    budget_id VARCHAR(64) NOT NULL,
    seq BIGINT NOT NULL,
    summary TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (budget_id, seq)
);

ALTER TABLE hierarchy_activities ADD COLUMN budget_ids TEXT;
UPDATE hierarchy_activities SET budget_ids = '[]' WHERE budget_ids IS NULL;
