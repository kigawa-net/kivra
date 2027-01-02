# 21. 画面遷移図（既存 Control Center UI + Plan / Project 新機能）

- 日付: 2026-12-15（2026-12-19 に実装状況を更新）
- 対象: `/ui/compose`（Compose Wasm）と、`kivra-core` の Plan / Project（設計仕様 2026-12-15 §5〜§10。コードのコメントは `docs/design/20-plan-project.md` を参照している）
- 状態:
  - §1 は**実装済み**。正は `kivra-compose-ui`（`Route.kt` / `Navigation.kt` / `App.kt`）と `kivra-compose-ui/src/wasmJsMain/.../screens/`。
  - ドメイン（`kivra-core/.../core/plan/`）、HTTP API（`kivra-app/.../routes/PlanRoutes.kt`）、DB（`V84__plan_project.sql`）は main にマージ済み（2026-12-19、CI 緑・dev デプロイ済み）。
  - §2 のうち**一覧（`#/plans`）・作成（`#/plans/new`）・Plan ワークスペース（`#/plans/<planId>`）は実装済み**（2026-12-19。`PlansScreen.kt` / `PlanNewScreen.kt` / `PlanDetailScreen.kt` が `ApiClient` の Plan 系 API を呼ぶ）。
  - 2026-12-19 に追加: Revision 詳細（`#/plans/<planId>/revisions/<revisionId>`）、招待の応答（`#/invitations/<invitationId>`）、招待の取消 API（`POST .../invitations/{invitationId}/revoke` と `GET /api/invitations/{invitationId}`）。
  - 2026-12-19 に追加: Discussion タブ（`plan_messages` の送受信、docs/design/22）。
  - 2026-12-19 に追加: 本人操作の主体確認 (`X-Acting-Activity` ヘッダ、docs/design/23) と **Identity Selector の操作化** (ヘッダの「操作:」ドロップダウン。Operator と Root Activity を選ぶ。選択中の主体と対象の Activity が一致するときだけ本人操作のボタンが出る)。
  - 未実装の項目なし (Plan / Project の画面と API は揃った)。

## 0. 読み方

- 実線 = ハッシュ URL が変わる画面遷移。点線 = ダイアログ・メニュー・タブなど、URL を変えない操作。
- 遷移はすべて `navigate(Route)` → `location.hash` → `parseRoute` の一方通行。ブラウザの戻る/進む・URL 直打ちは `hashchange` から同じ `parseRoute` に入る。
- 詳細（Run・Operation・Activity など）を開くと、`withProjectOf` が今のプロジェクトを URL に引き継ぐ（一覧から開いた詳細は、その一覧のプロジェクトの中に残る）。
- 「※URL のみ」= 画面内にリンクが無く、URL 直打ちでしか開けない（サイドナビにも出ない）。
- 画面内のタブはローカル状態（`remember`）で、URL を変えない。タブを共有したいときは URL を足す（本書 §2.5 の提案は Revision だけ URL を持つ）。
- 旧形式の一覧 URL（`#/tasks` など）は `resolveLegacy` で `#/projects/<id>/tasks` へ**置き換える**（履歴に残さない）。行き先が決まらないときはプロジェクト一覧＋案内（`Route.ProjectChooser`）になる。

## 1. 既存 UI（実装済み）

### 1.1 シェル

常設の部品は 2 つ。

| 部品 | 内容 |
|---|---|
| サイドナビ | `Kivra`、Root Operation (Activity の木) と計画の 2 項目（docs/design/19 §3.0、2026-12-23）。他の全体画面は URL のみ。スマートフォン幅 (0〜599px) では全画面の選択画面として開く（docs/design/19 §9） |
| ヘッダー | パンくず、プロジェクト切替（同じ画面種別で切替・一覧へ）、検索、承認待ちの件数、役割、更新 |

サイドナビの 3 項目以外の全体画面（予算・FX、Operation、自動化、担当）は**URL のみ**で開く。プロジェクト配下の画面は、ダッシュボードのカードと、未分類のときだけ出るリンクの列から開く。

### 1.2 全体 → プロジェクト → プロジェクト配下

図は画面のつながりだけを示す（ハッシュは §1.5）。「※URL のみ」は画面内に入口が無い画面。

```mermaid
flowchart TD
  Entry(["ブラウザ /ui/compose"])

  subgraph Shell["常設シェル"]
    Sidebar["サイドナビ"]
    Header["ヘッダー"]
  end

  subgraph Global["全体（プロジェクトを持たない）"]
    Home["ホーム"]
    Projects["プロジェクト一覧"]
    Activities["Activity"]
    BudgetG["予算・FX<br/>※URL のみ"]
    OperationsG["Operation<br/>※URL のみ"]
    Autopilot["自動化<br/>※URL のみ"]
    AssigneesG["担当（全体）<br/>※URL のみ"]
  end

  subgraph ProjectPages["プロジェクト配下"]
    Dashboard["ダッシュボード"]
    Tasks["タスク（Run 一覧）"]
    Memory["記憶<br/>※URL のみ"]
    AssigneesP["担当<br/>※URL のみ"]
    BudgetP["予算"]
    Settings["設定"]
    OpsP["Operation<br/>※URL のみ"]
    OrdersP["order<br/>（P4c 後は空白）"]
    ApprovalsP["承認<br/>（P4c 後は空白）"]
  end

  subgraph Details["詳細"]
    RunDetail["Run 詳細"]
    OpDetail["Operation 詳細"]
    OpChildren["子 Operation 一覧"]
  end

  Entry --> Home
  Sidebar --> Home & Projects & Activities
  Sidebar -->|"プロジェクトの行"| Dashboard
  Header -->|"一覧へ"| Projects
  Header -.->|"プロジェクト切替"| Dashboard
  Header -->|"承認待ち"| ApprovalsP
  Header -->|"承認待ち（全体）"| Home

  Projects -->|"行"| Dashboard
  Projects -->|"未分類"| Tasks

  Home -->|"失敗・実行中"| Tasks
  Home -->|"予算"| BudgetP
  Home -->|"開く"| Dashboard

  Dashboard -->|"最近の Run"| RunDetail
  Dashboard -->|"設定"| Settings
  Dashboard -->|"予算"| BudgetP
  Dashboard -.->|"Activity（不整合: §4.2）"| Activities

  Tasks -->|"Run"| RunDetail
  OperationsG -->|"Operation"| OpDetail
  OpsP -->|"Operation"| OpDetail
  OpDetail -->|"子"| OpChildren
  OpChildren -->|"Operation"| OpDetail

  Legacy["旧い一覧 URL<br/>#/tasks など"] -->|"resolveLegacy"| Tasks
  Legacy -->|"行き先が決まらない"| Projects
  Invalid["不正な URL<br/>（その場にエラー表示）"]
```

補足:

- 未分類（`#/projects/unassigned/...`）はタスク・order・承認・記憶の 4 画面だけ。ダッシュボード・担当・予算は解釈できないリンクになる。`#/projects/unassigned` はタスク（`landingPageOf`）。
- 実プロジェクトでは、記憶・担当・Operation への画面内リンクが無い（URL で開く）。タスクはホームの件数ボタンから開ける。
- プロジェクト切替は「今の画面と同じ種類」を開く。全体の画面（ホームなど）から選ぶと、そのプロジェクトのダッシュボードになる。

### 1.3 Activity 階層と詳細

```mermaid
flowchart TD
  Activities["Activity<br/>#/activities"]
  ActivityDetail["Activity 詳細<br/>#/activities/&lt;aid&gt;"]
  HOrder["Hierarchy Order 詳細<br/>#/activities/&lt;aid&gt;/orders/&lt;oid&gt;"]
  HTask["Hierarchy Task 詳細<br/>#/activities/&lt;aid&gt;/orders/&lt;oid&gt;/tasks/&lt;tid&gt;"]
  Mod["改変要求 詳細<br/>#/modifications/&lt;requestId&gt;"]

  Activities -->|"ノードを選んで「詳細を開く」"| ActivityDetail
  Activities -->|"承認待ちキューの行"| Mod
  ActivityDetail -->|"Children / Orders タブの行"| HOrder
  ActivityDetail -->|"History タブの改変要求"| Mod
  HOrder -->|"Tasks タブの行"| HTask
  HOrder -->|"History タブの改変要求"| Mod

  ActivityDetail -->|"パンくず: Activity"| Activities
  HOrder -->|"パンくず: Activity 詳細"| ActivityDetail
  HTask -->|"パンくず: Order 詳細"| HOrder
  Mod -->|"パンくず: Activity"| Activities
```

Activities 画面の表示モード（Hierarchy / Messages / Permissions / Execution / Budget）は同じ画面の `FilterChip` で、URL を変えない。グラフのノード選択もローカル状態で、`詳細を開く` を押したときだけ `#/activities/<aid>` へ遷移する。

### 1.4 画面内のタブ・ダイアログ

| 画面 | タブ / 主要セクション | URL |
|---|---|---|
| Activities | Root Operation の Activity 詳細 (8 タブ、Overview に全体の承認待ち) + 「全体グラフ」切替 (Hierarchy / Messages / Permissions / Execution / Budget、Activity の作成) | 2026-12-25 確定 UI 仕様 |
| Activity 詳細 | Overview / Activities / Orders / Messages / Permissions / Budget / Modifications / Settings。Overview から関連 Project ページへ | 2026-12-25 確定 UI 仕様 |
| Hierarchy Order 詳細 | Overview / Children / Tasks / Messages / Perms / History / Deps | 変えない |
| Hierarchy Task 詳細 | Overview / Tasks / Runs / Messages / Permissions / Modifications / Deps / Costs (2026-12-28 に Modifications を追加) | 変えない |
| 改変要求 詳細 | 承認 / 却下 / 適用、Revision 履歴、差分 | 変えない |
| ダッシュボード | Run 状態別件数 / 最近の Run / 費用 / 最近の活動 / Activity / リポジトリの対応 / チャット | 変えない |
| タスク | Run の絞り込み（状態）、Run の投入 | 変えない |
| Run 詳細 | 解放（運用者）、PR、実行の経過、状態の経過 | 変えない |
| 検索ダイアログ | Run / order を検索して詳細へ | 変えない（選ぶと遷移） |
| 作成フォーム | Activity / Order / Task / Message / 改変要求 | 変えない（投稿後に同じ画面を読み直す） |

ダイアログ・フォームの送信は「同じ画面を読み直す」だけで、遷移しない。改変要求の作成後に `#/modifications/<id>` へ行くのは、承認待ちキューや履歴の行を押したときだけ。

### 1.5 ルート一覧（実装済み）

| 画面 | ハッシュ |
|---|---|
| ホーム | `#/` |
| プロジェクト一覧 | `#/projects` |
| Activity（全体・Root 詳細） | `#/activities` |
| 全体の予算・FX | `#/budget` ※URL のみ |
| Operation（全体） | `#/operations` ※URL のみ |
| 自動化 | `#/autopilot` ※URL のみ |
| 担当（全体） | `#/assignees` ※URL のみ |
| プロジェクト（ダッシュボード） | `#/projects/<id>` / `#/projects/<id>/dashboard` |
| プロジェクト配下のページ | `#/projects/<id>/{tasks,orders,approvals,memory,assignees,budget,settings,operations}` |
| Run 詳細 | `#/projects/<id>/runs/<runId>`、`#/runs/<runId>` |
| Operation 詳細 | `#/projects/<id>/operations/<opId>`、`#/operations/<opId>` |
| 子 Operation 一覧 | `#/operations/<opId>/operations` |
| Activity 詳細 | `#/activities/<aid>` |
| Hierarchy Order 詳細 | `#/activities/<aid>/orders/<oid>` |
| Hierarchy Task 詳細 | `#/activities/<aid>/orders/<oid>/tasks/<tid>` |
| 改変要求 詳細 | `#/modifications/<requestId>` |
| 旧い一覧（互換） | `#/tasks` `#/orders` `#/approvals` `#/memory` `#/runs` |
| 未分類 | `#/projects/unassigned/{tasks,orders,approvals,memory}`（ほかは不正なリンク） |

## 2. Plan / Project 新機能（一覧・作成・ワークスペースは実装済み）

### 2.1 設計方針

- Plan は Project の子ではなく、**親を持たない独立した計画空間**（設計仕様 §5）。したがって `#/plans/...` をトップレベルに置き、Project の下には置かない。
- Project は Plan の確定 Revision を適用してできる（CREATE）、または既存 Project を改変する（REPLAN）。画面は「Plan を進める」と「Project の Revision を見る／再計画する」の 2 系統。
- 画面の操作可否は `PlanStatus` / `PlannerStatus` から決める。遷移表に無い操作はボタンを出さない（最終判定はサーバー）。
- 計画案の `ProjectDefinition.parentActivityId` で Project の親 Activity を指定できる（2026-12-25、V86）。適用後は Plan ワークスペースから作成先 Activity へ遷移する。既存の `parentProjectId` (Project の親) はそのまま残し、存在確認はサーバーで行う。
- 既存 Project ページ (`#/projects/<id>/<page>`) の機能は Activity 詳細の Overview「Project」節から開く (`activityProjectLinks`)。トップレベルに Project 項目は置かない。
- プロジェクト一覧とダッシュボードは、既存 `/api/projects` の応答に載る Project の状態 (`status`) を表示する (2027-01-02、`docs/design/30-existing-project-api.md`)。
- 既存 Project からの再計画は `#/plans/replan/<projectId>` (`Route.PlanReplan`) で Plan 作成フォームを REPLAN・対象 Project 選択済みで開く。Activity の Project 節と Project の履歴ページ (`#/projects/<id>/revisions`) から開始できる。
- 改変 (Modification) の画面では自己改変と子からの改変を区別し、申請者・承認者・対象を表示する（確定 UI 仕様）。
- Hierarchy の変更は `GET /api/hierarchy/events` (SSE) の `refresh` で UI が即時再読み込みする（2026-12-25、docs/design/19 §6.4）。接続できない場合は従来のポーリングにフォールバックする。
- 操作主体は Activity（`createdBy` / `Planner.activityId`）。V87 (2026-12-27) 以降は通常モードで、対応付けられた User Activity だけをヘッダの「操作:」から選ぶ。選択は `X-Kivra-Operation-Mode: normal` + `X-Acting-Activity` で送り、サーバーは選択中 User Activity の配下だけを許す。本人操作は選択中の主体と対象の Activity が一致するときだけ出す（`actingMatches`）。選択はメモリのみ。特権モードは状態表示と常設警告になり、操作主体の偽装をしない。
- API は `PlanRoutes.kt` に実装済み（main）。読み取りは `READ`、作成・招待・参加・Revision・確定・適用・状態変更は `ORDER_MANAGE`（Task API と同じく `KIVRA_AUTH_MODE` 設定時だけ登録）。Plan の確定（`finalize`）と Project への反映（`apply`）は別の操作・別の画面にする。
- Plan の議論（Discussion）は既存の hierarchy Message を使う想定だが、Message の受信先は Activity / Order / Task しか無く、**Plan 専用の会話スコープが未定義**。タブの位置だけ決め、API の紐付けは別途決める。

### 2.2 Plan の画面マップ

```mermaid
flowchart TD
  Plans["計画一覧<br/>#/plans<br/>招待待ち / 参加中 / 作成した / 完了"]
  PlansNew["計画の作成<br/>#/plans/new"]
  Plan["Plan ワークスペース<br/>#/plans/&lt;planId&gt;"]
  Revision["Revision 詳細<br/>#/plans/&lt;planId&gt;/revisions/&lt;revisionId&gt;"]
  Invitation["招待の応答<br/>#/invitations/&lt;invitationId&gt;"]
  ProjectDetail["Project 詳細（既存）<br/>#/projects/&lt;id&gt;"]
  ProjectRevision["Project Revision 詳細<br/>#/projects/&lt;id&gt;/revisions/&lt;revisionId&gt;"]

  Plans -->|"新規作成"| PlansNew
  Plans -->|"行を選択"| Plan
  Plans -->|"招待待ちの行"| Invitation

  PlansNew -->|"CREATE: 作成"| Plan
  PlansNew -->|"REPLAN: 対象 Project と基準 Revision (Revision が無ければ省略) を固定して作成"| Plan

  Plan -->|"タブの切替（URL は変えない）"| Plan
  Plan -->|"Revisions タブの行"| Revision
  Plan -->|"招待の応答（自分宛）"| Invitation
  Plan -->|"適用完了: 作成・更新された Project を開く"| ProjectDetail

  Invitation -->|"承諾"| Plan
  Invitation -->|"辞退"| Plans

  ProjectDetail -->|"Revision タブ"| ProjectRevision
  ProjectDetail -->|"再計画を開始"| PlansNew
  ProjectRevision -->|"由来の Plan Revision"| Revision
```

Plan ワークスペースのタブ:

| タブ | 内容 | 主な操作 |
|---|---|---|
| Overview | 種別（CREATE / REPLAN）、状態、対象 Project（REPLAN）、Active Revision、Planner の要約、状態の履歴 | 状態に応じた次の 1 操作（招待 / レビューへ / 確定 / 適用） |
| Planners | Planner の一覧（Activity、role、状態、参加日時） | 招待、離脱、解除 |
| Invitations | 招待の一覧（PENDING / ACCEPTED / DECLINED / REVOKED） | 取消（`POST .../revoke`、2026-12-28 に UI 接続）、自分宛の承諾・辞退 |
| Discussion | Plan の議論 | 送信（`POST /api/plans/{id}/messages`。宛先は特定 Planner か全 Planner 共有、docs/design/22） |
| Proposal (Revisions) | Revision の一覧（番号、作成者、根拠、日時）と提案フォーム | 提案、詳細を開く |
| Decision (Review) | Active Revision の内容と差分、確定の対象 | レビューへ、確定 |
| History | Revision 履歴の読み取り専用一覧（詳細 URL へ開く） | 詳細を開く |
| Apply | 適用の進行と結果（作成 / 更新 / 失敗理由） | 適用、再適用 |

Review / Apply は状態に応じてだけ出す（§2.3）。FINALIZED 以降は Revision の提案フォームを読み取り専用にする。

### 2.3 Plan のライフサイクル（状態と画面）

`PlanRules.checkPlanStatusTransition` の遷移表をそのまま図にする。画面のボタンはこの表に従う。

```mermaid
stateDiagram-v2
  [*] --> CREATED
  CREATED --> INVITING: 招待する
  CREATED --> CANCELLED: 取り消す
  CREATED --> ARCHIVED: アーカイブ

  INVITING --> PLANNING: 最初の招待を承諾
  INVITING --> CANCELLED: 取り消す
  INVITING --> ARCHIVED: アーカイブ

  PLANNING --> REVIEWING: レビューへ
  PLANNING --> SUSPENDED: 一時停止
  PLANNING --> CANCELLED: 取り消す
  PLANNING --> ARCHIVED: アーカイブ

  REVIEWING --> PLANNING: 計画に戻す
  REVIEWING --> FINALIZED: 確定
  REVIEWING --> SUSPENDED: 一時停止
  REVIEWING --> CANCELLED: 取り消す

  SUSPENDED --> PLANNING: 再開
  SUSPENDED --> REVIEWING: 再開
  SUSPENDED --> CANCELLED: 取り消す
  SUSPENDED --> ARCHIVED: アーカイブ

  FINALIZED --> APPLYING: 適用
  FINALIZED --> ARCHIVED: アーカイブ

  APPLYING --> APPLIED: 成功
  APPLYING --> APPLY_FAILED: 適用に失敗

  APPLY_FAILED --> APPLYING: 再適用する
  APPLY_FAILED --> CANCELLED: 取り消す
  APPLY_FAILED --> ARCHIVED: アーカイブ

  APPLIED --> ARCHIVED: アーカイブ
  CANCELLED --> ARCHIVED: アーカイブ
  ARCHIVED --> [*]
```

状態ごとの画面の出し分け:

| 状態 | 画面に出す主操作 | 遷移先 | 注意 |
|---|---|---|---|
| CREATED | 招待、取り消し、アーカイブ | INVITING / CANCELLED / ARCHIVED | まだ Planner がいない |
| INVITING | 招待の追加・取消、承諾待ちの表示、取り消し | PLANNING（承諾）/ CANCELLED | PLANNING へ直接移すボタンは出さない（承諾で移る） |
| PLANNING | Revision の提案、レビューへ、一時停止、取り消し、アーカイブ | REVIEWING / SUSPENDED / CANCELLED / ARCHIVED | 一時停止中は提案不可 |
| REVIEWING | 確定、計画に戻す、一時停止、取り消し | FINALIZED / PLANNING / SUSPENDED / CANCELLED | 確定は Active Revision の指定が必要 |
| SUSPENDED | 再開（PLANNING / REVIEWING のどちらへ戻すか）、取り消し、アーカイブ | PLANNING / REVIEWING / CANCELLED / ARCHIVED | 招待・提案は不可 |
| FINALIZED | 適用、アーカイブ | APPLYING / ARCHIVED | 内容は読み取り専用 |
| APPLYING | 進行表示のみ | APPLIED / APPLY_FAILED | 二重適用はしない（冪等） |
| APPLY_FAILED | 再適用、取り消し、アーカイブ | APPLYING / CANCELLED / ARCHIVED | 失敗理由を出す |
| APPLIED | 作成・更新された Project を開く、アーカイブ | Project 詳細 / ARCHIVED | Revision は動かさない |
| CANCELLED | アーカイブ | ARCHIVED | 内容は読める |
| ARCHIVED | なし（読み取りのみ） | — | 終端 |

Planner の状態（`PlannerStatus`）は画面の操作可否にだけ効かせる。

| 状態 | 画面での扱い |
|---|---|
| ACTIVE / THINKING / WAITING | 参加中。発言・提案・判断ができる |
| SUSPENDED | 待機。発言はできるが提案はできない |
| LEFT / REMOVED | 履歴のみ。Plan は読めるが操作できない（終端） |

Project の状態（`ProjectStatus`）は Project 詳細の表示に使うが、既存 `projects` の画面にはまだ状態の変更操作が無い。

### 2.4 画面と操作・判定の対応

| 画面 | 主操作 | HTTP API | ドメインの処理 | 主な拒否理由 |
|---|---|---|---|---|
| 計画の作成 | 作成 | `POST /api/plans` | `PlanManager.createPlan` | `INVALID_TARGET`（REPLAN の対象・基準 Revision）、`REVISION_MISMATCH`（基準が現在 Revision と違う）、`NOT_FOUND`。Revision を持たない Project は基準を省略して作れる (docs/design/28)。合意形成ルール (`agreementRule`、既定 `RECORD_ONLY`) もここで選ぶ (docs/design/29) |
| 計画一覧 | 開く、招待待ちを開く | `GET /api/plans`、`GET /api/plans/{id}` | `all` / `createdBy` | — |
| Overview | 招待 | `POST /api/plans/{id}/invitations` | `invite` | `WRONG_STATUS`（SUSPENDED・確定後）、`ALREADY_EXISTS` |
| Planners | 一覧、離脱 / 解除 | `GET /api/plans/{id}/planners`、`POST .../planners/{plannerId}/leave` / `remove` | `plannersOf` / `leave` / `remove` | `WRONG_STATUS`（終端からの変更） |
| Invitations | 一覧、承諾、辞退、取消 | `GET /api/plans/{id}/invitations`、`POST .../invitations/{invitationId}/accept` / `decline` | `acceptInvitation` / `declineInvitation` / `revokeInvitation` | `WRONG_STATUS`（PENDING 以外、SUSPENDED・確定後）、`ALREADY_EXISTS` |
| Proposal | 一覧、提案 | `GET /api/plans/{id}/revisions`、`POST /api/plans/{id}/revisions` | `revisionsOf` / `addRevision` | `WRONG_STATUS`（PLANNING / REVIEWING 以外）、`NOT_PLANNER`、`INVALID_MODIFICATION`（定義の検証）、`CYCLIC_DEPENDENCY`（親 Project） |
| Decision | レビューへ | `POST /api/plans/{id}/review` | `openReview` | `WRONG_STATUS`（Active Revision が無い、遷移不可） |
| Decision | 確定 | `POST /api/plans/{id}/finalize` | `finalize` | `WRONG_STATUS`、`REVISION_MISMATCH`（Active Revision と違う）、`NO_ACTIVE_PLANNERS`、`AGREEMENT_NOT_MET`（合意形成ルール未達、docs/design/29） |
| Apply | 適用 / 再適用 | `POST /api/plans/{id}/apply` | `apply` | `WRONG_STATUS`、`REVISION_MISMATCH`、`NOT_FOUND`、`CYCLIC_DEPENDENCY`（親） |
| 共通 | 一時停止 / 再開 / 取り消し / アーカイブ | `POST /api/plans/{id}/status` | `changeStatus` | `WRONG_STATUS`（遷移表に無い） |
| Project 詳細 | Revision 一覧、子 Project、状態変更 | `GET /api/plan-projects/{id}/revisions`、`GET .../children`、`POST .../status` | `revisionsOf` / `childrenOf` / `changeProjectStatus` | `WRONG_STATUS` |
| 履歴 (History) / Project 履歴 | 監査ログを読む | `GET /api/plans/{id}/audit`、`GET /api/plan-projects/{id}/audit` | `auditEventsOf` / `projectAuditEvents` (docs/design/24) | — |
| 概要 / Planners | 計画策定費用の合計を見る、費用を記録 | `GET /api/plans/{id}/costs`、`POST /api/plans/{id}/planners/{plannerId}/costs` | `costTotalsByPlanner` / `recordPlannerCost` (docs/design/25) | `INSUFFICIENT_BUDGET`（409）、`INVALID_MODIFICATION`、`NOT_PLANNER` |
| Planners | コンテキストを見る、作業メモを追加 | `GET /api/plans/{id}/planners/{plannerId}/context`、`GET/POST .../memory` | `contextOf` / `memoriesOf` / `addMemory` (docs/design/26) | `WRONG_STATUS`（確定後）、`NOT_PLANNER`（LEFT/REMOVED）、`ACTING_MISMATCH`、`INVALID_MODIFICATION` |
| Decision (Review) | Active Revision への判断 (賛同・反対) の集計・履歴を見る、判断を記録 | `GET/POST /api/plans/{id}/revisions/{revisionId}/judgements` | `judgementsOf` / `judgementSummary` / `judge` (docs/design/27) | `WRONG_STATUS`（一時停止中・確定後）、`NOT_PLANNER`（LEFT/REMOVED/SUSPENDED）、`INVALID_TARGET`（別 Plan の Revision）、`INVALID_MODIFICATION`（コメント長）、`ACTING_MISMATCH` |

招待の取消（`revokeInvitation`）は `POST /api/plans/{id}/invitations/{invitationId}/revoke` で公開済み（2026-12-19。PENDING からのみ、応答後は 409）。
2026-12-28 に Plan 詳細の Invitations タブから実行できるようにした。

### 2.5 追加するルート（提案）

| 画面 | ハッシュ | 備考 |
|---|---|---|
| 計画一覧 | `#/plans` | **実装済み**。サイドナビに「計画」を追加。操作主体が Activity のときは「招待待ち / 参加中 / 作成した」で絞り込み、招待待ちは行の「招待に応える」から応答画面へ（`GET /api/invitations?activityId=`、`GET /api/plans?plannerActivityId=`、2026-12-19）。2026-12-28: まだ参加していないため `GET /api/plans` に出ない PENDING 招待も、招待一覧から「招待待ちの計画」行として表示する。2026-12-29: 招待 JSON の `planName` (最小メタデータ) を「招待待ちの計画」と招待応答画面に表示する |
| 計画の作成 | `#/plans/new` | **実装済み**。既定は画面内のフォームで CREATE / REPLAN を選ぶ |
| 再計画 (Project から) | `#/plans/replan/<projectId>` | **実装済み** (2026-12-25)。`PlanNewScreen` を REPLAN・対象 Project 指定で開く。Activity の Project 節と Project 履歴ページから開始。2026-12-31: Revision を持たない Project も基準なしで作成できるようにした (適用で Revision 1 が作られる、`docs/design/28`) |
| Plan ワークスペース | `#/plans/<planId>` | **実装済み**。既定は概要タブ。タブはローカル状態 |
| Revision 詳細 | `#/plans/<planId>/revisions/<revisionId>` | **実装済み**（2026-12-19。`PlanRevisionScreen`）。共有・パンくず用に URL を持つ |
| 招待の応答 | `#/invitations/<invitationId>` | **実装済み**（2026-12-19。`PlanInvitationScreen`。`GET /api/invitations/{id}` で読む）。通知からの入口。承諾すると Plan へ。2026-12-29: 認可された `planName` があれば Plan 名と ID を表示する |
| Project Revision 詳細 | `#/projects/<id>/revisions/<revisionId>` | **実装済み**（2026-12-19。`NavDestination.Revisions` の行から開く） |

`parseRoute` / `toHash` / `breadcrumbs` / `documentTitleOf` / `sidebarSections` に追加する。Plan は Project の子ではないので、パンくずは「計画 › Plan 名 › タブ」で、Project の下には入れない。

## 3. 実装状況と前提

| 範囲 | 状態 |
|---|---|
| 既存 UI（§1） | 実装済み。`Route.kt` の全ルートと `App.kt` の描画分岐に対応 |
| Plan / Project のドメイン | 実装済み（`kivra-core` の `plan/`。`PlanManager` は Store 経由。2026-12-19 に main へマージ） |
| Plan / Project の HTTP API | 実装済み（`kivra-app/.../routes/PlanRoutes.kt`。`KIVRA_AUTH_MODE` 設定時だけ登録。GET は `READ`、書き込みは `ORDER_MANAGE`。2026-12-19 に main へマージ） |
| Plan / Project の DB | 実装済み（`V84__plan_project.sql`。`plans` / `planners` / `plan_invitations` / `plan_revisions` / `project_revisions` と `projects` の 3 列。2026-12-19 に main へ適用） |
| Plan / Project の画面（§2） | 一覧・作成・Plan ワークスペース（含む Discussion タブ）・Revision 詳細・招待の応答は実装済み（`PlansScreen` / `PlanNewScreen` / `PlanDetailScreen`（Discussion / Proposal / Decision / History タブ）/ `PlanRevisionScreen` / `PlanInvitationScreen`、Route は `Route.PlanNew` / `Route.PlanDetail` / `Route.PlanRevision` / `Route.PlanInvitation`、サイドナビに `NavDestination.Plans`）。Project Revision 詳細の URL は Project 側の「履歴」ページ（`NavDestination.Revisions`、2026-12-19）に対応済み。Identity Selector の操作化（ヘッダの「操作:」）と、Project 状態変更の導線（履歴ページの「状態」、2026-12-19）、監査ログの表示（Plan の History タブと Project 履歴ページ、`docs/design/24`、2026-12-30）と、計画策定費用の表示・記録（概要・Planners タブ、`docs/design/25`、2026-12-30）と、Planner のコンテキスト・作業メモ（Planners タブ、`docs/design/26`、2026-12-30）と、Planner の判断（Decision タブの Review に賛同・反対の集計・履歴・記録フォーム、`docs/design/27`、2026-12-31）も対応済み。**未実装の項目なし** |

実装時に決めること:

1. Plan の Project と既存の `projects` テーブルの関係。**決定済み**（`docs/design/20-plan-project.md` §2）: 既存 `projects` を正本とし V84 で `parent_id` / `current_revision_id` / `status` を追加。既存行 (`current_revision_id = null`) は基準を省いた REPLAN で再計画でき、適用で Revision 1 が作られる（2026-12-31、`docs/design/28-first-replan.md`。それ以前は対象にできなかった）。
2. Plan の議論の会話スコープ。**解決**（2026-12-19）: `docs/design/22-plan-discussion.md` で「同一 Plan 内の Planner 間」と決め、`plan_messages` に保存した（hierarchy Message とは別）。
3. 操作主体の Activity の決め方。**解決**（2026-12-19、2026-12-27 V87 で更新）: 認証ユーザーに対応付けられた ACTIVE な User Activity だけを通常モードの候補にし、対象との一致で本人操作を出す（`docs/design/23-acting-activity.md`）。認証ユーザー自身 (Operator) は候補にしない。
4. 計画一覧の「参加中」「招待待ち」を引く API。**解決**（2026-12-19）: `GET /api/plans?plannerActivityId=`（参加中）と `GET /api/invitations?activityId=&pending=`（招待待ち）を追加した。
5. 承諾・辞退・離脱の本人確認。**解決**（2026-12-19）: ヘッダ `X-Acting-Activity` で対象との一致を検査し、UI は一致するときだけ本人操作のボタンを出す（`docs/design/23`）。権限自体は `ORDER_MANAGE` のまま（仕様 §20 の未確定事項に依存させない）。
6. 招待の取消（`revokeInvitation`）の HTTP API。**解決**（2026-12-19）: `POST /api/plans/{id}/invitations/{invitationId}/revoke` を追加した。
7. Plan 経由で作った Project の状態を変える導線。**解決**（2026-12-19）: **Project の「履歴」ページ（`#/projects/<id>/revisions`）のヘッダ**に「状態」と、移せる先のチップを置いた（`ProjectStatusSection`）。状態は Plan の確定と対になる概念なので履歴に置く。運用者（`ORDER_MANAGE`）だけが出せる。

## 4. 実装との食い違い（画面遷移に関係する既知の点）

1. **order / 承認の画面は P4c で退役済み**。`Route.ProjectPage(Orders|Approvals)` と `Route.OrderDetail` / `Route.OrderCycles` は URL として解釈できる。**解決**（2026-12-25）: 検索ダイアログの Order は Hierarchy Order の一覧 (`GET /api/hierarchy/orders`) を引き、`Route.HierarchyOrderDetail` へ開くように読み替えた。プロジェクトのリンク列からは `retiredProjectPages`（Orders / Approvals）を外し (`projectLinksFor`)、退役画面の URL は空白ではなく「Activity から開く」案内を出す。ヘッダーの承認待ちも Activities 画面へ繋いだ。 **残った退役 API の呼び出しを撤去**（2026-12-31）: ヘッダーの承認待ち件数の源を `GET /api/selfdev/stop-requests`（退役済みで常に 404）から改変の承認キュー (`GET /api/hierarchy/modifications` の `REQUESTED`) に変え、ホーム・プロジェクト一覧の要約から退役 API の集計（承認待ち・order）を外した。旧 order の詳細 URL (`Route.OrderDetail` / `OrderCycles`) も空白ではなく退役案内を出す。`ApiClient` / `ProjectApi` から退役した order / 停止要求のメソッドを削除した。
2. **ダッシュボードの「Activity を見る」が Route の不変条件に反する**。**解決**（2026-12-19）: `Route.Page(NavDestination.Activities)`（全体の Activity 一覧）に変更した。クリック時の `IllegalArgumentException` は解消。
3. **`#/messages` は実装済み**（2026-12-25）。`Route.Page(NavDestination.Messages)` と `MessagesScreen` を接続した。サイドナビには出さない URL のみの全体画面。Activities の Messages タブと各詳細の Messages タブもそのまま使える。**2026-12-31: 見る主体はヘッダーの「操作:」で選んだ User Activity に固定**（ID 入力と ACTIVITY/ORDER/TASK の切替は廃止、docs/design/19 §4.3）。ORDER / TASK 宛の Message は各詳細の Messages タブから見る。
4. **サイドナビは 2 項目だけ**（Root Operation = Activity の木、計画）。2026-12-23 にトップレベルを Root Operation と独立した Plans のみにした (`docs/design/19 §3.0`)。ホーム・プロジェクト・全体の予算・Operation・自動化・担当・Messages (`#/messages`) は URL のみ (旧 URL の互換は残す)。Plan 以外はすべて Activity 配下から辿り、Order / Task / Run は所属 Activity から開く。
5. **実プロジェクトの記憶・担当・Operation への画面内リンク**。**解決**（2026-12-25）: 未分類だけでなくすべてのプロジェクト画面の上にプロジェクトのリンク列 (`ProjectLinks`) を出し、記憶・担当・Operation・履歴・予算・設定・タスクへ画面内から開けるようにした。

## 2.6 操作コンテキスト切替の画面遷移 (V87, 2026-12-27)

- 通常モードで User Activity を切り替えると、全画面のデータを読み直す (`refreshCount`)。Activity 詳細・Order/Task/Run/改変詳細・
  Plan 詳細/Revision/招待・残る旧詳細画面にいた場合は、見られない可能性のある詳細を開き続けず `safeRouteOnContextChange` で
  Activities 一覧へ移る。Activities 一覧・Plans 一覧などのページ画面はその場に留まり、新しい主体に見える内容だけを再取得する。
- 特権モード開始はアクセス範囲が広がるだけなので現在の画面を保ち読み直す。終了は範囲が通常モードに戻るため、詳細画面からは
  同様に Activities へ退避し読み直す。通常モードの `#/activities` は一覧の最上位 (選択中 User Activity) を Root として
  Activity 詳細を開き、Activity Tree もコンテキストごとに読み直す。
- 特権の期限切れ・サーバの拒否・セッション切れ・ログアウトでは操作コンテキストを通常モードに戻し、特権トークンと選択を破棄する。
  セッション切れ時は既存の SessionBanner を出し、/api へ追加要求を送らない。再ログイン後は User Activity 候補を読み直してから表示する。
- 対応付け可能な User Activity が無いときはヘッダに権限エラーの空状態を出し、Activities/Plans の操作はサーバの 403 の文言を残す。
- 通常モードで選択中 User Activity 自身 (境界) の Activity 詳細 Permissions タブを開いたときは、範囲外の親 Activity を
  取りに行かず、親からの未割当権限は範囲外のため非表示と明示する (エラーではなく状態表示)。特権モード中かつ `ASSIGNEE_MANAGE` を
  持つときだけ、USER Activity の Permissions タブに認証ユーザーの対応付け管理 (`memberRef` 一覧・追加・解除) を出す。
- 通常モードでは旧来の Project 配下画面・Project 一覧も、サーバが選択中 User Activity の Project 集合に絞った結果だけを表示する。
  範囲外への直接アクセスはサーバの 403 `FORBIDDEN_SCOPE` (または既存の 404 隠蔽) になる。
