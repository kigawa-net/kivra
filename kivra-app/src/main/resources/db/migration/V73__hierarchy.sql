-- V68: hierarchy tables for the basic design spec (Activity / Order / Task / TaskRun / Artifact / Message / Modification / Permission bindings).
-- All new tables (expand-only): no existing table is touched. IDs are opaque strings (VARCHAR(64)).
-- Permission sets, acceptance criteria and operation configs are JSON text written by HierarchyStores.kt.
-- Timestamps are DATETIME(6) in UTC, as in V38.

CREATE TABLE hierarchy_activities (
    id               VARCHAR(64)   NOT NULL,
    parent_id        VARCHAR(64)   NULL,
    type             VARCHAR(16)   NOT NULL,
    name             VARCHAR(256)  NOT NULL,
    description      TEXT          NOT NULL,
    operation_kind   VARCHAR(128)  NOT NULL,
    operation_config TEXT          NOT NULL,
    domain_binds     TEXT          NOT NULL,
    scoped_binds     TEXT          NOT NULL,
    revision         BIGINT        NOT NULL DEFAULT 0,
    status           VARCHAR(32)   NOT NULL,
    created_at       DATETIME(6)   NOT NULL,
    updated_at       DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_hierarchy_activities_parent FOREIGN KEY (parent_id) REFERENCES hierarchy_activities (id)
);

CREATE TABLE hierarchy_orders (
    id                  VARCHAR(64)   NOT NULL,
    activity_id         VARCHAR(64)   NOT NULL,
    parent_id           VARCHAR(64)   NULL,
    title               VARCHAR(256)  NOT NULL,
    description         TEXT          NOT NULL,
    acceptance_criteria TEXT          NOT NULL,
    domain_binds        TEXT          NOT NULL,
    scoped_binds        TEXT          NOT NULL,
    revision            BIGINT        NOT NULL DEFAULT 0,
    status              VARCHAR(32)   NOT NULL,
    created_at          DATETIME(6)   NOT NULL,
    updated_at          DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_hierarchy_orders_activity FOREIGN KEY (activity_id) REFERENCES hierarchy_activities (id),
    CONSTRAINT fk_hierarchy_orders_parent FOREIGN KEY (parent_id) REFERENCES hierarchy_orders (id)
);

CREATE INDEX ix_hierarchy_orders_activity ON hierarchy_orders (activity_id);
CREATE INDEX ix_hierarchy_orders_parent ON hierarchy_orders (parent_id);

CREATE TABLE hierarchy_tasks (
    id          VARCHAR(64)   NOT NULL,
    order_id    VARCHAR(64)   NOT NULL,
    parent_id   VARCHAR(64)   NULL,
    title       VARCHAR(256)  NOT NULL,
    description TEXT          NOT NULL,
    exec_perms  TEXT          NOT NULL,
    status      VARCHAR(32)   NOT NULL,
    created_at  DATETIME(6)   NOT NULL,
    updated_at  DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_hierarchy_tasks_order FOREIGN KEY (order_id) REFERENCES hierarchy_orders (id),
    CONSTRAINT fk_hierarchy_tasks_parent FOREIGN KEY (parent_id) REFERENCES hierarchy_tasks (id)
);

CREATE INDEX ix_hierarchy_tasks_order ON hierarchy_tasks (order_id);
CREATE INDEX ix_hierarchy_tasks_parent ON hierarchy_tasks (parent_id);

CREATE TABLE hierarchy_task_runs (
    id         VARCHAR(64)   NOT NULL,
    task_id    VARCHAR(64)   NOT NULL,
    status     VARCHAR(32)   NOT NULL,
    created_at DATETIME(6)   NOT NULL,
    updated_at DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_hierarchy_task_runs_task FOREIGN KEY (task_id) REFERENCES hierarchy_tasks (id)
);

CREATE INDEX ix_hierarchy_task_runs_task ON hierarchy_task_runs (task_id);

CREATE TABLE hierarchy_artifacts (
    id          VARCHAR(64)   NOT NULL,
    task_run_id VARCHAR(64)   NOT NULL,
    name        VARCHAR(256)  NOT NULL,
    created_at  DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_hierarchy_artifacts_run FOREIGN KEY (task_run_id) REFERENCES hierarchy_task_runs (id)
);

CREATE TABLE hierarchy_messages (
    id              VARCHAR(64)   NOT NULL,
    sender_kind     VARCHAR(16)   NOT NULL,
    sender_id       VARCHAR(64)   NOT NULL,
    recipient_kind  VARCHAR(16)   NOT NULL,
    recipient_id    VARCHAR(64)   NOT NULL,
    type            VARCHAR(32)   NOT NULL,
    content         TEXT          NOT NULL,
    conversation_id VARCHAR(64)   NOT NULL,
    reply_to_id     VARCHAR(64)   NULL,
    created_at      DATETIME(6)   NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX ix_hierarchy_messages_recipient ON hierarchy_messages (recipient_kind, recipient_id);
CREATE INDEX ix_hierarchy_messages_conversation ON hierarchy_messages (conversation_id);

CREATE TABLE hierarchy_modification_requests (
    id                VARCHAR(64)   NOT NULL,
    target_kind       VARCHAR(16)   NOT NULL,
    target_id         VARCHAR(64)   NOT NULL,
    requester_kind    VARCHAR(16)   NOT NULL,
    requester_id      VARCHAR(64)   NOT NULL,
    approver_kind     VARCHAR(16)   NOT NULL,
    approver_id       VARCHAR(64)   NOT NULL,
    expected_revision BIGINT        NOT NULL,
    modification_kind VARCHAR(32)   NOT NULL,
    target_path       TEXT          NOT NULL,
    new_value         TEXT          NOT NULL,
    reason            TEXT          NOT NULL,
    status            VARCHAR(32)   NOT NULL,
    created_at        DATETIME(6)   NOT NULL,
    updated_at        DATETIME(6)   NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE hierarchy_permission_bindings (
    id          BIGINT        NOT NULL AUTO_INCREMENT,
    granter_kind VARCHAR(16)  NOT NULL,
    granter_id  VARCHAR(64)   NOT NULL,
    target_kind VARCHAR(16)   NOT NULL,
    target_id   VARCHAR(64)   NOT NULL,
    assignment  VARCHAR(64)   NOT NULL,
    exec_perms  TEXT          NOT NULL,
    created_at  DATETIME(6)   NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX ix_hierarchy_bindings_granter ON hierarchy_permission_bindings (granter_kind, granter_id);
CREATE INDEX ix_hierarchy_bindings_target ON hierarchy_permission_bindings (target_kind, target_id);
