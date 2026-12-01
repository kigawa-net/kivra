CREATE TABLE selfdev_post_merge_watch (
    run_id       VARCHAR(64)  NOT NULL PRIMARY KEY,
    repo         VARCHAR(200) NOT NULL,
    pr_number    INT          NOT NULL,
    merge_sha    CHAR(40)     NOT NULL,
    merged_at_ms BIGINT       NOT NULL,
    deadline_ms  BIGINT       NOT NULL,
    state        VARCHAR(16)  NOT NULL,
    checked_ms   BIGINT       NULL,
    reason_code  VARCHAR(64)  NULL
);

CREATE INDEX ix_post_merge_watch_state ON selfdev_post_merge_watch (state, deadline_ms);
