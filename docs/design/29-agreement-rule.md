# 29. Plan の合意形成ルール

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §20 (未確定事項: 合意形成の方式)・§8 (Finalization)・§7.2 (判断)
- 前提: `docs/design/27-plan-judgement.md` (判断の記録と集計)、`docs/design/20-plan-project.md` §4/§5
- 状態: 実装済み (core / V93 / REST / MCP / UI)。**既定のルールと決定者方式は未確定のまま**
- 日付: 2027-01-02

## 1. 背景と位置づけ

仕様 §20 は合意形成の方式 (全会一致・多数決・決定者方式のどれか) を未確定としている。これまで確定 (`finalize`) は
「Review 済みの Active Revision + ACTIVE Planner 1 人以上」だけで判定し、Planner の判断 (`plan_judgements`) は
記録と集計のみだった (`docs/design/27`)。

本書は方式そのものを決めずに、**Plan ごとにルールを選べる**ようにし、確定がそのルールと判断の集計を突き合わせる。
既定は `RECORD_ONLY` (従来の条件のまま) なので、ルールを指定しない Plan と既存の Plan の挙動は変わらない。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| ルール | `RECORD_ONLY` / `UNANIMOUS` / `MAJORITY` の 3 つ |
| `RECORD_ONLY` (既定) | 判断は記録・集計するだけで、確定の条件にしない (Review 済み + ACTIVE Planner 1 人以上 のまま) |
| `UNANIMOUS` (全会一致) | 判断できる状態の Planner 全員の最新の判断が `APPROVE`。未判断・反対が 1 人でもいれば未達 |
| `MAJORITY` (多数決) | 賛同が反対を上回る (`approved > rejected`)。同数は未達。未判断は数えない |
| 集計 | `judgementSummary` と同じ。判断できる状態 (ACTIVE / THINKING / WAITING) の Planner だけを数え、離脱・解除・待機になった Planner の過去の判断は履歴に残るが数えない。同じ Planner の最新の行だけを数える |
| 選ぶ時点 | Plan の作成時 (`POST /api/plans` の `agreementRule`、MCP `kivra_plan_create` の `agreement_rule`、作成画面の選択)。省略時は `RECORD_ONLY` |
| 作成後 | 変えない (変更 API は無い)。未知の値は 400 / MCP は -32602 |
| 確定の順序 | 状態遷移 → Active Revision の一致 → (REPLAN の基準一致) → `NO_ACTIVE_PLANNERS` → ルールの検査 (`AGREEMENT_NOT_MET`、409) |
| 未達のとき | Plan は `REVIEWING` のまま (判断を足す・変えて再確定できる) |
| 監査 | 既存の `PLAN_FINALIZED` の監査イベントのまま。ルールは Plan の列で辿れる |
| DB | `plans.agreement_rule` (V93、`NOT NULL DEFAULT 'RECORD_ONLY'`、expand-only の列追加) |

## 3. 実装

### 3.1 core

- `PlanJudgement.kt`: `PlanAgreementRule` と `agreementSatisfied(rule, approved, rejected, pending)`。
- `Plan.kt`: `agreementRule: PlanAgreementRule = PlanAgreementRule.RECORD_ONLY` (既定値付きなので既存の生成箇所はそのまま)。
- `PlanManagers.kt`: `createPlan(..., agreementRule = RECORD_ONLY)`。`finalize` が `NO_ACTIVE_PLANNERS` の後に
  `agreementSatisfied` を検査し、未達は `Refusal.AGREEMENT_NOT_MET`。
- `hierarchy/Rules.kt`: `Refusal.AGREEMENT_NOT_MET` (HTTP は 409)。

### 3.2 REST / MCP

- `POST /api/plans`: 本文に任意の `agreementRule` (省略時 `RECORD_ONLY`、未知の値は 400)。`PlanJson` に `agreementRule` を追加。
- `POST /api/plans/{id}/finalize`: 未達は 409 `AGREEMENT_NOT_MET`。
- MCP `kivra_plan_create`: 任意の `agreement_rule`。`planJson` に `agreement_rule`。`kivra_plan_finalize` の説明も更新。
  `kivra_plan_judgements` の説明は「ルールが UNANIMOUS / MAJORITY のときだけ確定が見る」に更新。

### 3.3 UI

- 作成画面 (`PlanNewScreen`): 「合意形成」の選択 (記録のみ / 全会一致 / 多数決、既定は記録のみ) と説明 (`agreementRuleNote`)。
- 概要タブ: `overviewRow("合意形成", agreementRuleLabel(plan.agreementRule))`。
- Decision タブ (`PlanReviewTab`): 判断の集計の下に「合意形成: 全会一致 — 条件を満たしています / 未達 (確定できません)」を出す
  (`agreementRuleSatisfied` はサーバと同じ判定。記録のみのときは「確定の条件にはしません」と明記)。
- `PlanRules` (commonMain): `agreementRuleLabel` / `agreementRuleNote` / `agreementRuleSatisfied`。
- `ApiPlan` / `ApiClient.createPlan`: `agreementRule` を追加 (既定 `RECORD_ONLY`)。

## 4. テスト

- core `PlanAgreementTest`: 既定は記録のみで反対・未判断があっても確定できる、全会一致 (未判断・反対で未達、反対→賛同で可、
  離脱した Planner は数えない)、多数決 (同数は未達、賛同が上回れば可、未判断は数えない)。
- `PlanDbTest.agreement rule round trips through V93`。
- `PlanRoutesTest.agreement rule is chosen at creation and checked at finalize` (201 / 既定 / 400 / 409 `AGREEMENT_NOT_MET` / 判断後に 200)。
- `McpPlanToolsTest.agreement rule is chosen at creation and checked at finalize over MCP` (-32602 / `AGREEMENT_NOT_MET` / 判断後に確定・適用)。
- `PlanRulesTest.agreementRuleRulesMatchTheServer`。`MigrationChainTest` に V93。

## 5. 未確定のまま残すこと

- **どのルールを既定・組織標準にするか** (仕様 §20): 現在の既定は `RECORD_ONLY` (従来の確定条件のまま)。
- **決定者方式**: 決定者 (誰か 1 人が賛同すれば確定) は設計していない。Planner の Role に決定者を表す仕組みが無いため。
- **多数決の定義**: 暫定は「賛同 > 反対 (同数は不成立、未判断は数えない)」。過半数 (判断できる Planner の半数超) にするかは未確定。
- **作成後のルール変更**: 現在は不可 (作った時点のルールで確定まで進む)。
- **未判断の Planner への催促・期限**: 未実装 (docs/design/27 §5 のまま)。
