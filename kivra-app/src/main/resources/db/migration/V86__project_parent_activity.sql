-- V86: Project の親 Activity (確定 UI 仕様: 計画案で親 Activity を指定する、docs/design/20 §1)。
-- Expand-only: nullable column and index. Existing rows keep null (親 Activity なし).
ALTER TABLE projects ADD COLUMN parent_activity_id VARCHAR(64) NULL;
CREATE INDEX ix_projects_parent_activity ON projects (parent_activity_id);
