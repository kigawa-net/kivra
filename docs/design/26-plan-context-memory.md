# 26. Planner の Context と Memory

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §6.2 Context・Memory
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Project)、`docs/design/22-plan-discussion.md` (Discussion)、`docs/design/23-acting-activity.md` (本人操作)
- 状態: 実装済み (core / V90 / REST / MCP / UI)
- 日付: 2026-12-30

## 1. 背景と位置づけ

仕様 §6.2 の Planner の属性のうち、Context と Memory が未実装だった (Role / Status / 参加時刻 は最初から、
Cost は `docs/design/25-plan-cost.md`、Messages は Discussion (22)、Proposals は Revision で実装済み)。
これで §6.2 の項目がすべて揃う。

- **Context** は Planner が計画を判断するための文脈 (Plan の状態・参加者・Active Revision・対象 Project・
  議論・自分の作業メモ) を **サーバが合成して返す読み取りビュー** とする。保存はしない (常に最新)。
- **Memory** は Planner が計画中に残す作業メモを **Plan 専用の追記専用テーブル** に保存する。
  Kivra の長期記憶 (recl、`docs/design/06-memory-architecture.md`) は使わない (Plan の履歴と一緒に残し、Plan の可視範囲で読む)。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| Context の返すもの | `plan` / `planner` / `planners` (参加者全員) / `activeRevision` (Definition と rationale) / `targetProject` (REPLAN のとき現在の Project) / `messages` (Discussion) / `memories` (その Planner の作業メモ) |
| Context の永続化 | しない。読むたびに現在の状態から合成する (`PlanManager.contextOf`) |
| Context の対象 | Plan とその Plan に属する Planner があるときだけ (それ以外は null / 404) |
| Memory の保存先 | `planner_memories` (V90)。1 行 = 1 件。plan / planner / 本文 (1〜2000 文字) / 時刻。追記専用で編集・削除なし |
| Memory を書ける Planner | Plan に属する Planner で、議論に参加できる状態 (`canDiscuss(plan.status)` と `canSpeakInDiscussion(planner.status)`)。SUSPENDED は書ける、LEFT / REMOVED は書けない (§7.2) |
| Memory を書ける Plan 状態 | INVITING / PLANNING / REVIEWING / SUSPENDED。**確定以降 (FINALIZED とその後) は読み取りだけ** (議論と同じ、§7.2 履歴保持) |
| Memory を読める範囲 | Plan の可視範囲 (参加者)。Context と同じく Plan の範囲で読める (メモは Planner 専用だが Plan は共有の計画空間) |
| 書き込みの主体 | その Planner の本人操作。REST は `X-Acting-Activity`(または V87 の通常モードの操作主体) を対応 Activity と一致検査する (docs/design/23)。MCP は通常モードで `actingAllows` |
| 権限 | 読み取り `READ`、書き込み `ORDER_MANAGE` (既存の Plan 書き込みと同じ。専用認可は未確定のまま) |
| 備考 | 本文は空・制御だけを拒否 (isNotBlank)。上限 2000 文字 (`MAX_PLANNER_MEMORY_LENGTH`) |
| 監査 | Memory の書き込みは `operation_audit_events` (HTTP 操作監査) に残る。Plan の監査ログ (`docs/design/24`) の対象外 |

## 3. 実装

### 3.1 core

- `kivra-core/.../core/plan/PlanMemory.kt`: `PlannerMemoryId` / `PlannerMemory` / `MAX_PLANNER_MEMORY_LENGTH` /
  `PlanMemoryResult` / `PlannerContext`。
- `PlanStores.kt`: `PlannerMemoryStore` (`ofPlan` / `ofPlanner` / `put`) と `InMemoryPlannerMemoryStore`。順序は `(createdAt, id)` 昇順。
- `PlanManagers.kt`: `PlanManager` に `memories: PlannerMemoryStore`・`newMemoryId` を追加。
  `memoriesOf(planId)` / `memoriesOf(planId, plannerId)` / `addMemory(planId, plannerId, content)` / `contextOf(planId, plannerId)`。

### 3.2 DB (V90)

```sql
CREATE TABLE planner_memories (
    id         VARCHAR(64)  NOT NULL,
    plan_id    VARCHAR(64)  NOT NULL,   -- plans(id) ON DELETE CASCADE
    planner_id VARCHAR(64)  NOT NULL,   -- planners(id)
    content    TEXT         NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX ix_planner_memories_planner ON planner_memories (plan_id, planner_id, created_at);
```

- `db/PlanTables.kt`: `PlannerMemoriesTable`。`db/PlanStores.kt`: `DbPlannerMemoryStore`。
- `Application.kt`: `PlanManager(memories = DbPlannerMemoryStore(database))`。

### 3.3 REST

| メソッド / パス | 権限 | 内容 |
|---|---|---|
| `GET /api/plans/{id}/planners/{plannerId}/context` | `READ` | Planner のコンテキスト (`PlanPlannerContextJson`)。Plan / Planner が無ければ 404、範囲外は 403 |
| `GET /api/plans/{id}/planners/{plannerId}/memory` | `READ` | その Planner の作業メモ一覧 (記録順)。確定後も読める |
| `POST /api/plans/{id}/planners/{plannerId}/memory` | `ORDER_MANAGE` | 本文 `{content}` → 201 `PlannerMemoryJson`。本人操作の一致検査 (400 `ACTING_REQUIRED` / 403 `ACTING_MISMATCH`)、確定後は 409 `WRONG_STATUS`、LEFT/REMOVED は 400 `NOT_PLANNER`、不正な本文は 400 `INVALID_MODIFICATION` |

### 3.4 MCP

- 読み取り `kivra_plan_context` (`kivra.plan.read` / `READ`): `plan_id` と `planner_id` を受け取り、
  コンテキストの JSON を返す。名前・説明・rationale・Definition・メッセージ本文・メモ本文はテキスト有効時のみ運用者に返し、AI principal には返さない。
- 書き込み `kivra_plan_memory_add` (`kivra.plan.write` / `ORDER_MANAGE`、書き込みスイッチが必要): `plan_id` / `planner_id` / `content` (1〜2000 文字)。
  通常モードでは操作主体がその Planner の Activity と一致すること (`actingAllows`)。

### 3.5 UI

- Planners タブに「作業メモとコンテキスト」欄: Planner を選ぶ (OptionPicker) と `GET .../context` を読み、
  Active Revision・議論件数・メモ件数・対象 Project の状態と、その Planner の作業メモ (新しい順) を表示する。
- 書き込みできるとき (`canDiscuss(plan.status)` かつ `canSpeakInDiscussion(planner.status)`、運用者) は
  作業メモの入力欄と「メモを追加」を出す。主体が一致しないときはヘッダの「操作:」への案内を出し、ボタンを無効にする。
- `ApiClient`: `getPlanPlannerContext` / `getPlanMemory` / `addPlanMemory`。モデルは commonMain の `ApiPlanPlannerContext` / `ApiPlanMemory`。

## 4. テスト

- core `PlanMemoryTest`: コンテキストの合成 (Plan・参加者・Active Revision・議論・自分のメモだけ)、REPLAN の対象 Project、
  メモの拒否 (空・長すぎる・別 Plan の Planner・不明な Plan・LEFT・確定後) と SUSPENDED の書き込み可。
- `PlanDbTest.planner memories round trip through V90`。
- `PlanRoutesTest.planner memory and context are served and memory needs the acting activity`: ヘッダなし 400・不一致 403・一致 201、
  `GET .../memory`・`GET .../context`、不明な Planner の 404。
- `McpPlanToolsTest`: `kivra_plan_memory_add`・`kivra_plan_context`、テキストの出し分け (運用者 / AI)。
- `MigrationChainTest` に V90、`RolesCoverageArchitectureTest` に新ルート・ツールを追加。

## 5. 未確定のまま残すこと

- Memory を他の Planner の Context に含めるか (現在は自分の分だけ。`messages` は共有)。
- Memory の検索・要約 (Plan ごとの件数は増えうる。全文検索は未実装)。
- 長期記憶 (recl) との連携 (Planner の Memory を recl の Context として保存するか)。
- メモの編集・削除 (現在は追記専用。訂正は新しいメモとして残す)。
