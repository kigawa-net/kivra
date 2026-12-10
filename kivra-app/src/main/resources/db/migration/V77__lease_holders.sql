-- V70: lease holder linkage (ADR 0033 stage 3, slice 1). Expand only: two nullable columns, two seed rows, no
-- change to an existing column. The lease_owner / claimed_by strings keep their values (the fencing compares them);
-- holder_worker_id is the linkage to workers only. History keeps NULL (the holder is unknown for old rows).
-- Old Writers keep working: none of their INSERTs names the new columns.
-- System workers use fixed zero-prefixed ids (never a ULID an assignee could take); agent (AGENT_SUB) identities land later.

ALTER TABLE development_runs ADD COLUMN holder_worker_id CHAR(26) NULL;
ALTER TABLE development_runs ADD CONSTRAINT fk_development_runs_holder_worker FOREIGN KEY (holder_worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_development_runs_holder_worker ON development_runs (holder_worker_id);

ALTER TABLE coding_attempts ADD COLUMN holder_worker_id CHAR(26) NULL;
ALTER TABLE coding_attempts ADD CONSTRAINT fk_coding_attempts_holder_worker FOREIGN KEY (holder_worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_coding_attempts_holder_worker ON coding_attempts (holder_worker_id);

-- System holders (ADR 0033 decision 3.41): the orchestrator loop and the selfdev runner. display_name is text only.
INSERT INTO workers (worker_id, kind, display_name, state, version, created_at, updated_at) VALUES
    ('00000000000000000000000001', 'SYSTEM', 'orchestrator', 'ACTIVE', 0, NOW(6), NOW(6)),
    ('00000000000000000000000002', 'SYSTEM', 'selfdev-runner', 'ACTIVE', 0, NOW(6), NOW(6));
