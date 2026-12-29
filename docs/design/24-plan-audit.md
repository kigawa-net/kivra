# 24. Plan / Project 監査ログ (生成・改変理由)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §19 Audit
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Project)、`docs/design/23-acting-activity.md` (操作主体と監査)
- 状態: 実装済み (core / V88 / REST / MCP / UI)
- 日付: 2026-12-30

## 1. 背景と位置づけ

Plan / Project の操作は、HTTP の操作監査 (`operation_audit_events`、V87) に「誰がいつどのエンドポイントを呼んだか」が
残る。しかし **Project の生成・改変の理由** (Plan Revision の `rationale`、状態変更の理由) は
リクエストの本文にあり、監査の一覧からは追えない。仕様 §19 の Audit はこの理由の記録を求める。

本書は、Plan / Project に専用の追記専用監査ログ `plan_audit_events` を追加する。
`operation_audit_events` はそのまま残し、両者は独立して読める (前者が「操作」、後者が「計画・Project の理由」)。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| 保存先 | `plan_audit_events` (V88)。追記のみで、書き換え・削除の API は作らない |
| 記録する出来事 | `PLAN_CREATED` / `REVISION_PROPOSED` / `REVIEW_OPENED` / `PLAN_FINALIZED` / `PROJECT_CREATED` / `PROJECT_REVISED` / `APPLY_FAILED` / `PLAN_STATUS_CHANGED` / `PROJECT_STATUS_CHANGED` |
| 理由 (`reason`) | 作成は説明、提案・評価・確定・適用・適用失敗はその Revision の `rationale`、状態変更は入力の `reason` (任意、空可) |
| 補足 (`detail`) | Revision 番号・Project Revision 番号・状態遷移 (`CREATED→ACTIVE`)・拒否コード (`REVISION_MISMATCH`) |
| 操作主体 (`actorActivityId`) | 通常モードは選択中の User Activity。特権モード・LEGACY・未指定は null (User Activity を偽装しない、docs/design/23) |
| `planId` / `projectId` | Plan に紐づく操作は `planId`、Project に紐づく操作は `projectId`。Project の状態変更は Plan を持たないので `planId` は null |
| 冪等な再適用 | 同じ確定 Revision の再適用は Project を作り直さないので、監査イベントも増やさない |
| 上限 | `reason` は 4000 文字 (rationale と同じ)、`detail` は 500 文字。超えた分は **丸めて記録する** (監査を落とすより残すことを優先) |
| 読み取り | Plan の監査は Plan の可視範囲 (`planScopeAllows`) に従う。Project の監査は Project の可視範囲 (`requireProjectScope`) に従う。権限は `READ` |

## 3. 実装

### 3.1 core

- `kivra-core/.../core/plan/PlanAudit.kt`: `PlanAuditAction` / `PlanAuditEvent` / 上限定数。
- `PlanIds.kt`: `PlanAuditEventId`。
- `PlanStores.kt`: `PlanAuditStore` (`ofPlan` / `ofProject` / `put`) と `InMemoryPlanAuditStore`。順序は `(occurredAt, id)` 昇順。
- `PlanManagers.kt`: `PlanManager` に `audit: PlanAuditStore` と `newAuditId` を追加 (既定はインメモリ)。
  `auditEventsOf(planId)` / `projectAuditEvents(projectId)`、操作ごとの記録。
  `openReview` / `finalize` / `apply` / `changeStatus` は `actorActivityId` を任意で受け取り、
  `changeStatus` は `reason` も受け取る。Project の状態変更は `changeProjectStatus(projectId, to, reason, actorActivityId)`。

### 3.2 DB (V88)

```sql
CREATE TABLE plan_audit_events (
    id                 VARCHAR(64)  NOT NULL,
    plan_id            VARCHAR(64)  NULL,   -- plans(id) ON DELETE CASCADE
    project_id         CHAR(26)     NULL,   -- projects(project_id)
    action             VARCHAR(32)  NOT NULL,
    reason             TEXT         NOT NULL,
    detail             VARCHAR(500) NULL,
    actor_activity_id  VARCHAR(64)  NULL,
    occurred_at        DATETIME(6)  NOT NULL,
    PRIMARY KEY (id)
);
-- ix_plan_audit_plan (plan_id, occurred_at) / ix_plan_audit_project (project_id, occurred_at)
```

- `db/PlanTables.kt`: `PlanAuditEventsTable`。`db/PlanStores.kt`: `DbPlanAuditStore`。
- `Application.kt`: `PlanManager(audit = DbPlanAuditStore(database))`。

### 3.3 REST

| メソッド / パス | 権限 | 内容 |
|---|---|---|
| `GET /api/plans/{id}/audit` | `READ` | Plan の監査イベント (`(occurredAt, id)` 昇順)。Plan が無ければ 404、範囲外は 403 |
| `GET /api/plan-projects/{id}/audit` | `READ` | Project の監査イベント (生成・改変・状態変更)。無ければ 404、範囲外は 403 |
| `POST /api/plans/{id}/status` | `ORDER_MANAGE` | 本文に任意の `reason` を追加 (`{"status":"...","reason":"..."}`) |
| `POST /api/plan-projects/{id}/status` | `ORDER_MANAGE` | 同上 |

`PlanStatusRequest` に `reason: String = ""` を追加 (既存の呼び出しは互換)。

### 3.4 MCP

- 読み取りツール `kivra_plan_audit` (`kivra.plan.read` / `READ`) を追加。`plan_id` を受け取り、
  `events` を返す。`reason` と `detail` は `KIVRA_MCP_PLAN_TEXT_ENABLED=true` の運用者にだけ返し、AI principal には返さない
  (他の Plan 読み取りと同じ。docs/design/20 §10)。

### 3.5 UI

- 監査イベントの表示名: `planAuditActionLabel` (`commonMain/PlanRules.kt`)。
- Plan ワークスペースの **History タブ**と **Project の履歴ページ (`#/projects/<id>/revisions`)** に
  「監査ログ」欄を追加 (新しい順、操作・補足・操作主体・理由)。`AuditEventRow` を両画面で共有する。
- `ApiClient`: `getPlanAudit` / `getPlanProjectAudit`、状態変更 API に任意の `reason`。

## 4. テスト

- core `PlanAuditTest`: ライフサイクル (作成 → 提案 → 評価 → 確定 → 適用) のイベントと理由・操作主体、
  冪等な再適用で増えないこと、REPLAN の `PROJECT_REVISED`、対象が古い適用の `APPLY_FAILED` (理由と拒否コード)、
  Plan / Project の状態変更の理由・遷移・操作主体 (null を偽装しない)、遷移表に無い変更で増えないこと、理由の丸め。
- `PlanDbTest.audit events round trip through V88`: V88 への保存と `ofPlan` / `ofProject` の読み出し。
- `PlanRoutesTest.plan and project audit logs are served with reasons`: 監査エンドポイント、状態変更の理由、
  404、Project 監査の `planId` が null になること。
- `McpPlanToolsTest`: `kivra_plan_audit` の読み取り、テキストの出し分け (運用者 / AI)。
- `PlanRulesTest.planAuditActionLabelCoversEveryAction`。`RolesCoverageArchitectureTest` に新ルート・ツールを追加。

## 5. 未確定のまま残すこと

- 監査ログの保持期間・アーカイブ (現在は無期限。削除 API は作らない)。
- `operation_audit_events` (V87) との統合ビュー (現在は別テーブルで、API も別)。
- 監査ログの署名・ハッシュチェーン (Run の `audit_events` にある方式を Plan にも適用するかは未定)。
