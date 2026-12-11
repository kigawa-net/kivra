-- V78: project linkage for hierarchy activities (docs/design/19 §6-1).
-- The activity tree is rooted once globally (§2); a project's subtree hangs under
-- the root and every descendant carries the same project_id (enforced in code).
-- NULL means unscoped (existing rows stay NULL). Orders and Tasks resolve their
-- project through the activity chain, so no columns are added to their tables.

ALTER TABLE hierarchy_activities ADD COLUMN project_id CHAR(26) NULL;

CREATE INDEX ix_hierarchy_activities_project ON hierarchy_activities (project_id);
