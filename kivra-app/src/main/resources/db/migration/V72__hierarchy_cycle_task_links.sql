-- V72: cycle task links for P2 (2026-12-10).
-- One aggregate hierarchy Task per current (selfdev) order records all cycle Runs (方式 (c)).
-- The link is append-only: a missing hierarchy Task is rebuilt, never reused from another order.
CREATE TABLE hierarchy_cycle_task_links (
    current_order_id VARCHAR(64) NOT NULL PRIMARY KEY,
    task_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
