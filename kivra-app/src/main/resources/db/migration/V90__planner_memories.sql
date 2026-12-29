-- V90: Planner の作業メモ (docs/design/26-plan-context-memory.md、仕様 §6.2 Memory)。
-- Planner が計画中に残す覚え書き。追記専用で、編集・削除は無い。expand-only の新規テーブル。
-- 読めるのは Plan の可視範囲 (参加者)、書けるのはその Planner 自身の意思 (REST の X-Acting-Activity)。

CREATE TABLE planner_memories (
    id         VARCHAR(64)  NOT NULL,
    plan_id    VARCHAR(64)  NOT NULL,
    planner_id VARCHAR(64)  NOT NULL,
    content    TEXT         NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_planner_memories_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_planner_memories_planner FOREIGN KEY (planner_id) REFERENCES planners (id)
);

CREATE INDEX ix_planner_memories_planner ON planner_memories (plan_id, planner_id, created_at);
