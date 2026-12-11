-- V79: Task revision for self-modification approval (2026-12-09).
-- Task change rights are now defined like Activity/Order: the parent Task manages
-- direct children and self-modification needs the parent's approval bound to a
-- revision. Existing rows start at 0, matching the in-memory default.
ALTER TABLE hierarchy_tasks ADD COLUMN revision BIGINT NOT NULL DEFAULT 0;
