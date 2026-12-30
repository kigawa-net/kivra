-- V91: Planner の判断 (docs/design/27-plan-judgement.md、仕様 §7.2「判断の履歴保持」・§8 Review)。
-- Planner が Plan の Revision に下す賛同 (APPROVE) / 反対 (REJECT)。判断を変えた場合は新しい行で残す
-- (同じ Planner の最新の行が現在の判断)。追記専用で、書き換え・削除は無い。expand-only の新規テーブル。
-- 確定 (finalize) の条件は変えない (合意形成の方式は仕様 §20 の未確定事項。集計はアプリ側で行う)。

CREATE TABLE plan_judgements (
    id          VARCHAR(64)  NOT NULL,
    plan_id     VARCHAR(64)  NOT NULL,
    revision_id VARCHAR(64)  NOT NULL,
    planner_id  VARCHAR(64)  NOT NULL,
    verdict     VARCHAR(16)  NOT NULL,
    comment     TEXT         NOT NULL,
    created_at  DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_plan_judgements_plan FOREIGN KEY (plan_id) REFERENCES plans (id) ON DELETE CASCADE,
    CONSTRAINT fk_plan_judgements_revision FOREIGN KEY (revision_id) REFERENCES plan_revisions (id),
    CONSTRAINT fk_plan_judgements_planner FOREIGN KEY (planner_id) REFERENCES planners (id)
);

CREATE INDEX ix_plan_judgements_revision ON plan_judgements (plan_id, revision_id, created_at);
