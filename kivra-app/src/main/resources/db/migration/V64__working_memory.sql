CREATE TABLE working_memory (
    execution_id  VARCHAR(200) NOT NULL,
    entry_key     VARCHAR(200) NOT NULL,
    value_text    TEXT         NOT NULL,
    value_bytes   INT          NOT NULL,
    expires_at_ms BIGINT       NOT NULL,
    PRIMARY KEY (execution_id, entry_key)
);

CREATE INDEX ix_working_memory_expires_at ON working_memory (expires_at_ms);

CREATE TABLE working_memory_handoff (
    handoff_id        VARCHAR(200) NOT NULL PRIMARY KEY,
    from_execution_id VARCHAR(200) NOT NULL,
    to_execution_id   VARCHAR(200) NOT NULL,
    task_id           VARCHAR(200) NOT NULL,
    payload           TEXT         NOT NULL,
    created_at_ms     BIGINT       NOT NULL,
    expires_at_ms     BIGINT       NOT NULL
);

CREATE INDEX ix_working_memory_handoff_expires_at ON working_memory_handoff (expires_at_ms);
