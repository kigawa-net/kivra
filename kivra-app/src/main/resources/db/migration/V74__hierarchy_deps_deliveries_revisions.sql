-- V69: dependency, delivery and revision tables for the hierarchy (basic design spec §11, remainder).
-- All new tables (expand-only). Order / Task dependencies are separate from the parent-child hierarchy (§5.1).
-- Message deliveries track the async hand-off (§6.3). Modification revisions keep the decision history (§8).

CREATE TABLE hierarchy_order_dependencies (
    order_id      VARCHAR(64)   NOT NULL,
    depends_on_id VARCHAR(64)   NOT NULL,
    created_at    DATETIME(6)   NOT NULL,
    PRIMARY KEY (order_id, depends_on_id),
    CONSTRAINT fk_hierarchy_order_deps_order FOREIGN KEY (order_id) REFERENCES hierarchy_orders (id),
    CONSTRAINT fk_hierarchy_order_deps_depends FOREIGN KEY (depends_on_id) REFERENCES hierarchy_orders (id)
);

CREATE INDEX ix_hierarchy_order_deps_depends ON hierarchy_order_dependencies (depends_on_id);

CREATE TABLE hierarchy_task_dependencies (
    task_id       VARCHAR(64)   NOT NULL,
    depends_on_id VARCHAR(64)   NOT NULL,
    created_at    DATETIME(6)   NOT NULL,
    PRIMARY KEY (task_id, depends_on_id),
    CONSTRAINT fk_hierarchy_task_deps_task FOREIGN KEY (task_id) REFERENCES hierarchy_tasks (id),
    CONSTRAINT fk_hierarchy_task_deps_depends FOREIGN KEY (depends_on_id) REFERENCES hierarchy_tasks (id)
);

CREATE INDEX ix_hierarchy_task_deps_depends ON hierarchy_task_dependencies (depends_on_id);

CREATE TABLE hierarchy_message_deliveries (
    message_id     VARCHAR(64)   NOT NULL,
    recipient_kind VARCHAR(16)   NOT NULL,
    recipient_id   VARCHAR(64)   NOT NULL,
    status         VARCHAR(32)   NOT NULL,
    created_at     DATETIME(6)   NOT NULL,
    updated_at     DATETIME(6)   NOT NULL,
    PRIMARY KEY (message_id),
    CONSTRAINT fk_hierarchy_deliveries_message FOREIGN KEY (message_id) REFERENCES hierarchy_messages (id)
);

CREATE INDEX ix_hierarchy_deliveries_recipient ON hierarchy_message_deliveries (recipient_kind, recipient_id);

CREATE TABLE hierarchy_modification_revisions (
    request_id  VARCHAR(64)   NOT NULL,
    seq         BIGINT        NOT NULL,
    from_status VARCHAR(32)   NOT NULL,
    to_status   VARCHAR(32)   NOT NULL,
    created_at  DATETIME(6)   NOT NULL,
    PRIMARY KEY (request_id, seq),
    CONSTRAINT fk_hierarchy_mod_revisions_request FOREIGN KEY (request_id) REFERENCES hierarchy_modification_requests (id)
);
