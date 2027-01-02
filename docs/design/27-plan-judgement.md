# 27. Planner の判断 (Revision への賛同・反対)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §7.2 (発言・提案・判断の履歴保持)・§8 (Review)・§20 (合意形成の未確定事項)
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Revision)、`docs/design/22-plan-discussion.md` (Discussion)、`docs/design/23-acting-activity.md` (本人操作)
- 状態: 実装済み (core / V91 / REST / MCP / UI)。**確定への反映**: Plan ごとの合意形成ルール (`docs/design/29-agreement-rule.md`、V93) で `UNANIMOUS` / `MAJORITY` を選んだとき確定がこの集計を見る (既定は `RECORD_ONLY` で見ない)
- 日付: 2026-12-31

## 1. 背景と位置づけ

§7.2 は離脱・解除でも「発言・提案・判断の履歴保持」を求める。発言は Discussion (`docs/design/22`)、提案は Revision
(`docs/design/20`) で残るが、**Planner の判断** (Revision への賛同・反対) は記録する場所がなかった。
Review (`openReview`) は状態を変えるだけで、誰がどう判断したかは残らない。

本書は Planner の判断を **追記専用の記録** として残し、Revision ごとの集計 (賛同・反対・未判断) を返せるようにする。

**確定 (`finalize`) の条件は変えない**。全会一致・多数決・決定者方式のどれを採るかは仕様 §20 の未確定事項で、
現状は「Review 済みの Active Revision + ACTIVE Planner 1 人以上」のまま ([JudgementSummary] は参照できるが確定は見ない)。
方式が決まったときは `PlanManager.finalize` が `judgementSummary` を見るだけで済むように、集計を先に用意する。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| 判断の対象 | Plan の Revision (Active に限らず履歴の Revision にも記録できる。別 Plan の Revision は `INVALID_TARGET`) |
| 判断の種類 | `APPROVE` (賛同) / `REJECT` (反対) |
| 判断できる Planner | その Plan に属し、提案できる状態 (`canAuthorRevision`: ACTIVE / THINKING / WAITING) の Planner。SUSPENDED / LEFT / REMOVED は不可 (提案と同じ) |
| 判断できる Plan 状態 | PLANNING / REVIEWING (Revision を提案できる状態と同じ)。一時停止中・確定後は読み取りだけ (`WRONG_STATUS`) |
| 履歴 | 追記専用。判断を変えた場合は **新しい行** で残し、同じ Planner の最新の行が現在の判断 (上書き・削除はしない) |
| コメント | 任意、2000 文字まで (`MAX_JUDGEMENT_COMMENT_LENGTH`) |
| 集計 | 判断できる状態の Planner ごとの最新の判断で賛同・反対・未判断を数える。離脱・解除・待機になった Planner の過去の判断は履歴に残るが集計には入らない |
| 書き込みの主体 | その Planner の本人操作。REST は `X-Acting-Activity` (または通常モードの操作主体) を対応 Activity と一致検査 (docs/design/23)。MCP は通常モードで `actingAllows` |
| 権限 | 読み取り `READ` (Plan の可視範囲)、書き込み `ORDER_MANAGE` (既存の Plan 書き込みと同じ) |
| 確定への影響 | Plan の `agreementRule` が `RECORD_ONLY` (既定) なら **無い**。`UNANIMOUS` / `MAJORITY` のときは確定がこの集計を検査する (2027-01-02、`docs/design/29-agreement-rule.md`)。UI と API はルールに応じて「確定の条件にはしない」か「未達 (確定できません)」を出す |

## 3. 実装

### 3.1 core

- `kivra-core/.../core/plan/PlanJudgement.kt`: `PlanJudgementId` / `JudgementVerdict` / `PlanJudgement` /
  `MAX_JUDGEMENT_COMMENT_LENGTH` / `PlanJudgementResult` / `JudgementSummary`。
- `PlanStores.kt`: `PlanJudgementStore` (`ofRevision` / `ofPlan` / `put`) と `InMemoryPlanJudgementStore`。順序は `(createdAt, id)` 昇順。
- `PlanManagers.kt`: `PlanManager` に `judgements: PlanJudgementStore`・`newJudgementId` を追加。
  `judgementsOf(planId, revisionId)` / `judge(planId, revisionId, plannerId, verdict, comment)` / `judgementSummary(planId, revisionId)`。

### 3.2 DB (V91)

```sql
CREATE TABLE plan_judgements (
    id          VARCHAR(64)  NOT NULL,
    plan_id     VARCHAR(64)  NOT NULL,   -- plans(id) ON DELETE CASCADE
    revision_id VARCHAR(64)  NOT NULL,   -- plan_revisions(id)
    planner_id  VARCHAR(64)  NOT NULL,   -- planners(id)
    verdict     VARCHAR(16)  NOT NULL,   -- APPROVE / REJECT
    comment     TEXT         NOT NULL,
    created_at  DATETIME(6)  NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX ix_plan_judgements_revision ON plan_judgements (plan_id, revision_id, created_at);
```

- `db/PlanTables.kt`: `PlanJudgementsTable`。`db/PlanStores.kt`: `DbPlanJudgementStore`。
- `Application.kt`: `PlanManager(judgements = DbPlanJudgementStore(database))`。

### 3.3 REST

| メソッド / パス | 権限 | 内容 |
|---|---|---|
| `GET /api/plans/{id}/revisions/{revisionId}/judgements` | `READ` | `{summary: {revisionId, approved, rejected, pending}, judgements: [...]}`。Plan / Revision が無ければ 404、範囲外は 403 |
| `POST /api/plans/{id}/revisions/{revisionId}/judgements` | `ORDER_MANAGE` | 本文 `{plannerId, verdict, comment?}` → 201 `PlanJudgementJson`。本人操作の一致検査 (400 `ACTING_REQUIRED` / 403 `ACTING_MISMATCH`)、状態は 409 `WRONG_STATUS`、Planner は 400 `NOT_PLANNER`、別 Plan の Revision は 409 `INVALID_TARGET`、不明な verdict は 400 |

### 3.4 MCP

- 読み取り `kivra_plan_judgements` (`kivra.plan.read` / `READ`): `plan_id` / `revision_id` → 集計と履歴。
  コメントはテキスト有効時のみ運用者に返し、AI principal には返さない。
- 書き込み `kivra_plan_judge` (`kivra.plan.write` / `ORDER_MANAGE`、書き込みスイッチが必要):
  `plan_id` / `revision_id` / `planner_id` / `verdict` / 任意の `comment`。通常モードは操作主体がその Planner の Activity と一致すること。

### 3.5 UI

- Decision タブ (Active Revision のレビュー画面) に「Planner の判断 (賛同・反対)」欄: 集計 (賛同 n · 反対 n · 未判断 n、
  「確定の条件には影響しない記録です」の注記) と Planner ごとの最新の判断 (コメントつき)。
- 判断の記録フォーム (Planner・賛同/反対・コメント): 運用者で、Plan が PLANNING / REVIEWING、Planner が判断できる状態のとき。
  主体が一致しないときはヘッダの「操作:」への案内を出し、ボタンを無効にする。
- `PlanRules` (commonMain): `canJudgeAsPlanner(status)` / `judgementVerdictLabel(verdict)`。
- `ApiClient`: `getPlanJudgements` / `judgePlanRevision`。モデルは `ApiPlanJudgements` / `ApiPlanJudgement` / `ApiPlanJudgementSummary`。

## 4. テスト

- core `PlanJudgementTest`: 記録と集計 (未判断 → 賛同/反対 → 判断の変更で履歴が残り集計は最新)、離脱した Planner の扱い、
  確定が集計を見ないこと、拒否 (未知の Plan / Revision、別 Plan の Revision と Planner、長すぎるコメント、SUSPENDED / LEFT、
  一時停止中・確定後)。
- `PlanDbTest.judgements round trip through V91`。
- `PlanRoutesTest.judgements are recorded and summed for a revision`: 400/403 (主体検査)・201・`GET` の集計と履歴・404・400。
- `McpPlanToolsTest`: `kivra_plan_judge`・`kivra_plan_judgements`・コメントの出し分け。
- `PlanRulesTest.judgementRulesMatchTheServer`。`MigrationChainTest` に V91、`RolesCoverageArchitectureTest` に新ルート・ツールを追加。

## 5. 未確定のまま残すこと

- **合意形成の方式** (仕様 §20): どのルールを標準にするかは未確定 (Plan ごとに選べる仕組みと既定 `RECORD_ONLY` は `docs/design/29-agreement-rule.md`)。
- Planner ごとの招待・確定の権限 (API 層では未分化、`ORDER_MANAGE`)。
- 判断の取り下げ (現在は反対 → 賛同のように反対側の判断で上書き。取り下げのみの操作は無い)。
- 判断の期限・リマインダ (未判断の Planner への通知は未実装)。
