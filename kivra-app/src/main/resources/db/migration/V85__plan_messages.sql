-- V85: Plan 内の議論 (docs/design/22-plan-discussion.md, 仕様 §11 §18 の `plan_messages`)。
-- 送信主体と受信主体は Planner。recipient が NULL ならその Plan の Planner 全員への共有。
-- Plan への参加は Activity 間の通信境界を変えない (§12) ので hierarchy_messages とは別物。
-- 履歴を保持する (§7.2)。編集・削除は無い。expand-only の新規テーブル。

CREATE TABLE plan_messages (
    id                   VARCHAR(64)  NOT NULL,
    plan_id              VARCHAR(64)  NOT NULL,
    sender_planner_id    VARCHAR(64)  NOT NULL,
    recipient_planner_id VARCHAR(64)  NULL,
    content              TEXT         NOT NULL,
    created_at           DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_plan_messages_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_plan_messages_sender FOREIGN KEY (sender_planner_id) REFERENCES planners (id),
    CONSTRAINT fk_plan_messages_recipient FOREIGN KEY (recipient_planner_id) REFERENCES planners (id)
);

CREATE INDEX ix_plan_messages_plan ON plan_messages (plan_id, created_at);
CREATE INDEX ix_plan_messages_recipient ON plan_messages (recipient_planner_id);
