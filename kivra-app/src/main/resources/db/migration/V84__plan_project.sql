-- V84: Plan / Planner / Project (docs/design/20-plan-project.md, 全体設計仕様 2026-12-15 §15).
-- Plan is an independent planning space: it has no parent and is not owned by an Activity or a Project.
-- created_by_activity_id and target_project_id are references, not ownership/parent links.
-- All statements are expand-only: plans/planners/plan_* are new tables and the projects columns are nullable
-- (status has a default so existing rows stay readable). Timestamps are DATETIME(6) UTC, as in V38.

CREATE TABLE plans (
    id                          VARCHAR(64)  NOT NULL,
    created_by_activity_id      VARCHAR(64)  NOT NULL,
    type                        VARCHAR(16)  NOT NULL,
    target_project_id           CHAR(26)     NULL,
    base_project_revision_id    VARCHAR(64)  NULL,
    active_revision_id          VARCHAR(64)  NULL,
    name                        VARCHAR(256) NOT NULL,
    description                 TEXT         NOT NULL,
    status                      VARCHAR(32)  NOT NULL,
    created_at                  DATETIME(6)  NOT NULL,
    updated_at                  DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_plans_created_by FOREIGN KEY (created_by_activity_id) REFERENCES hierarchy_activities (id),
    CONSTRAINT fk_plans_target_project FOREIGN KEY (target_project_id) REFERENCES projects (project_id)
);

CREATE INDEX ix_plans_created_by ON plans (created_by_activity_id);
CREATE INDEX ix_plans_target_project ON plans (target_project_id);

CREATE TABLE planners (
    id           VARCHAR(64)  NOT NULL,
    plan_id      VARCHAR(64)  NOT NULL,
    activity_id  VARCHAR(64)  NOT NULL,
    role         VARCHAR(128) NULL,
    status       VARCHAR(32)  NOT NULL,
    joined_at    DATETIME(6)  NOT NULL,
    left_at      DATETIME(6)  NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_planners_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_planners_activity FOREIGN KEY (activity_id) REFERENCES hierarchy_activities (id),
    CONSTRAINT uq_planners_plan_activity UNIQUE (plan_id, activity_id)
);

CREATE INDEX ix_planners_plan ON planners (plan_id);
CREATE INDEX ix_planners_activity ON planners (activity_id);

CREATE TABLE plan_invitations (
    id               VARCHAR(64)  NOT NULL,
    plan_id          VARCHAR(64)  NOT NULL,
    activity_id      VARCHAR(64)  NOT NULL,
    invited_by_kind  VARCHAR(16)  NOT NULL,
    invited_by_id    VARCHAR(64)  NOT NULL,
    status           VARCHAR(32)  NOT NULL,
    created_at       DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_plan_invitations_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_plan_invitations_activity FOREIGN KEY (activity_id) REFERENCES hierarchy_activities (id)
);

CREATE INDEX ix_plan_invitations_plan ON plan_invitations (plan_id);
CREATE INDEX ix_plan_invitations_activity ON plan_invitations (activity_id);

CREATE TABLE plan_revisions (
    id           VARCHAR(64)  NOT NULL,
    plan_id      VARCHAR(64)  NOT NULL,
    revision     BIGINT       NOT NULL,
    definition   TEXT         NOT NULL,
    rationale    TEXT         NOT NULL,
    created_by   VARCHAR(64)  NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_plan_revisions_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_plan_revisions_planner FOREIGN KEY (created_by) REFERENCES planners (id),
    CONSTRAINT uq_plan_revisions_number UNIQUE (plan_id, revision)
);

CREATE INDEX ix_plan_revisions_plan ON plan_revisions (plan_id);

CREATE TABLE project_revisions (
    id                       VARCHAR(64)  NOT NULL,
    project_id               CHAR(26)     NOT NULL,
    source_plan_id           VARCHAR(64)  NOT NULL,
    source_plan_revision_id  VARCHAR(64)  NOT NULL,
    previous_revision_id     VARCHAR(64)  NULL,
    revision                 BIGINT       NOT NULL,
    definition               TEXT         NOT NULL,
    created_at               DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_project_revisions_project FOREIGN KEY (project_id) REFERENCES projects (project_id),
    CONSTRAINT fk_project_revisions_plan FOREIGN KEY (source_plan_id) REFERENCES plans (id),
    CONSTRAINT fk_project_revisions_plan_revision FOREIGN KEY (source_plan_revision_id) REFERENCES plan_revisions (id),
    CONSTRAINT fk_project_revisions_previous FOREIGN KEY (previous_revision_id) REFERENCES project_revisions (id),
    CONSTRAINT uq_project_revisions_source UNIQUE (source_plan_revision_id),
    CONSTRAINT uq_project_revisions_number UNIQUE (project_id, revision)
);

CREATE INDEX ix_project_revisions_project ON project_revisions (project_id);

-- Project tree and revision pointer. Null parent_id is a root project; null current_revision_id marks a project
-- created outside a Plan (existing rows). current_revision_id has no FK: projects.current_revision_id and
-- project_revisions.project_id would otherwise form a cycle that no non-deferrable MariaDB constraint can insert.
-- The revision side keeps its FK to projects, and the pointer is written in the same transaction as the revision.
ALTER TABLE projects ADD COLUMN parent_id CHAR(26) NULL;
ALTER TABLE projects ADD COLUMN current_revision_id VARCHAR(64) NULL;
ALTER TABLE projects ADD COLUMN status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE';

ALTER TABLE projects ADD CONSTRAINT fk_projects_parent FOREIGN KEY (parent_id) REFERENCES projects (project_id);

ALTER TABLE plans ADD CONSTRAINT fk_plans_base_revision FOREIGN KEY (base_project_revision_id) REFERENCES project_revisions (id);
ALTER TABLE plans ADD CONSTRAINT fk_plans_active_revision FOREIGN KEY (active_revision_id) REFERENCES plan_revisions (id);

CREATE INDEX ix_projects_parent ON projects (parent_id);
