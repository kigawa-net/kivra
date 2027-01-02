# 23. Acting Activity (ユーザーの操作主体と特権モード)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §6 Planner・§7 参加・離脱・§11 Message Model・§20 未確定事項
  (Planner の権限・Creator Activity・主体の一致)、および操作主体・特権モード要件 (V87)
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Project)、`docs/design/18-activity-order-task-hierarchy.md`
- 状態: 実装済み (V87、2026-12-27)。旧 2026-12-19 版の「表示専用の Operator / Root 選択」と `X-Acting-Activity` のみの検査を置き換える。
  2026-12-31 追補: 既存 Project の Root 移行 (V92) と Keycloak ユーザー検索による対応付け
  2027-01-02 追補: Keycloak 26.8.2 以降の Admin REST API audience (`kc-admin-api`) と dev の設定
- 日付: 2026-12-19 初版、2026-12-27 V87 改定、2026-12-31 V92 追補、2027-01-02 追補

## 1. 背景

Plan の本人操作 (招待の応答・離脱・Revision 提案・議論送信) だけでなく、Hierarchy の閲覧・作成・変更・承認・通信・Budget でも、
「ログインしている認証ユーザー」と「実際にどの User Activity として動くか」を分ける必要がある。旧版は `X-Acting-Activity` を
Plan の 5 経路だけで比較し、権限は認証ユーザーのグローバル権限のままで、UI の選択も表示専用だった。V87 ではこれを
サーバ側の検査を伴う通常モードと、明示的に開始する特権モードに分ける。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| 通常モード (既定) | 認証ユーザーは、自分に対応付けられた ACTIVE な `USER` Activity だけを操作主体として選べる。1 つも無ければ操作できない (権限エラー / 空状態) |
| 認証ユーザーと主体の対応 | `hierarchy_user_activity_members (activity_id, owner_key)`。`GET /api/operation-context/user-activities` が対応付け済みの ACTIVE な USER Activity を返す。USER Activity 作成時は作成者を自動対応付け。対応付け管理 API は特権モード + `ASSIGNEE_MANAGE` の両方を要求する。`GET .../activities/{id}/members` は owner key を返さず `memberRef` のみ。`GET .../member-candidates` は担当に紐付く認証ユーザーと要求者本人の候補を `memberRef` + 表示名・ロール・状態 + `self` で返す。`GET .../keycloak-users?query=` は担当に紐付かない認証ユーザーを Keycloak Admin API で表示名・ユーザー名検索し、`sub` / 表示名 / username のみを返す (owner key / email は返さない)。`POST/DELETE .../members` は `principal` (owner key そのまま)・`sub` (サーバが issuer から owner key に組み立てる)・`memberRef` (候補一覧の ref) のどれか 1 つ。UI は特権モード + `ASSIGNEE_MANAGE` のときだけ Activity Permissions タブ内に出す || リクエストの伝え方 | `X-Kivra-Operation-Mode: normal` + `X-Acting-Activity: <selected User Activity id>`。ENFORCE ではヘッダ無しも通常モードで、主体が無ければ 403 `ACTING_REQUIRED` (fail-closed) |
| 通常モードの権限 | 操作・変更は選択中 User Activity の配下 (subtree) だけ。認証ユーザーが Root や ADMIN でも、それだけで配下外を操作できない (範囲外は 403 `FORBIDDEN_SCOPE`)。ただし **Activity の閲覧はすべての Activity に許す** (一覧・詳細・子・割当の読み取り。2026-12-29)。既存の自己改変・承認者・Message 送信権限・Bind・Budget・Revision のドメイン規則はそのまま適用する |
| 通常モードの Plan | 選択中 User Activity を作成者 / Planner として扱う。Plan の作成 (`createdBy`)・招待 (`invitedBy`)・招待応答・離脱・Revision 提案・議論送信は選択中 Activity と一致必須 (不一致 403 `ACTING_MISMATCH`)。招待先 Activity も選択中 User Activity の配下に限る (範囲外は 403 `forbidden_scope`)。読み取りは作成者または Planner の Plan に限り、参加していない Plan の直接参照は 403 `forbidden_scope` |
| 通常モードの承認 | Modification の `decide` と Budget 追加申請の `decide` は、対象だけでなく承認者 (親 Activity / Order / Task / Root 自身) も選択中 User Activity の配下に限る。範囲外の承認者を名乗る操作は 403 `FORBIDDEN_SCOPE`。特権モードだけが承認者一致・範囲を上書きする |
| 特権モード | 明示的な開始/終了。`POST /api/operation-context/privileged/start` はサーバ側で `PRIVILEGED_MODE` を持つ者だけ (ENFORCE では ADMIN のみ)。30 分の不透明トークンを発行し、DB には SHA-256 ハッシュだけを保存する。`X-Kivra-Operation-Mode: privileged` + `X-Kivra-Privileged-Token` で使う |
| 特権の失効 | 明示終了 (`POST /api/operation-context/privileged/stop`)、期限切れ、ログアウト (本人の全付与を失効)、権限剥奪 (開始時と利用のたびに現在の実効権限 `PRIVILEGED_MODE` を再確認) で無効。トークンは応答で一度だけ返し `Cache-Control: no-store` |
| 特権の意味 | 全対象・全管理操作。通常の承認者一致・Message 通信制限・Plan 参加範囲を管理操作として上書きできるが、参照整合性・循環禁止・Revision の CAS などのドメイン不変条件は維持する |
| なりすまし禁止 | 特権操作は User Activity を偽装しない。操作コンテキストの `actingActivity` は null、監査の `actingActivityId` も null。UI も特権中は操作主体の切替を出さない |
| 監査 | `operation_audit_events` に認証ユーザーのハッシュ `actor_ref` (sha256 の先頭 12 hex)・モード (`NORMAL`/`PRIVILEGED`)・操作主体 ID (通常のみ)・操作 (`GET/POST ... path` または `PRIVILEGED_MODE_START`/`STOP`)・対象・結果を追記専用で記録する。owner key やトークンは記録しない |
| 失敗時の扱い | 未知のモード・未対応付け・不一致・非 USER・非 ACTIVE・期限切れ・失効・権限剥奪はすべて fail-closed。UI の出し分けは UX のみで、サーバが最終判定する |
| 通常モードの旧来 API | `/api/projects`、`/api/projects/{id}/*`、`/api/plan-projects/{id}/*`、`/api/runs*`、`/api/tasks`、`/api/admin/runs*`、`/api/selfdev/*`、Project 配下画面向け API も通常モードの対象範囲に従う。見える Project は、選択中 User Activity 部分木の Activity の `Activity.projectId` と、部分木の Activity または Root Activity を `parentActivityId` に持つ Project の和。Root 直下は既存 Project の移行先 (V92) であり共有 Project。一覧は ReadScope と `ProjectFilter.Within` の交差で絞り、範囲外の直接参照・変更は 403 `FORBIDDEN_SCOPE` (既存の隠蔽経路は 404)、全対象操作 (Project 新規作成・backfill・`POST /api/tasks`・全体 autopilot 操作・条件一括記憶削除・assignee 全体管理) は通常モード拒否。特権 / LEGACY は従来どおり |
| 招待待ちの Plan 名 | 招待 JSON (`GET /api/invitations?activityId=`、`GET /api/invitations/{id}`、招待作成応答) に任意の `planName` を付け、招待対象者 (通常モードは招待先本人または Plan 参加者のみ単体取得可) に Plan 名だけを最小メタデータとして返す。Plan の説明・Definition は返さず、範囲外の単体取得は 403 `forbidden_scope` |
| 境界 Activity の Permissions | Activity の閲覧は全 Activity に許すため、通常モードでも選択中 User Activity 自身の Permissions タブで親 Activity を取得して表示する (2026-12-29 変更。以前は親を取得せず範囲外と明示していた) |
| 互換 | 権限モード OFF の開発用で明示的な操作ヘッダの無い従来要求だけ `LEGACY` として全対象を許す。SHADOW/ENFORCE ではヘッダ無しも通常会話として扱う。MCP は操作ヘッダ付きの要求だけ操作コンテキストを解決し、`message_send` / `modification_decide` が範囲を検証する (docs/design/18「MCP の操作コンテキスト」) |

## 3. 実装

### 3.1 DB (V87 / V88〜V92)

- `hierarchy_user_activity_members (activity_id, owner_key, created_at)` — 認証ユーザーと USER Activity の対応付け。
- `operation_mode_grants (token_hash, principal_key, issued_at, expires_at, revoked_at)` — 特権モードの短期付与 (ハッシュのみ)。
- `operation_audit_events (id, occurred_at, actor_ref, operation_mode, acting_activity_id, action, target, result, detail)` — 追記監査。
- V92 (`V92__root_project_migration.sql`) — 既存 Project の Root 移行。Root が無く Project があるときだけ移行用 Root を作り、
  `parent_activity_id IS NULL` の既存 Project を Root 直下へ更新する。Root 直下の Project に `project_id` を持つ Activity が
  無ければ `v92-proj-<projectId>` を補完する。既存の project Activity は再利用し、DDL・削除はしない (expand-only, 冪等)。

### 3.2 サーバ

- `routes/OperationContext.kt`: `OperationMode` (NORMAL / PRIVILEGED / LEGACY)、`OperationContext`、`OperationContextService`。
  解決・スコープ判定 (選択中 User Activity の配下)・特権発行/失効・監査・`ApplicationCall.resolveOperation` (変更メソッドの
  完了後に監査を 1 行追記) を持つ。
- `routes/OperationContextRoutes.kt`: `GET /api/operation-context/user-activities` (READ)、
  `GET /api/operation-context/member-candidates` (ASSIGNEE_MANAGE + 特権。担当に紐付く認証ユーザーと本人の候補)、
  `GET /api/operation-context/keycloak-users?query=` (ASSIGNEE_MANAGE + 特権。Keycloak Admin API の service account で検索し、
  30 件/分/person の rate limit。上流失敗は固定 503 `KEYCLOAK_UNAVAILABLE`)、
  `GET /api/operation-context/activities/{id}/members` (ASSIGNEE_MANAGE + 特権、`memberRef` のみ)、
  `POST/DELETE /api/operation-context/activities/{id}/members` (ASSIGNEE_MANAGE + 特権。POST/DELETE は principal / sub / memberRef の片方。
  sub は `KIVRA_OIDC_ISSUER` から owner key を構築し、未設定は 503)、
  `DELETE /api/operation-context/activities/{id}/members/{memberRef}` (ASSIGNEE_MANAGE + 特権)、
  `POST /api/operation-context/privileged/start` (実効権限 `PRIVILEGED_MODE`。開始と利用で同じ基準)、`POST .../privileged/stop` (本人認証のみ)。
- `routes/OperationContext.kt`: `visibleProjectIds` / `OperationScope.allowsProject` / `projectFilter()` / `requireProjectScope` /
  `requireFullOperationScope` を追加し、`OperationContextService` に任意の `planProjects: ProjectStore?` を渡して
  Project の `parentActivityId` も範囲に含める (部分木内に加え Root 直下も共有)。各旧来 API ルートは認可後に操作コンテキストを解決し、
  一覧を `ProjectFilter.Within` と ReadScope の交差で絞り、直接参照・変更を検査し、全対象操作を通常モードで拒否する
  (`operations` 未配線のルート単体テストは従来どおり LEGACY)。
- `routes/HierarchyRoutes.kt` / `HierarchyCommsRoutes.kt` / `HierarchyBudgetRoutes.kt` / `HierarchyRunRoutes.kt` / `PlanRoutes.kt`:
  各ハンドラで操作コンテキストを解決し、通常モードは対象 ID / 一覧結果を選択中 User Activity の配下に制限する。
  特権モードは `ModificationManager.decide`・`MessageService.sendResolved`・`BudgetManager.decideIncrease` の
  承認者一致・通信制限だけを上書きし、参照・循環・Revision の検証はそのまま残す。
- `PlanRoutes.kt`: 通常モードで選択中 Activity の作成/参加 Plan に制限し、Plan 本人操作は選択中 Activity と一致必須。
  招待先 Activity も通常モードは選択中 Activity の配下に限る。招待 JSON に `planName` を追加し、招待対象者に最小メタデータだけを返す。
  `/api/plan-projects/{id}` 系も Project scope を検査する。通常モードの Revision 追加と apply では Plan の `targetProjectId` と
  定義の `parentActivityId` / `parentProjectId` も選択中 User Activity の scope 内であることを検査し、範囲外は 403 `forbidden_scope`。
  特権で範囲外の親を持つ定義を作成してあっても通常モードでは apply できない。
- `HierarchyCommsRoutes.kt` / `HierarchyBudgetRoutes.kt`: 通常モードでは対象に加えて承認者も選択中 User Activity の配下に限る
  (境界の自己改変・予算増額を範囲外の親を名乗って承認できない)。
- `Application.kt`: `OperationContextService` を DB Store で配線し、`configureOidcSessionRoutes` のログアウトで
  本人の特権付与を全失効する。
- `auth/Permissions.kt`: `Permission.PRIVILEGED_MODE` を追加。ENFORCE では `Role.ADMIN` だけが持ち、OFF/SHADOW の
  旧来管理者も開始できる。MCP の権限表 (scope と役割) は変更しない。操作コンテキストは docs/design/18「MCP の操作コンテキスト」。
- `auth/KeycloakUserDirectory.kt`: Keycloak Admin API の service-account client でユーザー検索する。設定は
  `KIVRA_KEYCLOAK_ADMIN_CLIENT_ID` / `KIVRA_KEYCLOAK_ADMIN_CLIENT_SECRET` (両方必須、無ければ検索無効)、
  `KIVRA_KEYCLOAK_ADMIN_BASE_URL` (省略時は issuer の `/realms/` 前)、`KIVRA_KEYCLOAK_ADMIN_REALM` (省略時は issuer の realm)。
  service account には realm-management の `view-users` だけを与える。Keycloak 26.8.2 以降は Admin REST API が
  トークンの audience (realm の frontend URL 由来の Admin API URL) と scope `kc-admin-api` を要求するため、
  client の default client scope に組み込みの `kc-admin-api` を付ける (旧版では無視される)。`KIVRA_KEYCLOAK_ADMIN_BASE_URL` は
  未設定のままにする (issuer の base URL): in-cluster の Service URL は証明書が `user.kigawa.net` 用で一致しない。
  access token はメモリに短期キャッシュし、401 は 1 回だけ再取得。
  応答には `sub` / 表示名 / username だけを写し、owner key・email・上流応答は返さない。
  dev では k8s-system の `keycloak-kivra-user-search-client-v1` Job が client `kivra-user-search` を作成し、
  Secret `kivra-keycloak-user-search` を namespace `kigawa-net-kivra-dev` に書き出す。
### 3.3 クライアント

- `ApiSession.kt` の `ApiOperationContext`: 通常モードの選択活動、特権トークン・期限をメモリに持つ。セッション切れ・
  特権エラー code で通常モードへ戻す。
- `ApiClient.kt`: すべての API 要求に `X-Kivra-Operation-Mode` と `X-Acting-Activity` (通常) または
  `X-Kivra-Privileged-Token` (特権) を付ける。特権中は `X-Acting-Activity` を送らない。`getOperationUserActivities` /
  `startPrivilegedMode` / `stopPrivilegedMode` を追加。
- `App.kt`: 操作コンテキストが決まるまで Project 一覧・selfdev status・budget を呼ばず、通常モードでは全体自律運転 API を
  呼ばない (旧来 API の scope 適用後も起動時に 403 `ACTING_REQUIRED` を出さない)。対応付け済み User Activity の読み込みと自動選択 (無ければ権限エラー表示)、ヘッダの通常/特権状態と切替、
  「特権モードを開始」(実効権限に `PRIVILEGED_MODE` があるときだけ表示)、PC/スマホ共通の常設警告バナーと「特権モードを終了」、
  期限切れの自動終了、切替時の再取得と `safeRouteOnContextChange` による詳細画面からの退避。画面の作り直し (`contextEpoch`) は
  特権の開始・終了 API と状態反映が終わってから行い、`refreshCount` もここでは進めない。終了直後に失効済みトークンや
  範囲外の旧詳細 (例: 特権中に見ていた Kivra Root) で旧画面が読み直して 403 になる競合を避ける。
- `HierarchyScreens.kt` / `HierarchyGrant.kt`: Activity の閲覧は全 Activity に許すため、通常モードでも Permissions タブで親 Activity を取得して表示する。
  特権モード + `ASSIGNEE_MANAGE` のときだけ USER Activity の Permissions タブに「認証ユーザーの対応付け」節を出す。
  追加は担当に紐付く候補一覧、Keycloak 検索 (`GET .../keycloak-users?query=`) の候補、および手動 sub 入力から選ぶ。
  一覧は `memberRef`、Keycloak 検索は `sub` / 表示名 / username だけを扱い、owner key は出さない。- `ActivityTreeSidebar.kt` / `HierarchyScreens.kt`: 操作コンテキストごとに Activity Tree を読み直す。`#/activities` の Root は
  一覧の最上位 (通常モードでは選択中 User Activity) とし、同じ Activity 詳細を開く。最上位 Activity の作成は特権モードのみ表示。
  詳細の作成・送信・改変・Run 開始は一覧が空でも操作できる (`LoadedList` の `header`)。Task 詳細に Modifications タブを追加。
  改変詳細はサーバ解決の承認者を使い、状態に合う操作だけを出す。
- `PlanNewScreen.kt`: 通常モードで作成する Activity を選択中 User Activity に固定し、未選択時の表示と送信値を一致させる。
- `PlansScreen.kt` / `PlanDetailScreen.kt` / `PlanInvitationScreen.kt`: 既存の `actingMatches` で通常モードの主体一致を出し分け、
  特権中は管理操作として許可する。Plans 一覧は参加前の PENDING 招待も招待一覧から補って表示し、Invitations タブから取消できる。
  招待待ち行と招待応答画面は `planName` があれば Plan 名を表示する。

## 4. テスト

- `kivra-app` `OperationContextTest`:
  - 通常モードは対応付け済み ACTIVE な USER Activity だけを許し、ヘッダ無し・未対応付け・非 USER は fail-closed。
  - 特権付与は principal 束縛・ハッシュ保存のみ・期限切れ・終了・全失効で無効。PRIVILEGED_MODE が無い利用者は使えない。
  - 通常スコープは選択中 User Activity の subtree のみ。ADMIN / Root でも配下外は 403。
  - ルート: 通常作成・配下一覧・範囲外 403、特権開始/利用/終了、特権による範囲外作成、監査の actor/mode/acting/target 分離。
  - 承認: 通常モードで境界の自己改変を範囲外の親を名乗って承認できない (403)、範囲内の親は可、特権は上書き可。
    特権開始は SHADOW でも実効権限 `PRIVILEGED_MODE` で判定される。
  - Plan: 通常モードの作成主体一致・参加 Plan 制限・招待先の配下制限、特権による別主体 Plan の作成/閲覧/招待。
    招待 JSON の `planName` 最小メタデータ、招待対象者・参加者以外の単体取得拒否。
  - 対応付け管理: `GET .../members` が `memberRef` のみを返し owner key を返さないこと、`DELETE .../members/{memberRef}` での解除、
    `ASSIGNEE_MANAGE` の無い利用者・通常モードの拒否。Keycloak 検索は `sub` / 表示名 / username のみを返し、
    owner key・email を返さないこと、sub 追加が owner key を作ること、未設定は 503、rate limit。
  - Project scope: 通常モードの Project 集合が `Activity.projectId` と Plan 由来 Project の `parentActivityId` の和になること。
- `kivra-app` `ProjectRoutesTest` / `LegacyOperationScopeTest`: 旧来 API (`/api/projects`、`/api/plan-projects`、`/api/tasks`、
  `/api/runs`、`/api/admin/runs`、`/api/selfdev/status`) の通常モード一覧絞り込み・直接参照 403・全対象操作拒否、特権互換。
- `kivra-app` `LegacySelfDevScopeTest`: `/api/selfdev/*` と Project 配下の selfdev 系 API (`tasks` / `runs` / `memory` /
  `assignees` / 自律運転) の通常モード一覧絞り込み・範囲外 403・全体操作拒否。
- `kivra-app` `LegacyOperationScopeTest` / `RunExecutionRoutesTest`: Project 配下の承認依頼 (`/api/projects/{id}/requests`)、
  Run の操作履歴 (`/api/runs/{id}/operations`)、実行詳細 (`/api/admin/runs/{id}/execution*`) も通常モードで範囲外を 403 にする。
- `kivra-app` `OperationContextTest`: Plan の Revision 追加と apply が範囲外の親 Activity / 親 Project を通常モードで拒否し、
  特権で作られた範囲外定義も通常モードで適用できないこと (Project 未生成)。
- `kivra-app` `RolesCoverageArchitectureTest`: 新ルートの権限表と認証入口の固定リストを更新。
- `kivra-app` `MigrationChainTest`: V87〜V92 を追加。V92 は既存 Root の共有・`parent_activity_id` の backfill・
  無い project Activity の補完・fresh DB での no-op を確認する。
- `kivra-compose-ui` `OperationContextUiTest`: 候補が対応付け済み User Activity だけ、特権開始権限 (SHADOW を含む)、
  通常/特権/主体なしの表示、特権の `actingMatches`、詳細画面からの安全な退避。
- `kivra-compose-ui` `ActivityTreeRulesTest` / `PlanRulesTest`: 部分木一覧の最上位 Root 選択、一覧に未掲載の PENDING 招待の補完。
- 既存の Hierarchy / Plan / Comms / Budget / Run ルートテストは権限 OFF の LEGACY 経路で従来どおり通る。

## 5. 残る既知の点

- Keycloak 検索は `view-users` (Keycloak 26.8.2 以降は default client scope `kc-admin-api` も) を持つ service-account
  client の設定が必要 (`KIVRA_KEYCLOAK_ADMIN_*`)。未設定でも起動・他機能には影響せず、検索 API だけ 503 になる。
- 通常モードの Plan 招待待ち一覧は `planName` がある場合のみ Plan 名を表示する。`planName` の無い古い応答は Plan ID と招待 ID の表示になる。
- 旧来 API の Project scope は上記の Project 集合で判定する。既存 Project は V92 で Root 直下へ移行し、通常モードでも
  共有 Project として見える。Activity 木の通常モード一覧は選択中 User Activity の部分木のままであり、Root 直下の
  project Activity は兄弟として出ない (Project ページは Project 一覧・既存の Activity 導線から開く)。
  通常モードでは全体状態の自律運転 API・画面は隠す (特権中だけ取得する)。
- 通常モードの権限は、認証ユーザーのロール権限 (`PermissionGuard`) と選択中 User Activity の配下スコープの組み合わせで判定する。
  User Activity ごとに独立した権限表を持つわけではない。Activity の閲覧だけは部分木スコープを適用せず全 Activity を読める
  (2026-12-29)。Hierarchy の Domain/Scoped Bind と自己改変・承認規則は既存どおり適用される。
- Plan の Project 側 (`/api/plan-projects/{id}`) は Plan 参加者判定の対象外で、通常モードでは選択中 User Activity の Project 集合
  (Parent Activity が部分木内か、Activity.projectId が一致するか) で scope を判定する。Plan 本体の操作・閲覧は上記の主体一致・
  参加範囲で制限する。
- 特権トークンはメモリのみに保持し、ブラウザ再読み込みでは通常モードに戻る (サーバ側の付与は期限または終了まで残るが、トークンは
  失われる)。ログアウトではサーバ側でも全失効する。
