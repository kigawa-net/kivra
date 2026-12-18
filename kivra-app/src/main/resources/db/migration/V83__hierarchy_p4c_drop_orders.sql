-- V83: P4c c5 — drop the current order tables and detach order links on survivors.
-- Irreversible by migration (the data was mirrored to hierarchy_* by V82;
-- to undo, restore the pre-c5 backup per docs/runbook-db-backup-restore.md
-- and revert the code). Order links on surviving tables are detached first
-- (their FKs point at the dropped tables); order tables follow children-first
-- (no CASCADE). Plain secondary indexes on the dropped columns
-- are removed explicitly above, so no new DROP INDEX is needed here.

-- 1. Detach survivors. (selfdev_goals needs no detach: V40 dropped the
-- table itself, taking the V23 order FK with it.) Indexes on the dropped
-- columns are removed explicitly: H2 refuses DROP COLUMN while a unique
-- index references it. ALTER TABLE .. DROP INDEX runs on both DBs (verified
-- on H2 2.4 in MySQL mode; MariaDB accepts the same form).
ALTER TABLE selfdev_tasks DROP CONSTRAINT fk_selfdev_tasks_order;
ALTER TABLE selfdev_tasks DROP INDEX ux_selfdev_tasks_order_cycle;
ALTER TABLE selfdev_tasks DROP INDEX ix_selfdev_tasks_order;
ALTER TABLE selfdev_tasks DROP COLUMN order_id;
ALTER TABLE selfdev_tasks DROP COLUMN cycle_no;

-- 2. Drop order tables, children before parents.
DROP TABLE IF EXISTS selfdev_order_split_proposals;
DROP TABLE IF EXISTS selfdev_order_assignments;
DROP TABLE IF EXISTS selfdev_order_cycle_spend;
DROP TABLE IF EXISTS selfdev_order_stop_requests;
DROP TABLE IF EXISTS selfdev_order_events;
DROP TABLE IF EXISTS selfdev_orders;
