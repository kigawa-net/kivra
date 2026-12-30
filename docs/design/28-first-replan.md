# 28. Revision を持たない既存 Project の初回 Replan

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §10 (既存 Project への Replan と Revision の追加)・§10.3 (Project の ID を維持して Revision を追加)・§19 (Revision の競合)
- 前提: `docs/design/20-plan-project.md` §2 (既存 `projects` を Project の正本にする)・§4.2 (REPLAN)
- 状態: 実装済み (core / REST / MCP / UI)。**DB の変更は無い** (V84 の `plans.base_project_revision_id` は最初から nullable)
- 日付: 2026-12-31

## 1. 背景と位置づけ

Plan を経ずに作られた既存の `projects` 行 (V38) は `current_revision_id = NULL` である。REPLAN は作成時に基準 Revision
(`baseProjectRevisionId`) を必須にしていたため、Revision を持たない Project は再計画を開始できなかった。

```
既存 Project ──(REPLAN には基準 Revision が必要)──✗   基準 Revision は Project の Replan でしか増えない
```

つまり「既存 Project への Replan」(仕様 §10) が Plan で作った Project にしか適用できず、Plan 以前からある Project は
すべて再計画の対象外だった。作成画面 (`#/plans/replan/<projectId>`) は「基準 Revision がありません」と出して止まっていた。

本書は Revision を持たない Project を **基準なしで REPLAN できる**ようにし、適用で Revision 1 を作る。Project の ID・状態・
作成時刻は変えない (§10.3)。競合の検知 (§19) は従来どおりで、基準が「無い」ことも基準の 1 つとして扱う。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| 作成 | REPLAN の `baseProjectRevisionId` は省略可。省略した場合は対象 Project の現在 Revision が無いこと (両方 null) |
| 基準の一致 | 基準 (省略時は null) と対象 Project の現在 Revision が一致することを、作成時・確定時・適用時のすべてで検査 (`checkReplanBase`)。不一致は `REVISION_MISMATCH` |
| 存在しない基準 | 基準に存在しない Revision や別 Project の Revision を指定した場合は従来どおり `INVALID_TARGET` |
| 適用 | Revision 1 (`previousRevisionId = null`) を対象 Project に追加。ID・`status`・`createdAt` はそのまま。`parentId` / `parentActivityId` / `name` / `description` は Definition から写す (通常の REPLAN と同じ) |
| 応答 | `created = false`。REST は 200 (新規作成の 201 ではない)。再適用は冪等 (同じ Revision を返す) |
| 2 回目以降 | 適用が済んで現在 Revision ができたら、基準を省いた REPLAN は `REVISION_MISMATCH`。現在 Revision を基準に指定する |
| 競合 | 基準なしの REPLAN が 2 つ作られても、先に適用した方だけが通る。遅れた方は確定の段階 (`finalize`) で `REVISION_MISMATCH` になり `REVIEWING` に残る (docs/design/20 §10「複数 Replan の競合」と同じ) |
| 画面 | 作成画面は Revision の無い Project をエラーにせず「適用で Revision 1 が作られます」と説明して作成できる。Plan の概要と Apply タブも同じ説明を出す |

## 3. 実装

### 3.1 core

- `PlanRules.checkReplanBase(type, base, current)`: `base == current` なら許可 (両方 null を含む)。`Plan` を受けるオーバーロードは
  確定 (`finalize`) と適用 (`prepareProject`) がそのまま使う。
- `Plan` (REPLAN): `baseProjectRevisionId != null` の init 条件を外す。一致は `PlanManager` が検査する。
- `PlanManager.createPlan` (REPLAN): 基準が指定されていれば存在と所属を検査し、そのあと `checkReplanBase` で現在 Revision と突き合わせる。
- `PlanManager.prepareProject` (REPLAN): `previousRevisionId = current.currentRevisionId` (null なら Revision 1)。`NO_BASE_REVISION` は
  Plan の適用からは返らなくなった (定義は hierarchy の `Refusal` に残す)。

### 3.2 REST / MCP

- `POST /api/plans`: `baseProjectRevisionId` は省略可。基準の不一致は 409 `REVISION_MISMATCH`、存在しない基準は 409 `INVALID_TARGET`。
- `POST /api/plans/{id}/apply`: 200 で `PlanApplyResponse` (`created = false`、`revision = 1`)。
- MCP `kivra_plan_create`: `base_project_revision_id` は任意。説明文に初回 Replan を明記。

### 3.3 UI

- `PlanNewScreen`: 対象 Project の `currentRevisionId` が null でも作成できる。`replanBaseNote` の説明 (Revision 1 が作られる、
  ID は変わらない、名前と説明は Revision の定義で置き換わる) を出す。読み込み中・失敗はボタンを無効にしたまま。
- `PlanDetailScreen`: 概要の「基準 Revision」に「なし (適用で Revision 1 を作る)」、Apply タブに `replanTargetNote` の説明。
- `PlanRules` (commonMain): `replanBaseNote(currentRevisionId)` / `replanTargetNote(targetProjectId, baseProjectRevisionId)`。

## 4. テスト

- core `PlanFirstReplanTest`: 基準なしで作成 → 確定 → 適用で Revision 1 (ID・状態・作成時刻は不変、`previousRevisionId` は null)、
  再適用の冪等、適用後は基準なしの REPLAN が `REVISION_MISMATCH`、基準なしの REPLAN が 2 つあるとき先に適用した方だけが通る、
  確定後に Project が Revision を持った場合の適用拒否 (`APPLY_FAILED`)。
- `PlanDbTest.a project row without a revision gets revision 1 from a replan without a base`: `ProjectRepository.create` の既存行が
  `putWithRevision` の UPDATE で更新され、`name` が Definition に置き換わること。
- `PlanRoutesTest.a project without a revision is replanned over REST and gets revision 1`: 201 / 409 `INVALID_TARGET` / 200 / 409 `REVISION_MISMATCH`。
- `McpPlanToolsTest.a project without a revision is replanned over MCP and gets revision 1`。
- `PlanRulesTest.replanNotesExplainAProjectWithoutARevision`。

## 5. 未確定のまま残すこと

- **適用前の Project の姿**: 初回 Replan では Revision 0 (既存の状態) を記録しない。履歴は Revision 1 から始まり、遡って
  「再計画前の定義」は見られない。既存行から定義を逆生成するかは未確定。
- **名前・説明の置き換え**: 既存 Project の `name` / `description` は適用で Definition のものに置き換わる (通常の REPLAN と同じ)。
  初回だけ元の名前を残すかは未確定。作成画面に置き換わる旨を出している。
- **Project の月次予算** (`/api/projects/{id}/budget`) と Definition の `budget` の関係は変えない (docs/design/20 §10「Budget」の未確定事項)。
