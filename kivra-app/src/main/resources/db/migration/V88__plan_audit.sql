-- V88: Plan / Project の監査ログ (docs/design/24-plan-audit.md, 仕様 §19 Audit)。
-- Plan / Project の操作 (作成・提案・評価・確定・適用・状態変更) と、Project の生成・改変の理由を
-- 追記専用で残す。書き換え・削除は無い。expand-only の新規テーブル。
-- plan_id は Plan に紐づく操作だけ (Project の状態変更は NULL)。project_id は Project に紐づく操作だけ。
-- actor_activity_id は通常モードの操作主体 (User Activity。特権モード・LEGACY では NULL)。

CREATE TABLE plan_audit_events (
    id                 VARCHAR(64)  NOT NULL,
    plan_id            VARCHAR(64)  NULL,
    project_id         CHAR(26)     NULL,
    action             VARCHAR(32)  NOT NULL,
    reason             TEXT         NOT NULL,
    detail             VARCHAR(500) NULL,
    actor_activity_id  VARCHAR(64)  NULL,
    occurred_at        DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_plan_audit_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_plan_audit_project FOREIGN KEY (project_id) REFERENCES projects (project_id)
);

CREATE INDEX ix_plan_audit_plan ON plan_audit_events (plan_id, occurred_at);
CREATE INDEX ix_plan_audit_project ON plan_audit_events (project_id, occurred_at);
