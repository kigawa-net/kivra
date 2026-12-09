-- V68: workers (ADR 0033 stage 1). Expand-only: two new tables, backfilled from the assignee store. V1 .. V67 are not
-- edited. Nothing reads these tables yet, so this migration alone changes no behaviour.
-- Times are UTC DATETIME(6). No row holds a secret: identities carry owner keys and token hashes, which are never logged or audited
-- (events carry hashed references only).
-- A worker is the subject that performs work (HUMAN, AI, AGENT, SYSTEM, LLM). An assignee row becomes exactly one worker row with the
-- same id; the kind is derived from the assignee's role (AI -> AI, AI_APPROVER -> LLM, anything else -> HUMAN). The agent (AGENT) and
-- system (SYSTEM) workers that have no assignee row come in a later change (stage 3); until then every worker has an assignee twin.
-- Assignee writes must keep workers in sync (dual write, enforced when the readers land in stage 2); this migration only backfills history.

-- workers: one row per execution subject. worker_id reuses the assignee_id (ULID) 1:1 for assignee-derived rows. state is ACTIVE or
-- DISABLED, mirrored from the assignee; version is the optimistic lock, mirrored too.
CREATE TABLE workers (
    worker_id     CHAR(26)     NOT NULL,                                -- ULID (assignee_id for assignee-derived rows)
    kind          VARCHAR(16)  NOT NULL,                                -- HUMAN, AI, AGENT, SYSTEM, LLM
    display_name  VARCHAR(64)  NOT NULL,                                -- NFC, trimmed, 1..64 code points; shown as text only
    state         VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    version       BIGINT       NOT NULL DEFAULT 0,
    created_at    DATETIME(6)  NOT NULL,
    updated_at    DATETIME(6)  NOT NULL,
    PRIMARY KEY (worker_id),
    CONSTRAINT ck_workers_kind CHECK (kind IN ('HUMAN', 'AI', 'AGENT', 'SYSTEM', 'LLM')),
    CONSTRAINT ck_workers_state CHECK (state IN ('ACTIVE', 'DISABLED')),
    CONSTRAINT ck_workers_name CHECK (CHAR_LENGTH(display_name) BETWEEN 1 AND 64)
);
CREATE INDEX ix_workers_kind ON workers (kind, state);

-- Backfill: every assignee becomes a worker with the same id. The kind follows the assignee's own role; a project membership with a
-- different role does not change it (the real data check for mixed rows happens before stage 2).
INSERT INTO workers (worker_id, kind, display_name, state, version, created_at, updated_at)
SELECT assignee_id,
       CASE role WHEN 'AI' THEN 'AI' WHEN 'AI_APPROVER' THEN 'LLM' ELSE 'HUMAN' END,
       display_name, state, version, created_at, updated_at
FROM selfdev_assignees;

-- worker_identities: how a worker authenticates. One subject belongs to one worker (PRIMARY KEY). KEYCLOAK_SUB is the owner key from
-- selfdev_assignee_members; TOKEN is the token_hash from selfdev_assignee_tokens (revoked tokens are not backfilled, and a TOKEN
-- lookup must always re-check expiry and revocation against selfdev_assignee_tokens); AGENT_SUB is reserved for stage 3.
CREATE TABLE worker_identities (
    worker_id     CHAR(26)     NOT NULL,
    identity_kind VARCHAR(16)  NOT NULL,                                -- KEYCLOAK_SUB, TOKEN, AGENT_SUB
    subject       VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,           -- owner key or token hash; compared as binary text
    created_at    DATETIME(6)  NOT NULL,
    PRIMARY KEY (identity_kind, subject),
    CONSTRAINT fk_worker_identities_worker FOREIGN KEY (worker_id) REFERENCES workers (worker_id),
    CONSTRAINT ck_worker_identities_kind CHECK (identity_kind IN ('KEYCLOAK_SUB', 'TOKEN', 'AGENT_SUB'))
);
CREATE INDEX ix_worker_identities_worker ON worker_identities (worker_id);

-- Backfill: owner keys first, then live (non-revoked) token hashes. Both sources are UNIQUE per subject, so the joint key holds.
INSERT INTO worker_identities (worker_id, identity_kind, subject, created_at)
SELECT assignee_id, 'KEYCLOAK_SUB', owner_key, created_at FROM selfdev_assignee_members;

INSERT INTO worker_identities (worker_id, identity_kind, subject, created_at)
SELECT assignee_id, 'TOKEN', token_hash, created_at FROM selfdev_assignee_tokens WHERE revoked_at IS NULL;
