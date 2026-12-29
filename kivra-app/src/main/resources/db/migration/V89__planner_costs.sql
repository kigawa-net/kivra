-- V89: Planner の計画策定費用 (docs/design/25-plan-cost.md、仕様 §6.2 Cost / §13)。
-- 1 行 = 1 回の費用記録。Plan と Planner に帰属し、対応する Activity の予算から消費する
-- (予算の消費自体は V81 の hierarchy_cost_entries に CostEntry として記録する)。
-- 追記専用で、書き換え・削除は無い。expand-only の新規テーブル。

CREATE TABLE planner_costs (
    id           VARCHAR(64)  NOT NULL,
    plan_id      VARCHAR(64)  NOT NULL,
    planner_id   VARCHAR(64)  NOT NULL,
    activity_id  VARCHAR(64)  NOT NULL,
    amount_minor BIGINT       NOT NULL,
    currency     VARCHAR(16)  NOT NULL,
    cost_type    VARCHAR(32)  NOT NULL,
    note         VARCHAR(500) NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_planner_costs_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_planner_costs_planner FOREIGN KEY (planner_id) REFERENCES planners (id),
    CONSTRAINT fk_planner_costs_activity FOREIGN KEY (activity_id) REFERENCES hierarchy_activities (id),
    CONSTRAINT ck_planner_costs_amount CHECK (amount_minor > 0)
);

CREATE INDEX ix_planner_costs_plan ON planner_costs (plan_id, created_at);
