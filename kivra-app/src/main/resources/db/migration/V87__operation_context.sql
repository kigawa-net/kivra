-- V87: ユーザーの操作主体 (User Activity) と特権モード、監査記録。Expand-only: three new tables.
--
-- hierarchy_user_activity_members: 認証ユーザー (owner key) と User Activity の対応。通常モードは対応する
--   ACTIVE な USER Activity のみを操作主体として選べる。owner key はログ・応答に返さない。
-- operation_mode_grants: 特権モードの短期トークン (ハッシュのみ)。principal 本人・未失効・未期限切れで、
--   かつ現在もサーバ側で特権権限を持つときだけ有効。
-- operation_audit_events: 操作モード・認証ユーザー (actor_ref = sha256 の先頭 12 hex)・操作主体・対象を追記専用で残す。

CREATE TABLE hierarchy_user_activity_members (
    activity_id VARCHAR(64)  NOT NULL,
    owner_key   VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
    created_at  DATETIME(6)  NOT NULL,
    PRIMARY KEY (activity_id, owner_key)
);

CREATE INDEX idx_hierarchy_user_activity_owner ON hierarchy_user_activity_members (owner_key);

CREATE TABLE operation_mode_grants (
    token_hash    CHAR(64)     NOT NULL,
    principal_key VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
    issued_at     DATETIME(6)  NOT NULL,
    expires_at    DATETIME(6)  NOT NULL,
    revoked_at    DATETIME(6)  NULL,
    PRIMARY KEY (token_hash)
);

CREATE INDEX idx_operation_mode_grants_principal ON operation_mode_grants (principal_key);

CREATE TABLE operation_audit_events (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    occurred_at        DATETIME(6)  NOT NULL,
    actor_ref          CHAR(12)     NOT NULL,
    operation_mode     VARCHAR(16)  NOT NULL,
    acting_activity_id VARCHAR(64)  NULL,
    action             VARCHAR(128) NOT NULL,
    target             VARCHAR(255) NULL,
    result             VARCHAR(32)  NOT NULL,
    detail             VARCHAR(255) NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_operation_audit_actor ON operation_audit_events (actor_ref);
