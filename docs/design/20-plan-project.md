# 20. Plan / Planner / Project (計画と活動の分離)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §1〜§21
- 前提: `docs/design/18-activity-order-task-hierarchy.md` (Activity / Order / Task 階層) の実装
- 状態: 実装済み (core・V84〜V91・REST・MCP・UI・テスト)。残るのは §10 の未確定事項のみ (2026-12-31 時点)
- 日付: 2026-12-18 (仕様は 2026-12-15)

本書は、Plan を Activity / Project の階層から独立させ、確定した Plan だけが Project を
作成・改変する構造の実装記録である。仕様の「案」「未確定」は実装で選んだ値を明記し、
選ばなかった案は §11 に残す。

## 1. 決定事項 (実装で固定したもの)

| 項目 | 決定 | 根拠 |
|---|---|---|
| Plan の親 | 持たない。`plans` に parent 列は無い | 仕様 §5.1 (確定) |
| Plan の作成主体 | Activity (`created_by_activity_id`)。所有関係ではない | 仕様 §5.3 |
| Plan の可視範囲 | Plan 専用の API (`/api/plans`) のみ。Activity の子一覧や Project の子一覧には現れない | 独立した計画空間 |
| Planner の単位 | Plan ごとに独立。`UNIQUE (plan_id, activity_id)` で同一 Plan 内 1:1。既存の Task 分割 Planner (`selfdev/AutopilotPlanner`・`planner/PlannerPipeline`) とは別物で、共有しない (2026-12-23 確認) | 仕様 §6.1 (案) |
| Creator の自動参加 | しない。`createdBy` と Planner は独立 | 仕様 §5.3 |
| 合意形成 | Plan ごとに選ぶ: `RECORD_ONLY` (既定、確定は「Review 済みの Active Revision + 1 人以上の ACTIVE Planner」) / `UNANIMOUS` (全会一致) / `MAJORITY` (賛同 > 反対)。未達は `AGREEMENT_NOT_MET` | 仕様 §20 未確定の暫定、`docs/design/29-agreement-rule.md` |
| Planner の権限 | Plan の Revision を提案できるのは ACTIVE / THINKING / WAITING の Planner だけ。LEFT / REMOVED は履歴のみ | 仕様 §7.2 |
| Permission の合成 | しない。Plan への参加は Activity の権限・通信境界を変えない | 仕様 §12 |
| 確定と適用 | 別操作。確定 (`finalize`) の後に適用 (`apply`) が必要 | 仕様 §12, §19 |
| Project の同一性 | 既存 `projects` 表の行をそのまま Project とする (ID 空間を共有) | §2 |
| Project の親 | `projects.parent_id`。Plan 自体は親にならない | 仕様 §9.1 |
| Project の親 Activity (確定 UI 仕様 2026-12-25) | `ProjectDefinition.parentActivityId` → 適用時に `projects.parent_activity_id` (V86) へ写す。存在しない Activity は `NOT_FOUND` で拒否。未指定は null | docs/design/19 §3.0 |
| Project からの再計画 (確定 UI 仕様 2026-12-25) | UI は `#/plans/replan/<projectId>` (`Route.PlanReplan`) で Plan 作成フォームを REPLAN・対象 Project 指定済みで開く。ドメイン/API は既存の REPLAN (`targetProjectId` + `baseProjectRevisionId`) のまま | docs/design/19 §3.0 |
| Revision | Plan Revision と Project Revision を 1:1 で対応。同じ Plan Revision から Project Revision を二度作らない | 仕様 §10.3, §19 Idempotency |
| 既存 Project の初回 Replan | Revision を持たない Project は基準なしで REPLAN を作り、適用で Revision 1 を作る (ID・状態・作成時刻は不変) | 仕様 §10, §10.3、`docs/design/28-first-replan.md` |
| 既存 Project API との統合 | `/api/projects` の応答に `status` / `parentId` / `parentActivityId` / `currentRevisionId` を読み取り専用で追加。正本は共通の `projects` 表 | 仕様 §20 未確定の暫定、`docs/design/30-existing-project-api.md` |

## 2. Project の同一性 (既存 `projects` との統合)

Kivra には既に V38 の `projects` 表があり、Run・Task・Memory・Chat・Budget が
`project_id` でぶら下がっている。Plan が作る Project を別表にすると Project の木が
二つになり、Activity の `projectId` (V78) とも食い違う。そこで **既存 `projects` を
Project の正本とし、V84 で列を追加する**。

- 追加列: `parent_id` (自己参照 FK)、`current_revision_id` (Project Revision への参照)、`status`。
  V86 で `parent_activity_id` (nullable、`hierarchy_activities.id` への参照値。FK は張らない) を追加。
  計画案の Project Definition で指定した親 Activity を適用時に写し、Activity コンテキストから作成先 Project へ辿れるようにする。
- Plan を経ずに作られた既存行: `parent_id = NULL`、`current_revision_id = NULL`、`status = 'ACTIVE'`。
- Plan が作った行: `status = 'CREATED'`、Revision 1 から始まる。
- `name` / `description` は従来画面との互換のため、適用時に確定 Definition から写す。

`current_revision_id` には FK を張らない。`projects.current_revision_id → project_revisions.id` と
`project_revisions.project_id → projects.project_id` は循環し、MariaDB の非遅延 FK では
どちらの順でも挿入できないためである。Project と Revision は同じトランザクションで書き
(`DbProjectStore.putWithRevision`)、Revision 側の FK が実在を保証する。

既存 Project は Revision を持たない。2026-12-31 からは基準 Revision を省いた REPLAN で再計画でき、適用で Revision 1
(`previous_revision_id = NULL`) が作られる (`docs/design/28-first-replan.md`)。それ以前は REPLAN の対象に選べなかった。

## 3. ドメインモデル

`kivra-core/src/main/kotlin/net/kigawa/kivra/core/plan/`

| 型 | 内容 |
|---|---|
| `PlanId` / `PlannerId` / `PlanInvitationId` / `PlanRevisionId` / `ProjectId` / `ProjectRevisionId` | ID。`ProjectId` は `projects.project_id` と同じ 26 桁 ULID |
| `PlanType` | `CREATE` / `REPLAN` |
| `PlanStatus` | CREATED / INVITING / PLANNING / REVIEWING / FINALIZED / APPLYING / APPLIED / APPLY_FAILED / SUSPENDED / CANCELLED / ARCHIVED |
| `Plan` | 仕様 §15 のとおり。`createdBy` と `targetProjectId` は参照のみ。CREATE は target を持たず、REPLAN は target と base revision を必須にする |
| `Planner` | Plan 固有の意思決定インスタンス。`leftAt` は LEFT / REMOVED のときだけ非 null (init で検査) |
| `PlanInvitation` | PENDING → ACCEPTED / DECLINED / REVOKED |
| `PlanRevision` | revision は 1 以上。`definition` と `rationale` を持つ |
| `ProjectStatus` | CREATED / ACTIVE / SUSPENDED / COMPLETED / CANCELLED / ARCHIVED |
| `Project` | `parentId`、`parentActivityId`、`currentRevisionId`、`status`。`currentRevisionId = null` は Plan を経ない既存行 |
| `ProjectRevision` | `sourcePlanId` + `sourcePlanRevisionId`、`previousRevisionId`、revision、definition。revision 1 と previous の有無を init で対応付ける |
| `ProjectDefinition` | name / description / parentProjectId / parentActivityId / requirements / architecture / scope / strategy / participants / budget / milestones / completionCriteria / risks |

状態遷移は `PlanRules.kt` の純粋関数 (`checkPlanStatusTransition` など) で固定する。
遷移表にない変更は `WRONG_STATUS` で拒否する。仕様 §14 の状態はすべて定義した。

- Plan: 確定 (`REVIEWING → FINALIZED`) の後は内容を変えられない。`FINALIZED → APPLYING → APPLIED / APPLY_FAILED`。
  APPLY_FAILED から再適用できる。ARCHIVED は終端。
- Planner: ACTIVE / THINKING / WAITING / SUSPENDED の間で遷移し、LEFT / REMOVED は終端。
- Project: CREATED → ACTIVE → COMPLETED、SUSPENDED を挟める。COMPLETED / CANCELLED → ARCHIVED。

## 4. ライフサイクルとフロー

### 4.1 CREATE

```text
POST /api/plans {type: CREATE, createdBy}
  → Plan(CREATED)
invite (activityId)             → Plan(INVITING) + Invitation(PENDING)
accept                          → Planner(ACTIVE) + Plan(PLANNING)
addRevision (plannerId, definition, rationale) → PlanRevision + activeRevisionId
review                          → Plan(REVIEWING)
finalize (revisionId = active)  → Plan(FINALIZED)
apply                           → Plan(APPLYING → APPLIED), Project(CREATED) + ProjectRevision(1)
```

`finalize` は「対象 Revision が現在の Active Revision と一致」「ACTIVE な Planner が 1 人以上」を
要求する。確定後に Revision を追加することはできない (Plan の遷移表)。

### 4.2 REPLAN

`POST /api/plans {type: REPLAN, targetProjectId, baseProjectRevisionId}` で開始する。
`baseProjectRevisionId` は対象 Project の `currentRevisionId` と一致しなければならず、
一致しなければ `REVISION_MISMATCH` で作成を拒否する (競合検知)。

対象 Project が Revision を持たない (Plan を経ずに作られた既存行) ときは `baseProjectRevisionId` を省略して作る
(2026-12-31、`docs/design/28-first-replan.md`)。基準「なし」が現在 Revision (なし) と一致することを、作成時・確定時・適用時の
すべてで検査する。適用では Revision 1 を作り、Project の ID・状態・作成時刻は変えない。

確定時 (`finalize`) にも基準 Revision を検査し、競合は評価の段階で知らせる (2026-12-19)。適用時にもう一度検査する。適用できた場合、Project の ID を維持したまま
Revision を 1 つ追加し、`parentId`・`status`・Definition を更新する。以前の Revision は残す。

### 4.3 参加と離脱

- 招待は CREATED / INVITING / PLANNING / REVIEWING で可能。SUSPENDED 中は不可。
- 承諾で Planner を作る。最初の承諾で Plan は PLANNING になる。
- 離脱 (`leave`) と解除 (`remove`) は行を消さず `status` と `leftAt` を残す。発言・提案・判断の
  履歴保持 (仕様 §7.2) の前提である。
- 同じ Activity の二重招待・二重参加は `ALREADY_EXISTS`。

### 4.4 承認と適用の分離

REST では、すべての書き込みが `ORDER_MANAGE`、読み取りが `READ` である (既存の Control Plane と
同じ運用。Planner ごとの操作権限は未確定のため、API 層では Plan の Planner 判定を
Revision の提案にだけ適用している)。確定と適用は別エンドポイントで、Plan の Planner であることは
確定の必須条件ではない。仕様 §12 の「計画によって既存の認可ルールを回避できない」は、
適用が `ORDER_MANAGE` を要求することで満たす。

## 5. 適用時の検証 (§19)

| 検証 | 実装 |
|---|---|
| Finalization | `finalize` で Active Revision との一致を検査。`apply` は確定済み (FINALIZED / APPLY_FAILED) の Plan だけを受け付ける |
| Revision | REPLAN の base (省略時は null) と現在 Revision の一致を、作成時・確定時・適用時で検査 (docs/design/28) |
| Hierarchy | 親の存在を検査。自己・子孫を親にする変更は `checkProjectParent` が `CYCLIC_DEPENDENCY` で拒否 (提案時と適用時の両方) |
| Idempotency | `project_revisions.source_plan_revision_id` の UNIQUE と `putWithRevision` の false で、同じ確定 Plan から Project を二重に作らない。再適用は既存を返す |
| 失敗時 | 適用は Project と Revision を同一トランザクションで書く。失敗すると Plan は APPLY_FAILED、Project の Revision は変わらない |
| Definition | 空の名前・長すぎる名前 (128) / 説明 (512)・空の requirement などを `validateProjectDefinition` で拒否 |
| Permission / Budget | Permission は未実装、Project の独立予算・適用時の予算確保は未確定 (§10)。Planner の計画策定費用の Activity 予算からの消費は実装済み (docs/design/25-plan-cost.md) |
| Audit | Plan / Project の監査ログ (V88、`docs/design/24-plan-audit.md`) を実装済み (2026-12-30)。生成・改変の理由・状態変更の理由・操作主体を `plan_audit_events` に追記専用で残す |

## 6. 永続化 (V84)

`kivra-app/src/main/resources/db/migration/V84__plan_project.sql` (expand-only)。

| テーブル / 列 | 内容 |
|---|---|
| `plans` | Plan。`created_by_activity_id` → `hierarchy_activities`、`target_project_id` → `projects`。`base_project_revision_id` → `project_revisions`、`active_revision_id` → `plan_revisions` |
| `planners` | Plan ごとの Planner。`UNIQUE (plan_id, activity_id)` |
| `plan_invitations` | 招待。`invited_by_kind` / `invited_by_id` は `EntityRef` |
| `plan_revisions` | Plan の Revision。`UNIQUE (plan_id, revision)`、`definition` は JSON |
| `project_revisions` | Project の Revision。`UNIQUE (source_plan_revision_id)` と `UNIQUE (project_id, revision)` |
| `projects.parent_id` / `current_revision_id` / `status` | §2 のとおり |

Definition の JSON は app 側の DTO (`DefinitionJson`) で書き、core のモデルは
シリアライズに依存させない。Exposed の定義は `db/PlanTables.kt`、Store は `db/PlanStores.kt`。

## 7. API

認証は Task API と同じ (`KIVRA_AUTH_MODE` 設定時のみ登録)。読み取り `READ`、書き込み `ORDER_MANAGE`。

| メソッド / パス | 内容 |
|---|---|
| `POST /api/plans` | Plan 作成 (`type`, `createdBy`, `name`, `description`, `targetProjectId`, `baseProjectRevisionId`, 任意の `agreementRule`)。REPLAN の `baseProjectRevisionId` は Revision を持たない Project では省略可 (docs/design/28)。`agreementRule` は省略時 `RECORD_ONLY` (docs/design/29) |
| `GET /api/plans?createdBy=` | Plan 一覧 |
| `GET /api/plans/{id}` | Plan |
| `POST /api/plans/{id}/invitations` | 招待 (`activityId`, 任意の `invitedByActivityId`。省略時は作成者) |
| `GET /api/plans/{id}/invitations` | 招待一覧 |
| `POST /api/plans/{id}/invitations/{invitationId}/accept` / `decline` | 応答。承諾は Planner 生成 |
| `GET /api/plans/{id}/planners` | Planner 一覧 |
| `POST /api/plans/{id}/planners/{plannerId}/leave` / `remove` | 離脱・解除 |
| `POST /api/plans/{id}/revisions` | Revision 追加 (`plannerId`, `definition`, `rationale`) |
| `GET /api/plans/{id}/revisions` | Revision 一覧 |
| `POST /api/plans/{id}/review` | 評価へ |
| `POST /api/plans/{id}/finalize` | 確定 (`revisionId`)。Plan の `agreementRule` ごとに判断の集計を検査 (未達は 409 `AGREEMENT_NOT_MET`、docs/design/29) |
| `POST /api/plans/{id}/apply` | 適用。作成は 201、再適用は 200 |
| `POST /api/plans/{id}/status` | 一時停止・取り消し・アーカイブ (本文に任意の `reason`、監査ログに残る) |
| `GET /api/plans/{id}/audit` | Plan の監査ログ (docs/design/24) |
| `GET /api/plans/{id}/planners/{plannerId}/context` | Planner のコンテキスト (Plan の状態・Definition・議論・メモ、docs/design/26) |
| `GET /api/plans/{id}/planners/{plannerId}/memory` | Planner の作業メモ (docs/design/26) |
| `POST /api/plans/{id}/planners/{plannerId}/memory` | 作業メモの追加 (本人操作、確定後は不可) |
| `GET /api/plans/{id}/revisions/{revisionId}/judgements` | Revision への Planner の判断 (賛同・反対の集計と履歴、docs/design/27) |
| `POST /api/plans/{id}/revisions/{revisionId}/judgements` | 判断の記録 (`plannerId`, `verdict` = APPROVE / REJECT、任意の `comment`。本人操作、一時停止中・確定後は不可) |
| `GET /api/plans/{id}/costs` | Planner ごとの計画策定費用と合計 (docs/design/25) |
| `POST /api/plans/{id}/planners/{plannerId}/costs` | 計画策定費用の記録 (Planner の Activity の予算から消費) |
| `GET /api/plan-projects/{id}` / `children` / `revisions` / `audit` | Project と履歴、監査ログ |
| `POST /api/plan-projects/{id}/status` | Project の状態変更 (本文に任意の `reason`) |

Project の参照は既存 `/api/projects/{id}` と名前が衝突しないよう `/api/plan-projects` に置く。
既存 `/api/projects` の応答にも Plan / Project の列を読み取り専用で載せる (`docs/design/30-existing-project-api.md`)。
ルートの一本化は後続 (§10)。

## 8. 実装場所とテスト

| 場所 | 内容 |
|---|---|
| `kivra-core/.../core/plan/PlanIds.kt` | ID |
| `.../plan/Plan.kt` | Plan / Planner / Invitation と状態 |
| `.../plan/Project.kt` | PlanRevision / Project / ProjectRevision |
| `.../plan/ProjectDefinition.kt` | Definition と検証 |
| `.../plan/PlanRules.kt` | 遷移表・循環・基準 Revision の判定 |
| `.../plan/PlanStores.kt` | Store 契約とインメモリ実装 |
| `.../plan/PlanManagers.kt` | `PlanManager` (作成〜適用) |
| `kivra-app/.../db/PlanTables.kt` / `PlanStores.kt` | V84 の Exposed 定義と DB Store |
| `kivra-app/.../routes/PlanRoutes.kt` | REST |
| `kivra-app/.../Application.kt` | 配線 (V84 の Store と `PlanManager`) |

テスト:

- `kivra-core/.../core/plan/PlanManagerTest.kt`: CREATE の一連、再適用の冪等性、Review 必須、
  ACTIVE Planner 必須、古い Revision の確定拒否、REPLAN の Revision 追加と ID 維持、
  基準 Revision の競合、循環拒否、離脱・解除後の提案拒否、停止・取消の遷移。
- `kivra-app/.../db/PlanDbTest.kt`: V84 の round trip (Definition の全項目)、適用による
  `projects` 行の生成、REPLAN の Revision 2、`putWithRevision` の二重書き拒否。
- `kivra-app/.../routes/PlanRoutesTest.kt`: REST で作成 → 招待 → 承諾 → Revision → Review →
  確定 → 適用 → 再適用 (200)、未認証 401、不明 Plan 404。
- `MigrationChainTest` / `MigrationExpandOnlyTest`: V84 を追加。

## 9. 仕様との照合

### 一致 (確定仕様どおり)

- Plan の作成主体は Activity、Plan に親は無い (§5.1, §5.3)。
- Planner を招待して開始し、開始後も追加・離脱できる (§7)。
- Planner は Plan ごとに独立し、対応する Activity を持つ (§6)。
- 計画段階では Project / Order / Task を作らない (§8)。Project の生成は `apply` だけ。
- Project の親は Plan 内の Definition で決め、Plan 自身は親にならない (§9.1)。
- 既存 Project への Replan と Revision の追加 (§10)。Revision を持たない既存 Project も、基準なしの REPLAN で
  再計画できる (2026-12-31、`docs/design/28-first-replan.md`)。
- Project の ID を維持し、Revision を追加する (§10.3)。
- Plan への参加で Activity の権限・通信境界は変わらない (§12)。
- Activity の Budget は Plan 間で複製しない (§13)。Planner の費用計上は Activity 予算からの消費として実装済み (docs/design/25)。

### 設計案として実装したもの

- Plan / Planner / Project の状態名と遷移表 (§14 の案)。
- 招待 → 承諾 → Planner 生成のフロー (§7.1)。
- `UNIQUE (plan_id, activity_id)` による同一 Plan 内 1:1 (§6.1 の案)。
- 確定に Review を必須とする運用 (§8 の Review)。
- Project の状態 `CREATED` で作り、`ACTIVE` への遷移を別操作にする (§14 の案)。
- Definition の全項目 (§8 の表) を JSON で保持する。

## 10. 未実装・後続

- **UI**: 一覧 (`#/plans`)・作成 (`#/plans/new`)・Plan ワークスペース (`#/plans/<planId>`、含む Discussion タブ)・
  Revision 詳細・招待の応答・Project の Revision 履歴 (`#/projects/<id>/revisions` と詳細 URL)・
  Identity Selector (ヘッダの「操作:」)・Project 状態変更の導線 (履歴ページの「状態」) は実装済み (2026-12-19)。
  招待の取消 API (`POST .../invitations/{invitationId}/revoke`、`GET /api/invitations/{invitationId}`) も実装済み。
  画面遷移は `docs/design/21-screen-transitions.md`。
- **MCP**: Plan 操作用の `kivra_plan_*` ツールを提供 (`KIVRA_MCP_PLAN_ENABLED=true`、読みは `kivra.plan.read`、書きは
  `KIVRA_MCP_WRITE_ENABLED=true` と `kivra.plan.write`）。読み: `kivra_plan_list` / `get` / `planners` / `invitations` / `revisions` / `audit` / `costs` / `context` / `judgements`。
  書き: `kivra_plan_create` / `invite` / `invitation_accept` / `invitation_decline` / `invitation_revoke` / `planner_leave` /
  `planner_remove` / `revision_add` / `review` / `finalize` / `apply` / `status` / `cost_add` / `memory_add` / `judge`。名前・説明・理由・Definition は
  `KIVRA_MCP_PLAN_TEXT_ENABLED=true` のとき運用者にだけ返し、AI principal には返さない。書きの権限は REST と同じ `ORDER_MANAGE`
  (専用認可は未確定のまま)。REST の本人操作 (`X-Acting-Activity`) は MCP 入口にヘッダが無いため適用しない。
- **Discussion の実装**: 議論は `plan_messages` に Planner 間で保存する (`docs/design/22-plan-discussion.md`)。
  Proposal / Review の独立した永続化はなく、確定は Plan Revision で表す (仕様 §8 の Review も
  確定の工程として実装)。
- **合意形成方式**: 全会一致・多数決・決定者方式のどれを標準にするかは未確定。Plan ごとのルール
  (`RECORD_ONLY` / `UNANIMOUS` / `MAJORITY`) を選べるようにし (2027-01-02、`docs/design/29-agreement-rule.md`、
  `plans.agreement_rule` V93)、既定は `RECORD_ONLY` (「Review 済み + ACTIVE Planner 1 人以上」のまま)。
  決定者方式は未設計。Planner ごとの招待・確定の権限も API 層では未分化 (`ORDER_MANAGE`)。
  Planner の Revision への判断 (賛同・反対) は履歴として記録できる (2026-12-31、`docs/design/27-plan-judgement.md`、
  `plan_judgements` V91)。
- **Planner の Context / Memory / Cost**: 仕様 §6.2 の項目はすべて実装済み (2026-12-30)。Role / Status / 参加時刻、
  Cost (`docs/design/25-plan-cost.md`: Plan ごとの費用を Activity 予算から消費)、Messages (Discussion、docs/design/22)、
  Proposals (Revision)、Context と Memory (`docs/design/26-plan-context-memory.md`: 合成ビューと作業メモ V90)。
- **Budget**: Planner の計画策定費用の Activity 予算からの消費は実装済み (2026-12-30、`docs/design/25-plan-cost.md`、
  `planner_costs` V89 と hierarchy の `CostEntry`)。Project の独立予算と適用時の予算確保 (§19) は未確定のまま。
- **Permission**: Project 生成・改変の専用認可、Plan 確定の認可、Creator の特別権限 (§20) は未確定。
  現状は REST の `ORDER_MANAGE` のみ。本人操作の主体確認 (`X-Acting-Activity`) は
  `docs/design/23-acting-activity.md` で追加済み (権限は変えず、対象との一致検査のみ)。
- **Audit**: 生成・改変理由の監査ログ (§19) は実装済み (2026-12-30、`docs/design/24-plan-audit.md`)。
  `plan_audit_events` (V88) に Plan / Project の操作と理由・操作主体を追記専用で残し、
  `GET /api/plans/{id}/audit` / `GET /api/plan-projects/{id}/audit`・MCP `kivra_plan_audit`・UI (History / Project 履歴) で読める。
- **Order / Task との関連付け**: Project と Order の関係 (§20) は未定義のまま。既存の Project スコープ
  (`selfdev_*`) は `projects.project_id` を共有するため、Plan が作った Project でもそのまま使える。
- **複数 Replan の競合**: base revision の一致で 1 つだけ勝つ。敗者の Plan を自動で止める処理は無いが、
  **確定時 (`finalize`) に基準の一致を検査する**ので (2026-12-19)、古い基準のまま確定できず `REVIEWING` に残る
  (§4.2)。適用時の `REVISION_MISMATCH` → `APPLY_FAILED` の検査も維持。Revision を持たない Project への基準なしの
  REPLAN が 2 つある場合も同じ (先に適用した方だけが通る、docs/design/28)。
- **全 Planner 離脱**: 離脱自体は許す。確定は `NO_ACTIVE_PLANNERS` で失敗する。再招待・取消の自動化は無い。
- **既存 Project API との統合**: `/api/projects` の応答に `status` / `parentId` / `parentActivityId` / `currentRevisionId` を
  読み取り専用で追加した (2027-01-02、`docs/design/30-existing-project-api.md`。マイグレーションなし、V84/V86 の列を読む)。
  UI のプロジェクト一覧とダッシュボードにも状態を表示する。`/api/plan-projects` とのルート一本化、既存 API からの状態・親の変更、
  Project の木の編集は未確定のまま。

## V87 追補 (2026-12-27): 操作主体と Plan

- 認証ユーザーと操作主体 (User Activity) を分離する。通常モードは `GET /api/operation-context/user-activities` が返す
  ACTIVE な `USER` Activity だけを候補とし、`X-Kivra-Operation-Mode: normal` + `X-Acting-Activity` で選択を送る。
- Plan API は通常モードで、作成 (`createdBy`)・招待 (`invitedBy`)・招待応答/離脱/Revision/議論送信の対象 Activity が
  選択中 User Activity と一致することを要求する (不一致は 403 `ACTING_MISMATCH`)。一覧・詳細・招待・議論・Revision の
  読み取りは、その Activity が作成者または Planner の Plan に限る (参加していない Plan の直接参照は 403 `forbidden_scope`)。
- 特権モード (`PRIVILEGED_MODE`、ENFORCE では ADMIN のみが短期トークンで開始) は全 Plan の閲覧・作成・管理を許し、
  承認・参加範囲を管理操作として上書きできる。既存の状態遷移・Revision・Planner 状態・Project 参照整合性は維持し、
  User Activity を偽装しない (監査の操作主体は null)。
- UI の Plans 一覧は通常モードで選択中 User Activity の「招待待ち / 参加中 / 作成した」を表示し、作成フォームの
  `createdBy` を選択中 User Activity に固定する。プラン参加・応答は `actingMatches` とサーバの主体一致で判定する。
- Plan は Activity の子ではなく独立した計画空間のままで、Activities / Plans の 2 トップレベル構成は変えない。
- (2026-12-28 追補) 通常モードの `POST /api/plans/{id}/invitations` は招待先 Activity も選択中 User Activity の配下に限る
  (範囲外は 403 `forbidden_scope`、特権モードは全 Activity を招待できる)。Plan 一覧はまだ参加していない PENDING 招待を
  `GET /api/invitations?activityId=` から補って表示し、Invitations タブの取消ボタンから `POST .../invitations/{id}/revoke` を呼べる。
- (2026-12-29 追補) 招待 JSON (`GET /api/invitations?activityId=`、`GET /api/invitations/{id}`、招待作成応答) に任意の
  `planName` を追加し、招待対象者 (通常モードは招待先本人または Plan 参加者のみが単体取得可) に Plan 名だけを最小メタデータとして
  返す。Plan 本体の説明・Definition は返さない。通常モードで招待対象者でも Plan 参加者でもない Activity の `GET /api/invitations/{id}` は
  403 `forbidden_scope`。`/api/plan-projects/{id}` 系も通常モードでは選択中 User Activity の Project 集合に従う (範囲外は 403)。
  通常モードの Project 集合は、部分木の Activity の `Activity.projectId` と、部分木の Activity を `parentActivityId` に持つ
  Plan 由来 Project の和 (特権 / LEGACY は全対象)。
- (2026-12-31 追補) 既存 Project は V92 で Root Activity 直下へ一括移行した (`parent_activity_id` の backfill、
  無い場合は `v92-proj-<projectId>` の SYSTEM Activity 補完)。通常モードの Project 集合は「部分木内の親 Activity」に加えて
  「Root 直下」を共有範囲として含む。Plan で作る Project の `parentActivityId` 未指定は null のまま (自動的に Root にはしない)。
- (2026-12-29 追補) 通常モードの Revision 追加と apply は、Plan の `targetProjectId` と Definition の
  `parentActivityId` / `parentProjectId` が選択中 User Activity の scope 内であることを検査し、範囲外は 403 `forbidden_scope`。
  特権モードで範囲外の親を持つ Revision を作成してあっても、通常モードでは apply できない。
