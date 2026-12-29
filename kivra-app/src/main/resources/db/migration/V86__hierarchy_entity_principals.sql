-- V86: caller identity bindings for the hierarchy (basic design spec §6.2 / §8.3 enforcement).
-- Binds an authenticated Task API principal (email / user / subject) to the hierarchy entities it may act as:
-- the sender of a message (§6.2) and the approver of a modification (§8.3). The comms routes and the MCP
-- message_send / modification_decide tools resolve the caller's entities from this table and refuse a
-- sender / approver the principal is not bound to, fail closed.
-- Without a binding, claiming an entity was only checked against the topology, so any ORDER_MANAGE caller could
-- send as any entity or approve as the resolved approver. The principal is compared as binary text, like
-- worker_identities.subject (V75); a bridge from a principal to its worker comes with ADR 0036 stage 2+.
-- Expand-only: one new table, no existing table touched. No FK to hierarchy_*: entity_kind is polymorphic
-- (ACTIVITY / ORDER / TASK), so the routes validate the entity's existence at bind time instead.
-- No row holds a secret: a principal is an identity reference (an email or a subject), never a token.

CREATE TABLE hierarchy_entity_principals (
    entity_kind VARCHAR(16)  NOT NULL,
    entity_id   VARCHAR(64)  NOT NULL,
    principal   VARCHAR(256) COLLATE utf8mb4_bin NOT NULL,
    created_at  DATETIME(6)  NOT NULL,
    PRIMARY KEY (entity_kind, entity_id, principal),
    CONSTRAINT ck_hierarchy_entity_principals_kind CHECK (entity_kind IN ('ACTIVITY', 'ORDER', 'TASK'))
);

CREATE INDEX ix_hierarchy_entity_principals_principal ON hierarchy_entity_principals (principal);
