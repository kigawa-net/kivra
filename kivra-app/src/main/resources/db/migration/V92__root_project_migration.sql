-- V92: 既存 Project を Root Activity 配下へ一括移行する (docs/design/23 V87 追補)。
--
-- 背景: V86 で projects.parent_activity_id を追加したが、既存行は NULL のままで、V87 の通常モードでは
-- 選択中 User Activity の部分木から辿れず見えなくなっていた。既存 Project は Root 直下に置き、
-- Root 直下の Project は通常モードでも共通に参照できる (Root は全 User Activity の祖先)。
--
-- Expand-only: データの backfill (INSERT / UPDATE) のみで、DDL・削除・列変更は行わない。
-- すべての statement は NOT EXISTS / NULL ガード付きで、再実行しても no-op になる。
--
-- 1. Project が 1 件以上あり、Root (parent_id IS NULL) が無いときだけ移行用 Root を作る。
--    既存の Root があればそれを共有する (複数 Root は作らない)。fresh DB は no-op。
INSERT INTO hierarchy_activities (id, parent_id, type, name, description, operation_kind, operation_config, domain_binds, scoped_binds, revision, status, project_id, created_at, updated_at)
SELECT 'v92-root', NULL, 'SYSTEM', 'Root', '既存 Project 移行用の Root', 'Noop', '{}', '[]', '[]', 0, 'ACTIVE', NULL, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6)
WHERE NOT EXISTS (SELECT 1 FROM hierarchy_activities WHERE parent_id IS NULL)
  AND EXISTS (SELECT 1 FROM projects);

-- 2. 親 Activity を持たない既存 Project をすべて Root 直下へ移す。
UPDATE projects
SET parent_activity_id = (SELECT id FROM hierarchy_activities WHERE parent_id IS NULL ORDER BY id LIMIT 1)
WHERE parent_activity_id IS NULL
  AND EXISTS (SELECT 1 FROM hierarchy_activities WHERE parent_id IS NULL);

-- 3. Root 直下の各 Project に、project_id を持つ Activity がまだ無ければ SYSTEM Activity を作る。
--    Activity の木から Project へ辿れるようにするための補完で、既存の project Activity (P4c mirror 等) は触らない。
--    Root 自身に project_id がある場合は、checkChildProject の不変条件に合わせて同じ Project のときだけ作る。
INSERT INTO hierarchy_activities (id, parent_id, type, name, description, operation_kind, operation_config, domain_binds, scoped_binds, revision, status, project_id, created_at, updated_at)
SELECT
    CONCAT('v92-proj-', p.project_id),
    r.id,
    'SYSTEM',
    p.name,
    'Root 配下へ移行した既存 Project の Activity',
    'Noop',
    '{}',
    '[]',
    '[]',
    0,
    'ACTIVE',
    p.project_id,
    CURRENT_TIMESTAMP(6),
    CURRENT_TIMESTAMP(6)
FROM projects p
JOIN hierarchy_activities r ON r.parent_id IS NULL
WHERE p.parent_activity_id = r.id
  AND (r.project_id IS NULL OR r.project_id = p.project_id)
  AND NOT EXISTS (SELECT 1 FROM hierarchy_activities a WHERE a.project_id = p.project_id);
