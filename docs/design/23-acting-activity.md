# 23. Acting Activity (ユーザーの操作主体と特権モード)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §6 Planner・§7 参加・離脱・§11 Message Model・§20 未確定事項
  (Planner の権限・Creator Activity・主体の一致)、および操作主体・特権モード要件 (V87)
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Project)、`docs/design/18-activity-order-task-hierarchy.md`
- 状態: 実装済み (V87、2026-12-27)。旧 2026-12-19 版の「表示専用の Operator / Root 選択」と `X-Acting-Activity` のみの検査を置き換える
- 日付: 2026-12-19 初版、2026-12-27 V87 改定

## 1. 背景

Plan の本人操作 (招待の応答・離脱・Revision 提案・議論送信) だけでなく、Hierarchy の閲覧・作成・変更・承認・通信・Budget でも、
「ログインしている認証ユーザー」と「実際にどの User Activity として動くか」を分ける必要がある。旧版は `X-Acting-Activity` を
Plan の 5 経路だけで比較し、権限は認証ユーザーのグローバル権限のままで、UI の選択も表示専用だった。V87 ではこれを
サーバ側の検査を伴う通常モードと、明示的に開始する特権モードに分ける。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| 通常モード (既定) | 認証ユーザーは、自分に対応付けられた ACTIVE な `USER` Activity だけを操作主体として選べる。1 つも無ければ操作できない (権限エラー / 空状態) |
| 認証ユーザーと主体の対応 | `hierarchy_user_activity_members (activity_id, owner_key)`。`GET /api/operation-context/user-activities` が対応付け済みの ACTIVE な USER Activity を返す。USER Activity 作成時は作成者を自動対応付け。管理者 (`ASSIGNEE_MANAGE`) は `POST/DELETE /api/operation-context/activities/{id}/members` で対応付けを操作できる |
| リクエストの伝え方 | `X-Kivra-Operation-Mode: normal` + `X-Acting-Activity: <selected User Activity id>`。ENFORCE ではヘッダ無しも通常モードで、主体が無ければ 403 `ACTING_REQUIRED` (fail-closed) |
| 通常モードの権限 | 選択中 User Activity の配下 (subtree) だけを閲覧・操作できる。認証ユーザーが Root や ADMIN でも、それだけで配下外を操作できない (範囲外は 403 `FORBIDDEN_SCOPE`)。既存の自己改変・承認者・Message 送信権限・Bind・Budget・Revision のドメイン規則はそのまま適用する |
| 通常モードの Plan | 選択中 User Activity を作成者 / Planner として扱う。Plan の作成 (`createdBy`)・招待 (`invitedBy`)・招待応答・離脱・Revision 提案・議論送信は選択中 Activity と一致必須 (不一致 403 `ACTING_MISMATCH`)。招待先 Activity も選択中 User Activity の配下に限る (範囲外は 403 `forbidden_scope`)。読み取りは作成者または Planner の Plan に限り、参加していない Plan の直接参照は 403 `forbidden_scope` |
| 通常モードの承認 | Modification の `decide` と Budget 追加申請の `decide` は、対象だけでなく承認者 (親 Activity / Order / Task / Root 自身) も選択中 User Activity の配下に限る。範囲外の承認者を名乗る操作は 403 `FORBIDDEN_SCOPE`。特権モードだけが承認者一致・範囲を上書きする |
| 特権モード | 明示的な開始/終了。`POST /api/operation-context/privileged/start` はサーバ側で `PRIVILEGED_MODE` を持つ者だけ (ENFORCE では ADMIN のみ)。30 分の不透明トークンを発行し、DB には SHA-256 ハッシュだけを保存する。`X-Kivra-Operation-Mode: privileged` + `X-Kivra-Privileged-Token` で使う |
| 特権の失効 | 明示終了 (`POST /api/operation-context/privileged/stop`)、期限切れ、ログアウト (本人の全付与を失効)、権限剥奪 (開始時と利用のたびに現在の実効権限 `PRIVILEGED_MODE` を再確認) で無効。トークンは応答で一度だけ返し `Cache-Control: no-store` |
| 特権の意味 | 全対象・全管理操作。通常の承認者一致・Message 通信制限・Plan 参加範囲を管理操作として上書きできるが、参照整合性・循環禁止・Revision の CAS などのドメイン不変条件は維持する |
| なりすまし禁止 | 特権操作は User Activity を偽装しない。操作コンテキストの `actingActivity` は null、監査の `actingActivityId` も null。UI も特権中は操作主体の切替を出さない |
| 監査 | `operation_audit_events` に認証ユーザーのハッシュ `actor_ref` (sha256 の先頭 12 hex)・モード (`NORMAL`/`PRIVILEGED`)・操作主体 ID (通常のみ)・操作 (`GET/POST ... path` または `PRIVILEGED_MODE_START`/`STOP`)・対象・結果を追記専用で記録する。owner key やトークンは記録しない |
| 失敗時の扱い | 未知のモード・未対応付け・不一致・非 USER・非 ACTIVE・期限切れ・失効・権限剥奪はすべて fail-closed。UI の出し分けは UX のみで、サーバが最終判定する |
| 互換 | 権限モード OFF の開発用で明示的な操作ヘッダの無い従来要求だけ `LEGACY` として全対象を許す。SHADOW/ENFORCE ではヘッダ無しも通常会話として扱う。既存 MCP の認可は変更しない |

## 3. 実装

### 3.1 DB (V87)

- `hierarchy_user_activity_members (activity_id, owner_key, created_at)` — 認証ユーザーと USER Activity の対応付け。
- `operation_mode_grants (token_hash, principal_key, issued_at, expires_at, revoked_at)` — 特権モードの短期付与 (ハッシュのみ)。
- `operation_audit_events (id, occurred_at, actor_ref, operation_mode, acting_activity_id, action, target, result, detail)` — 追記監査。

### 3.2 サーバ

- `routes/OperationContext.kt`: `OperationMode` (NORMAL / PRIVILEGED / LEGACY)、`OperationContext`、`OperationContextService`。
  解決・スコープ判定 (選択中 User Activity の配下)・特権発行/失効・監査・`ApplicationCall.resolveOperation` (変更メソッドの
  完了後に監査を 1 行追記) を持つ。
- `routes/OperationContextRoutes.kt`: `GET /api/operation-context/user-activities` (READ)、
  `POST/DELETE /api/operation-context/activities/{id}/members` (ASSIGNEE_MANAGE)、
  `POST /api/operation-context/privileged/start` (実効権限 `PRIVILEGED_MODE`。開始と利用で同じ基準)、`POST .../privileged/stop` (本人認証のみ)。
- `routes/HierarchyRoutes.kt` / `HierarchyCommsRoutes.kt` / `HierarchyBudgetRoutes.kt` / `HierarchyRunRoutes.kt` / `PlanRoutes.kt`:
  各ハンドラで操作コンテキストを解決し、通常モードは対象 ID / 一覧結果を選択中 User Activity の配下に制限する。
  特権モードは `ModificationManager.decide`・`MessageService.sendResolved`・`BudgetManager.decideIncrease` の
  承認者一致・通信制限だけを上書きし、参照・循環・Revision の検証はそのまま残す。
- `PlanRoutes.kt`: 通常モードで選択中 Activity の作成/参加 Plan に制限し、Plan 本人操作は選択中 Activity と一致必須。
  招待先 Activity も通常モードは選択中 Activity の配下に限る。
- `HierarchyCommsRoutes.kt` / `HierarchyBudgetRoutes.kt`: 通常モードでは対象に加えて承認者も選択中 User Activity の配下に限る
  (境界の自己改変・予算増額を範囲外の親を名乗って承認できない)。
- `Application.kt`: `OperationContextService` を DB Store で配線し、`configureOidcSessionRoutes` のログアウトで
  本人の特権付与を全失効する。
- `auth/Permissions.kt`: `Permission.PRIVILEGED_MODE` を追加。ENFORCE では `Role.ADMIN` だけが持ち、OFF/SHADOW の
  旧来管理者も開始できる。MCP の権限表・認可は変更しない。

### 3.3 クライアント

- `ApiSession.kt` の `ApiOperationContext`: 通常モードの選択活動、特権トークン・期限をメモリに持つ。セッション切れ・
  特権エラー code で通常モードへ戻す。
- `ApiClient.kt`: すべての API 要求に `X-Kivra-Operation-Mode` と `X-Acting-Activity` (通常) または
  `X-Kivra-Privileged-Token` (特権) を付ける。特権中は `X-Acting-Activity` を送らない。`getOperationUserActivities` /
  `startPrivilegedMode` / `stopPrivilegedMode` を追加。
- `App.kt`: 対応付け済み User Activity の読み込みと自動選択 (無ければ権限エラー表示)、ヘッダの通常/特権状態と切替、
  「特権モードを開始」(実効権限に `PRIVILEGED_MODE` があるときだけ表示)、PC/スマホ共通の常設警告バナーと「特権モードを終了」、
  期限切れの自動終了、切替時の再取得と `safeRouteOnContextChange` による詳細画面からの退避。画面の作り直し (`contextEpoch`) は
  特権の開始・終了 API と状態反映が終わってから行い、`refreshCount` もここでは進めない。終了直後に失効済みトークンや
  範囲外の旧詳細 (例: 特権中に見ていた Kivra Root) で旧画面が読み直して 403 になる競合を避ける。
- `ActivityTreeSidebar.kt` / `HierarchyScreens.kt`: 操作コンテキストごとに Activity Tree を読み直す。`#/activities` の Root は
  一覧の最上位 (通常モードでは選択中 User Activity) とし、同じ Activity 詳細を開く。最上位 Activity の作成は特権モードのみ表示。
  詳細の作成・送信・改変・Run 開始は一覧が空でも操作できる (`LoadedList` の `header`)。Task 詳細に Modifications タブを追加。
  改変詳細はサーバ解決の承認者を使い、状態に合う操作だけを出す。
- `PlanNewScreen.kt`: 通常モードで作成する Activity を選択中 User Activity に固定し、未選択時の表示と送信値を一致させる。
- `PlansScreen.kt` / `PlanDetailScreen.kt` / `PlanInvitationScreen.kt`: 既存の `actingMatches` で通常モードの主体一致を出し分け、
  特権中は管理操作として許可する。Plans 一覧は参加前の PENDING 招待も招待一覧から補って表示し、Invitations タブから取消できる。

## 4. テスト

- `kivra-app` `OperationContextTest`:
  - 通常モードは対応付け済み ACTIVE な USER Activity だけを許し、ヘッダ無し・未対応付け・非 USER は fail-closed。
  - 特権付与は principal 束縛・ハッシュ保存のみ・期限切れ・終了・全失効で無効。PRIVILEGED_MODE が無い利用者は使えない。
  - 通常スコープは選択中 User Activity の subtree のみ。ADMIN / Root でも配下外は 403。
  - ルート: 通常作成・配下一覧・範囲外 403、特権開始/利用/終了、特権による範囲外作成、監査の actor/mode/acting/target 分離。
  - 承認: 通常モードで境界の自己改変を範囲外の親を名乗って承認できない (403)、範囲内の親は可、特権は上書き可。
    特権開始は SHADOW でも実効権限 `PRIVILEGED_MODE` で判定される。
  - Plan: 通常モードの作成主体一致・参加 Plan 制限・招待先の配下制限、特権による別主体 Plan の作成/閲覧/招待。
- `kivra-app` `RolesCoverageArchitectureTest`: 新ルートの権限表と認証入口の固定リストを更新。
- `kivra-app` `MigrationChainTest`: V87 を追加。
- `kivra-compose-ui` `OperationContextUiTest`: 候補が対応付け済み User Activity だけ、特権開始権限 (SHADOW を含む)、
  通常/特権/主体なしの表示、特権の `actingMatches`、詳細画面からの安全な退避。
- `kivra-compose-ui` `ActivityTreeRulesTest` / `PlanRulesTest`: 部分木一覧の最上位 Root 選択、一覧に未掲載の PENDING 招待の補完。
- 既存の Hierarchy / Plan / Comms / Budget / Run ルートテストは権限 OFF の LEGACY 経路で従来どおり通る。

## 5. 残る既知の点

- 認証ユーザーの対応付けを管理する UI は未実装 (API のみ)。USER Activity 作成時の自動対応付けと管理 API で行う。
- 通常モードの Plan 招待待ち一覧は、まだ参加していない Plan の名称を `GET /api/plans/{id}` で読めないため Plan ID と招待 ID の表示になる。
  承諾後に Plan 詳細で名称・内容を確認できる。
- `/api/plans` 以外の旧来 API (`/api/projects`、`/api/selfdev/*`、`/api/tasks`、`/api/runs`、Project 配下の画面) は認証ロールの権限で判定され、
  選択中 User Activity の配下スコープでは未制限 (既存機能を保持)。Activity / Order / Task / Message / Modification / Run / Budget / Plan は V87 の対象。
- 通常モードで境界の User Activity 自身の Activity 詳細を開き Permissions タブを見ると、範囲外の親 Activity の取得が 403 になり
  「親の権限を取得できません」と表示される (取得は fail-closed、操作は拒否される)。
- 通常モードの権限は、認証ユーザーのロール権限 (`PermissionGuard`) と選択中 User Activity の配下スコープの組み合わせで判定する。
  User Activity ごとに独立した権限表を持つわけではない。Hierarchy の Domain/Scoped Bind と自己改変・承認規則は既存どおり適用される。
- Plan の Project 側 (`/api/plan-projects/{id}`) は Plan 参加者判定の対象外 (Plan の確定後に作られた Project を Activity の Project 節から
  参照する経路)。Plan 本体の操作・閲覧は上記の主体一致・参加範囲で制限する。
- 特権トークンはメモリのみに保持し、ブラウザ再読み込みでは通常モードに戻る (サーバ側の付与は期限または終了まで残るが、トークンは
  失われる)。ログアウトではサーバ側でも全失効する。
