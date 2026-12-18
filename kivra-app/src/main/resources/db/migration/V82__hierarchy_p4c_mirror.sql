-- V82: P4c c4 — selfdev_orders → hierarchy mirror Orders (INSERT only).
-- Existing rows are never modified or deleted, and no DDL runs here, so the
-- whole migration stays transactional (all-or-nothing on InnoDB and on H2).
-- Every statement is guarded by NOT EXISTS: re-runnable, and a no-op on fresh
-- databases (selfdev_orders is empty there).
--
-- P4b mapping (docs/design/18): root order → mirror Order under the project
-- Activity (Root direct when unassigned); ACTIVE→IN_PROGRESS,
-- PAUSED→IN_PROGRESS (old state noted), STOP_REQUESTED→IN_PROGRESS plus a
-- REQUESTED modification (status→CANCELLED), STOPPED→CANCELLED. Parents are
-- inserted before children (depth order); child mirrors join the parent's
-- Activity, as checkChildOrderSameActivity requires.
-- Cycle history, budgets and assignees are NOT carried over (P4b decision).
-- Pending selfdev stop-request rows are dropped with the old tables (V83);
-- STOP_REQUESTED orders arrive with an equivalent REQUESTED modification.

-- 1. Root activity for the migrated chain, only when orders exist to
-- migrate (keeps fresh databases pristine) and no root exists yet.
-- CycleTaskRecorder reuses any root found by findRoot(), so a root created
-- here is shared instead of duplicated.
INSERT INTO hierarchy_activities (id, parent_id, type, name, description, operation_kind, operation_config, domain_binds, scoped_binds, revision, status, project_id, created_at, updated_at)
SELECT 'p4c-root', NULL, 'SYSTEM', 'Root', 'P4c移行用の Root', 'Noop', '{}', '[]', '[]', 0, 'ACTIVE', NULL, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6)
WHERE NOT EXISTS (SELECT 1 FROM hierarchy_activities WHERE parent_id IS NULL)
  AND EXISTS (SELECT 1 FROM selfdev_orders);

-- 2. One project Activity per project that still has current orders, only
-- when no Activity already carries that project_id (a recorder-made one is
-- reused, never duplicated).
INSERT INTO hierarchy_activities (id, parent_id, type, name, description, operation_kind, operation_config, domain_binds, scoped_binds, revision, status, project_id, created_at, updated_at)
SELECT DISTINCT
    CONCAT('p4c-proj-', o.project_id),
    (SELECT id FROM hierarchy_activities WHERE parent_id IS NULL LIMIT 1),
    'SYSTEM', o.project_id, 'P4c移行用の project 対応 Activity',
    'Noop', '{}', '[]', '[]', 0, 'ACTIVE', o.project_id,
    CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6)
FROM selfdev_orders o
WHERE o.project_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM hierarchy_activities a WHERE a.project_id = o.project_id);

-- 3a. Mirror Orders for root orders (parent_order_id IS NULL).
INSERT INTO hierarchy_orders (id, activity_id, parent_id, title, description, acceptance_criteria, domain_binds, scoped_binds, revision, status, created_at, updated_at)
SELECT
    CONCAT('p4c-mirror-', o.order_id),
    COALESCE(
        (SELECT a.id FROM hierarchy_activities a WHERE a.project_id = o.project_id LIMIT 1),
        (SELECT id FROM hierarchy_activities WHERE parent_id IS NULL LIMIT 1)
    ),
    NULL,
    o.title,
    CONCAT('P4c移行: 旧order=', o.order_id, ' 旧state=', o.state, CASE WHEN o.state = 'PAUSED' THEN ' (旧PAUSED)' WHEN o.state = 'STOP_REQUESTED' THEN ' (旧STOP_REQUESTED)' ELSE '' END),
    '[]', '[]', '[]', 0,
    CASE o.state WHEN 'STOPPED' THEN 'CANCELLED' ELSE 'IN_PROGRESS' END,
    o.created_at, CURRENT_TIMESTAMP(6)
FROM selfdev_orders o
WHERE o.parent_order_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM hierarchy_orders h WHERE h.id = CONCAT('p4c-mirror-', o.order_id));

-- 3b. Mirror Orders for child orders, shallowest first so each parent mirror
-- already exists (a row only sees mirrors inserted before it). The child
-- joins the parent mirror's Activity.
INSERT INTO hierarchy_orders (id, activity_id, parent_id, title, description, acceptance_criteria, domain_binds, scoped_binds, revision, status, created_at, updated_at)
SELECT
    CONCAT('p4c-mirror-', o.order_id),
    (SELECT activity_id FROM hierarchy_orders WHERE id = CONCAT('p4c-mirror-', o.parent_order_id)),
    CONCAT('p4c-mirror-', o.parent_order_id),
    o.title,
    CONCAT('P4c移行: 旧order=', o.order_id, ' 旧state=', o.state, CASE WHEN o.state = 'PAUSED' THEN ' (旧PAUSED)' WHEN o.state = 'STOP_REQUESTED' THEN ' (旧STOP_REQUESTED)' ELSE '' END),
    '[]', '[]', '[]', 0,
    CASE o.state WHEN 'STOPPED' THEN 'CANCELLED' ELSE 'IN_PROGRESS' END,
    o.created_at, CURRENT_TIMESTAMP(6)
FROM selfdev_orders o
WHERE o.parent_order_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM hierarchy_orders h WHERE h.id = CONCAT('p4c-mirror-', o.order_id))
ORDER BY o.depth, o.order_id;

-- 4. STOP_REQUESTED orders arrive with a REQUESTED modification
-- (status→CANCELLED). Requester is the mirror itself (self-modification),
-- approver follows the server rule: the parent mirror, or the Activity for
-- top-level mirrors. Revision is 0, the value set at mirror creation.
INSERT INTO hierarchy_modification_requests (id, target_kind, target_id, requester_kind, requester_id, approver_kind, approver_id, expected_revision, modification_kind, target_path, new_value, reason, status, created_at, updated_at)
SELECT
    CONCAT('p4c-stopmod-', o.order_id),
    'ORDER', CONCAT('p4c-mirror-', o.order_id),
    'ORDER', CONCAT('p4c-mirror-', o.order_id),
    CASE WHEN o.parent_order_id IS NULL THEN 'ACTIVITY' ELSE 'ORDER' END,
    CASE WHEN o.parent_order_id IS NULL THEN
        (SELECT activity_id FROM hierarchy_orders WHERE id = CONCAT('p4c-mirror-', o.order_id))
    ELSE
        CONCAT('p4c-mirror-', o.parent_order_id)
    END,
    0, 'UPDATE', 'status', 'CANCELLED',
    'P4c移行: 旧STOP_REQUESTED', 'REQUESTED',
    CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6)
FROM selfdev_orders o
WHERE o.state = 'STOP_REQUESTED'
  AND NOT EXISTS (SELECT 1 FROM hierarchy_modification_requests m WHERE m.id = CONCAT('p4c-stopmod-', o.order_id));

-- Operator checks after applying (counts must match; run before disabling the old API):
-- SELECT (SELECT COUNT(*) FROM selfdev_orders) AS orders, (SELECT COUNT(*) FROM hierarchy_orders WHERE id LIKE 'p4c-mirror-%') AS mirrors;
-- SELECT (SELECT COUNT(*) FROM selfdev_orders WHERE state = 'STOP_REQUESTED') AS stop_requested, (SELECT COUNT(*) FROM hierarchy_modification_requests WHERE id LIKE 'p4c-stopmod-%' AND status = 'REQUESTED') AS stop_mods;
