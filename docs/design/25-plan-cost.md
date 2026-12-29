# 25. Planner の計画策定費用 (Cost)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §6.2 (Planner の Cost)・§13 (Budget)・§19 (Budget)
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Project)、`docs/design/18-activity-order-task-hierarchy.md` (Activity の Budget)
- 状態: 実装済み (core / V89 / REST / MCP / UI)
- 日付: 2026-12-30

## 1. 背景と位置づけ

仕様 §6.2 の Planner の属性のうち Cost は未実装だった。§13 は「Activity の Budget は Plan 間で複製しない」
「Planner の費用計上は未実装」としていた。

Plan は Activity の Budget を複製せず、**Planner の対応 Activity の既存 Budget から消費する**。
同じ Activity は複数の Plan で Planner になれるため、費用は Plan と Planner にも帰属させ、
Plan ごとの計画策定費用 (Planner 別・通貨別の合計) を出せるようにする。

`docs/design/20-plan-project.md` §10 に残る **Project の独立予算・適用時の予算確保 (§19, §20 未確定)** は
ここでは決めない (`ProjectDefinition.budget` は見積りの記録のままで、予算の引当ては行わない)。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| 記録の単位 | `planner_costs` (V89) の 1 行 = 1 回の費用記録。plan / planner / activity / 金額 / 通貨 / 費用種別 / 備考 / 時刻 |
| 予算からの消費 | 記録時に Planner の対応 Activity の Budget から消費する。hierarchy の `CostEntry` を 1 件書く (executor = その Activity、`CostType` は入力、既定 `LLM`) |
| 予算の検査 | `BudgetManager.recordCost` が同じ通貨の全 Budget の利用可能額を検査し、足りなければ `INSUFFICIENT_BUDGET` で拒否する (費用も CostEntry も書かない)。Budget が無い Activity は制限なしで記録する |
| 記録できる Planner | その Plan に属する Planner。LEFT / REMOVED の Planner も、実際に使った費用は記録できる (履歴として残す) |
| 記録できる計画状態 | 問わない (確定・適用の後の費用も記録できる) |
| 金額 | 正の整数 (`amountMinor > 0`、通貨つき)。0 以下は `INVALID_MODIFICATION` |
| 備考 | 上限 500 文字 (`MAX_PLANNER_COST_NOTE_LENGTH`)。超えると `INVALID_MODIFICATION` |
| 書き換え・削除 | 無い (追記専用)。訂正は別の記録として残す |
| 権限 | 読み取り `READ` (Plan の可視範囲に従う)、書き込み `ORDER_MANAGE` (費用の計上は運用者の操作。本人操作の主体確認は適用しない) |
| 集計 | Plan 全体と Planner 別に通貨別の合計 (`CostTotal`: currency / amountMinor / entries)。Planner 別は記録のある Planner だけを参加順 |
| 監査 | 費用の記録は `operation_audit_events` に残る (HTTP の操作監査)。Plan の監査ログ (`docs/design/24`) の対象外 (生成・改変理由ではない) |

## 3. 実装

### 3.1 core

- `kivra-core/.../core/plan/PlanCost.kt`: `PlannerCost` / `PlanCostId` / `PlanCostResult` / `sumPlannerCosts` / `MAX_PLANNER_COST_NOTE_LENGTH`。
- `PlanStores.kt`: `PlanCostStore` (`ofPlan` / `put`) と `InMemoryPlanCostStore`。順序は `(createdAt, id)` 昇順。
- `kivra-core/.../core/hierarchy/BudgetManager.kt`: `recordCost(activityId, executor, costType, amount)` を追加。
  予約を挟まない単発の費用記録で、利用可能額を検査してから `CostEntry` を書く。
- `PlanManagers.kt`: `PlanManager` に `costs: PlanCostStore`・`budgets: BudgetManager?`・`newCostId` を追加。
  `costsOf(planId)` / `costTotals(planId)` / `costTotalsByPlanner(planId)` / `recordPlannerCost(planId, plannerId, amount, costType = LLM, note = "")`。

### 3.2 DB (V89)

```sql
CREATE TABLE planner_costs (
    id           VARCHAR(64)  NOT NULL,
    plan_id      VARCHAR(64)  NOT NULL,   -- plans(id) ON DELETE CASCADE
    planner_id   VARCHAR(64)  NOT NULL,   -- planners(id)
    activity_id  VARCHAR(64)  NOT NULL,   -- hierarchy_activities(id) (費用を消費する Activity)
    amount_minor BIGINT       NOT NULL CHECK (amount_minor > 0),
    currency     VARCHAR(16)  NOT NULL,
    cost_type    VARCHAR(32)  NOT NULL,
    note         VARCHAR(500) NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX ix_planner_costs_plan ON planner_costs (plan_id, created_at);
```

- `db/PlanTables.kt`: `PlannerCostsTable`。`db/PlanStores.kt`: `DbPlanCostStore`。
- `Application.kt`: `hierarchyBudgets` の生成を `PlanManager` の前に移し、`PlanManager(costs = DbPlanCostStore(database), budgets = hierarchyBudgets)` を渡す。

### 3.3 REST

| メソッド / パス | 権限 | 内容 |
|---|---|---|
| `GET /api/plans/{id}/costs` | `READ` | `{planners: [{plannerId, activityId, totals}], total, costs}`。Plan が無ければ 404、範囲外は 403 |
| `POST /api/plans/{id}/planners/{plannerId}/costs` | `ORDER_MANAGE` | 本文 `{amountMinor, currency="JPY", costType="LLM", note=""}` → 201 `PlannerCostJson`。計画・Planner が無ければ 404、不正な本文は 400、予算不足は 409 `INSUFFICIENT_BUDGET` |

### 3.4 MCP

- 読み取り `kivra_plan_costs` (`kivra.plan.read` / `READ`): Planner 別合計・全体合計・記録一覧。`note` はテキスト有効時のみ運用者に返し、AI principal には返さない。
- 書き込み `kivra_plan_cost_add` (`kivra.plan.write` / `ORDER_MANAGE`、MCP の書き込みスイッチが必要): `plan_id` / `planner_id` / `amount_minor` (正の整数) / 任意の `currency`・`cost_type`・`note`。

### 3.5 UI

- 概要タブに「計画策定費用」の合計 (`formatPlanCostTotals`: `"1200 JPY"`、記録なしは「未記録」)。
- Planners タブの各 Planner のカードに「計画費用: …」。運用者には「計画策定費用を記録」フォーム (Planner・金額・備考) を出す。
- `ApiClient`: `getPlanCosts` / `recordPlanPlannerCost`。モデルは commonMain の `ApiPlanCosts` / `ApiPlanPlannerCost` / `ApiPlanCostTotal`。

## 4. テスト

- core `PlanCostTest`: Planner 別・通貨別の記録と合計、Activity の `CostEntry` への消費、不正入力・別 Plan の Planner の拒否、
  予算不足 (`INSUFFICIENT_BUDGET`) で消費も記録も増えないこと、残額ちょうど・別通貨の扱い、離脱後の記録、予算なしの記録。
- `PlanDbTest.planner costs round trip through V89`。
- `PlanRoutesTest.planning costs are recorded and summed per planner`: 201・`GET /costs` の集計・400・404。
- `McpPlanToolsTest`: `kivra_plan_cost_add`・`kivra_plan_costs`・note のテキスト出し分け。
- `PlanRulesTest.formatPlanCostTotalsShowsCurrenciesOrUnrecorded`。`MigrationChainTest` に V89、`RolesCoverageArchitectureTest` に新ルート・ツールを追加。

## 5. 未確定のまま残すこと

- **Project の独立予算と適用時の予算確保** (§19, §20)。`ProjectDefinition.budget` は見積りの記録のままで、適用時に予算を引当てるかは決めていない。
- 費用記録の冪等性 (同じ呼び出しの再送を 1 件にまとめるキー)。現状は 1 回の POST = 1 件の記録。
- 費用の自動計上 (LLM 呼び出しの実費を Planner に自動で紐づける配線)。現状は運用者の記録。
- 集計の期間 (Activity の Budget は期間を持つが、Plan の費用合計は期間で絞らない)。
