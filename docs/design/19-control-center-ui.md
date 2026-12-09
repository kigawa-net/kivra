# 19. Control Center UI (Activity Tree 中心の修正版)

- 対応: ユーザー提案「Kivra UI設計」(2026-12-08) の修正版
- 状態: ドラフト (docs/design/16-site-structure.md 改訂2 + docs/design/18-activity-order-task-hierarchy.md 実装中を前提)
- 日付: 2026-12-08

本書は提案書のコンセプト (Activity Graph 中心・チャットを主軸にしない・権限/承認の可視化) を維持し、
技術・API・ナビゲーションの記述を現行実装に合わせて修正する。

## 1. 修正一覧 (提案書 → 本書)

| 提案書の記述 | 修正 |
|---|---|
| UI Framework React / TypeScript | **Compose Multiplatform (Wasm)** (`kivra-compose-ui` + `kivra-web`)。React への置き換えはしない |
| UI Components shadcn/ui / Radix, Styling Tailwind | **Material3** (`KivraTheme`)。Tailwind/shadcn は使わない |
| Activity Graph React Flow, 自動配置 ELK.js | Compose Canvas で自前描画。React Flow / ELK.js は使わない (Wasm・CSP の制約 §5) |
| 状態管理 Zustand, APIキャッシュ TanStack Query | `remember` + `LaunchedEffect` + `ApiClient` (現行)。新規ライブラリは足さない |
| リアルタイム WebSocket / SSE | 現行はポーリング (`ApiClient` + 1秒 tick + `shouldAutoRefresh`)。SSE/WS は後続 |
| ログ xterm.js, エディタ Monaco | 未導入。必要になれば Compose `Text` + 選択 (`SelectableText`) で代替し、JS ライブラリは CSP 審査後に判断 |
| テーブル TanStack Table | Material3 + 自前 (`ProjectSummaryRules` 等の純粋関数 + screens) |
| 「バックエンドには接続していない」 | **誤り**。Hierarchy API は実装済み (§2)。未接続なのは Activity Tree の UI だけ |
| ダークテーマ `#101216` 等の CSS パレット | Material3 `colorScheme` に写像する。Canvas 描画のためブラウザ CSS 変数は使えない (§5) |
| ナビ 10項目 (Overview/Activities/Orders/.../Resources) | 現行は docs/design/16 §2 のプロジェクト中心 (Home/Projects/Dashboard/Tasks/Goals/Orders/Approvals/Memory/Assignees/Budget + 全体の Budget/Autopilot)。本書 §3 で対応付け |

## 2. 使えるバックエンド (実装済み・要認証)

`KIVRA_AUTH_MODE` 設定時のみ登録。読み取り READ、作成 ORDER_MANAGE。ID はサーバ採番 UUID。

| 機能 | API |
|---|---|
| Activity 一覧・作成・取得 | `GET /api/hierarchy/activities?parentId=`、`POST /api/hierarchy/activities`、`GET /api/hierarchy/activities/{id}` |
| Order 一覧・作成・取得 | `GET /api/hierarchy/orders?activityId=`、`POST /api/hierarchy/orders`、`GET /api/hierarchy/orders/{id}` |
| Task 一覧・作成・取得 | `GET /api/hierarchy/tasks?orderId=`、`POST /api/hierarchy/tasks`、`GET /api/hierarchy/tasks/{id}` |
| Message 送信・一覧 | `POST /api/hierarchy/messages`、`GET /api/hierarchy/messages?recipientKind=&recipientId=` / `?conversationId=` |
| Modification 要求・決定・適用 | `POST /api/hierarchy/modifications`、`GET .../{id}`、`POST .../{id}/decide`、`POST .../{id}/apply` |
| MCP (AI 向け) | `kivra_hierarchy_activity_get/order_get/task_get`、`..._create`、`message_send/message_list`、`modification_request/modification_decide` |

制約 (docs/design/18 §暫定):

- Activity/Order status は暫定値。Task に revision なし。子一覧・更新・削除の tool/route は未提供。
- `domain_binds` / `scoped_binds` / `exec_perms` は JSON (`resource/actions/constraints`、最大 50件)。
- テキスト (名称・説明・本文) は `KIVRA_MCP_HIERARCHY_TEXT_ENABLED` 時のみ運用者に返却。
- Poller は noop のみ (`KIVRA_HIERARCHY_POLL_ENABLED`)。振る舞い本体は未配線。

## 3. ナビゲーション対応付け (提案書 §2 → 現行16 + 本書の追加)

提案書の「Workspace/Activity Tree/Orders/Tasks/Messages/Approvals/Permissions/Runs/Audit/Resources」を、
現行のプロジェクト中心構造を壊さずに載せる。

| 提案書 | 現行 (16) | 方針 |
|---|---|---|
| Overview | Home (`#/`) + Dashboard (`#/projects/<id>/dashboard`) | Home を全体サマリのまま残す。Activity 横断の稼働は Dashboard に足す |
| Activities | なし | **追加**: `#/activities` (全体の Activity Tree) + `#/projects/<id>/activities...` は付けない (Hierarchy API に projectId が無いため。Project との紐付けは後続の要確認) |
| Orders | Order (`#/projects/<id>/orders`) = 継続ループの order | Hierarchy Order と名前衝突あり。要確認: 現行 order と hierarchy order の統合か別立てか。本書では別立て (hierarchy は `#/activities/...` 配下) |
| Tasks | Task = Run 一覧 (`#/projects/<id>/tasks`) | 同上。hierarchy task は `#/activities/...` 配下 |
| Messages | なし | **追加**: Activity/Order 詳細のタブ + `#/activities/<aid>/messages`。API は `recipientKind+recipientId` / `conversationId` |
| Approvals | 承認 (`stop-requests`) | Modification 承認 (`decide`/`apply`) を別キューで追加。既存の停止要求承認と混ぜない |
| Permissions | なし (担当 Assignees のみ) | **追加**: Activity/Order 詳細の Perms タブ。DomainBind / ScopedBind の表示 + `revokeDetailed` 影響範囲 |
| Runs | Run 詳細 | hierarchy `TaskRun` / `Artifact` の route は未提供。提供後に Task 詳細へ |
| Audit | Dashboard activity + `docs/dashboard-audit.md` | 流用。新規 API なし |
| Resources | 予算 (全体/配下) | 流用。新規 API なし |

URL 追加案 (hash、16 §3 の流儀):

- `#/activities` (全体の Tree)
- `#/activities/<activityId>` (Activity 詳細: Children/Orders/Messages/Perms/History タブ)
- `#/activities/<aid>/orders/<oid>` (Order 詳細: 子Order/Task/Message/Bind/改変履歴)
- `#/activities/<aid>/orders/<oid>/tasks/<tid>` (Task 詳細: 子Task/ExecPerm/Run/ログ/成果物)

`Route.kt` / `Navigation.kt` に追加し、`resolveLegacy`・`breadcrumbs`・`sidebarSections` は 16 の規則に従う。
詳細 URL は projectId を持たない (hierarchy に projectId が無いため)。

## 4. 画面別の修正

### 4.1 メイン (Control Center)

- 3ペイン (左: Tree / 中央: 選択エンティティ / 右: Inspector) を目標とするが、現行は 2ペイン
  (`PermanentDrawerSheet` 200.dp + 本文)。右 Inspector は後続で追加し、狭い画面では出さない (16 §5 のドロワー化の方針を継続)。
- 中央のタブ (Overview/Orders/Messages/Perms 等) は `FilterChip`/`TabRow` で実装 (現行 `ProjectLinks` と同じ部品)。
- 数値 (Orders 12 / Running 4 等) は固定デモ値を置かない。`dashboard` / hierarchy 一覧から数える。読めない項目は「取得できません」(16 §6 と同じ)。

### 4.2 Activity Graph

- React Flow / ELK.js は使わない。Compose `Canvas` + 手動配置 (Tree は深さ×順序の整列配置) から始める。
- 表示モード (Hierarchy/Messages/Permissions/Execution/Budget) は Graph の重ね合わせではなく **フィルタ** として実装:
  Hierarchy=親子、Messages=通信経路 (messages API)、Permissions=継承経路 (bindings)、Execution=ACTIVE のみ、Budget=dashboard の spend。
- 8 Activities 等の固定値は置かない。一覧 API (`activities.all()` / `childrenOf`) から作る。

### 4.3 Message 画面

- Slack 型の会話 UI は Compose `LazyColumn` で実装。送信主体 (Activity/Order/Task) を明示し、送信可否はサーバの送信権限 (§6.2 `resolveMessageRelation`) に従う。UI 側で勝手に許可しない。
- `conversationId` / `recipientKind+recipientId` の 50件上限をページング表示する。

### 4.4 権限エディタ

- DomainBind / ScopedBind の表は `covers` 判定 (同一 resource + actions 部分集合 + 制約 ⊆) を表示するだけ。割当は `grant` (範囲検証あり) のみ。
- 親から未割当の権限はチェックボックス無効化 + 付与元・制約・失効影響 (`revokeDetailed` の件数) を表示。失効は Control Plane の安全動作であり自己改変承認は要さない (18 §権限割り当て管理)。

### 4.5 承認画面

- Modification (`request/decide/apply`) 専用キュー。`concurrency: 2 → 4` のような diff は閉じたパス集合 (Activity: name/description/status、Order: title/description/status) のみ。Task 対象・CREATE_CHILD/DELETE・未知パスは拒否 (18 §外部公開)。
- 承認者はサーバ解決 (`resolveRequestApprover`)。UI は承認可能なものだけ出すが、最終判定はサーバ (`decide` は承認者本人のみ)。

## 5. 制約 (Compose Wasm 版の継承)

- 配信: `GET /ui/compose` (`kivra-web` が `kivra-compose-ui` の Wasm 成果物を同梱)。`/ui`・`/` は 302。CSP は `default-src 'none'; script-src 'self'; ...` + `nosniff`/`no-referrer`/`no-store`。インライン style・外部 CDN は不可。
- 認証: 画面自体に秘密なし (`/ui/compose` は認証なし)。呼ぶ `/api/*` は Task API と同じ認証 (本番 oidc-jwt)。`KIVRA_AUTH_MODE` 未設定なら UI ルートごと 404。
- フォント: Canvas 描画のため同梱 Noto Sans JP (`KivraTheme`) を `preload` してから描く。システムフォント依存の CSS 指定はしない。
- 色: 提案書 §9 のパレットは Material3 に写像する (例: Root #64748b / User #2563eb / AI #818cf8 / System #d97706 / Order #0d9488 / Task #a8556f を `colorScheme` の seed・`tertiary` 等に割当)。CSS 変数として持たない。
- ハッシュルーティング (`#/activities/...`) で履歴同期。`documentTitleOf`・`breadcrumbs` に追加。

## 6. 後続 (本書では決めない)

1. 現行 order/task (project 紐付き) と hierarchy order/task (project 紐なし) の統合可否。統合するなら Hierarchy API に projectId 追加 + V69 以降の migration が要る。
2. Activity Tree の永続 Polling / reactive 駆動 (`OperationController` ハンドラ未配線)。
3. Graph 自動配置の改善 (ELK 相当を自前でやるかは利用状況で判断)。
4. SSE/WS への切替 (現行ポーリングの負荷を見て)。

## 7. UI 実装状況 (wt/control-center-ui)

- 済み: Activity 一覧・詳細 (Children/Orders タブ)、Order 詳細 (Tasks タブ)、Task 詳細、Message 一覧・送信 (3 詳細共通)、
  Perms 注記 (Activity 詳細)、改変の申請・照会・承認・却下・適用 (Activity/Order 詳細)、
  Activity/Order/Task の作成フォーム (binds・子指定・execPerms は送らない)、
  Activity Graph (Canvas 自前描画。列=深さ・行=順序、箱選択で詳細へ。モードは構成/実行中)。
- 制約の反映: 改変キュー一覧の API は無いため、要求 id の照会方式。binds の一覧・取得 API は無いため、Perms は注記表示のみ。
  子 Order/子 Task の作成 API は無いため、作成フォームはトップレベルのみ。
  Graph の Messages/Permissions/Budget モードは未着手 (Message 通信路は N+1 照会、Perms 一覧 API・予算 API が無いため)。

## 8. 実サーバでの確認 (2026-12-09, wt/control-center-ui)

- worktree に主 checkout の hierarchy バックエンド (core/hierarchy、app の stores/routes/mcp、V68/V69) を取り込んで
  `:kivra-app:installDist` し、`scripts/compose-ui-crawl` の手順 (§A) で実サーバ検証した。作業 DIR は分離 (`/tmp/opencode/kivra-local-wt`)。
- activities 巡回 (自作 `crawl-activities.mjs`): `#/activities`・Activity 詳細 (親子)・Order 詳細・Task 詳細・不正 id の 6 画面で
  `pageErrors=0`、`apiFailures=0`。唯一の console エラーは favicon 404 (既知ノイズ)。
- 書き込みフロー (API): Activity/Order/Task/Message の作成、改変の申請→照会→承認→適用→履歴を通した。
  Order の title が変わり revision が 0→1 になること、履歴に REQUESTED→APPROVED→APPLIED が残ることを確認。
  承認者不一致は 403 (`not_approver`)、Task→Activity の送信は 400 (`message_not_permitted`, fail-closed)。
  照会の id 抽出は JSON パースで行うこと (`sed` の greedy マッチでは末尾の nested id を拾う)。
- 既存画面の回帰巡回 (`crawl.mjs` 全画面): 新規失敗なし。`proj-dashboard` の `/api/.../chat` 404×2 は
  チャットセッション未作成の正常応答 (シード対象外) で、本差分の範囲外。
- 権限の出し分けは UX のみ (`CallerPermissions`、ORDER_MANAGE 相当)。最終判定はサーバー。
