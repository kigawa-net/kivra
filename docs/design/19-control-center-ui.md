# 19. Control Center UI (Activity Tree 中心の修正版)

- 対応: ユーザー提案「Kivra UI設計」(2026-12-08) の修正版
- 状態: **確定 UI 仕様を反映して Compose Multiplatform (Wasm) に実装済み (2026-12-25)**
- 日付: 2026-12-25 (初版 2026-12-08)
- 画面の遷移は [21-screen-transitions.md](21-screen-transitions.md) にまとめた。
- サイト構成（URL・ナビゲーション・退役した画面の扱い）の正は [16-site-structure.md](16-site-structure.md) 改訂 3。

本書は提案書のコンセプト (Activity Graph 中心・チャットを主軸にしない・権限/承認の可視化) を維持し、
技術・API・ナビゲーションの記述を現行実装に合わせて修正する。

## 1. 修正一覧 (提案書 → 本書)

| 提案書の記述 | 修正 |
|---|---|
| UI Framework React / TypeScript | **Compose Multiplatform (Wasm)** (`kivra-compose-ui` + `kivra-web`)。React への置き換えはしない |
| UI Components shadcn/ui / Radix, Styling Tailwind | **Material3** (`KivraTheme`)。Tailwind/shadcn は使わない |
| Activity Graph React Flow, 自動配置 ELK.js | Compose Canvas で自前描画。React Flow / ELK.js は使わない (Wasm・CSP の制約 §5) |
| 状態管理 Zustand, APIキャッシュ TanStack Query | `remember` + `LaunchedEffect` + `ApiClient` (現行)。新規ライブラリは足さない |
| リアルタイム WebSocket / SSE | Hierarchy の変更通知は **SSE** (`GET /api/hierarchy/events`、2026-12-25) を実装。UI は `EventSource` で受けて即時再読み込みし、従来の 30 秒ポーリング (`shouldAutoRefresh`) は予備として残す。WebSocket は未導入 |
| ログ xterm.js, エディタ Monaco | 未導入。必要になれば Compose `Text` + 選択 (`SelectableText`) で代替し、JS ライブラリは CSP 審査後に判断 |
| テーブル TanStack Table | Material3 + 自前 (`ProjectSummaryRules` 等の純粋関数 + screens) |
| 「バックエンドには接続していない」 | **誤り**。Hierarchy API は実装済み (§2)。Activity Tree の UI も `ActivityTreeSidebar` で接続済み |
| ダークテーマ `#101216` 等の CSS パレット | Material3 の `lightColorScheme` / `darkColorScheme` に写像し、ブラウザの `prefers-color-scheme` に追従する (2026-12-25)。Canvas 描画のため CSS 変数は使わない (§5) |
| ナビ 10項目 (Overview/Activities/Orders/.../Resources) | トップレベルは Activities (Root Operation) と Plans の2つのみ (2026-12-25 確定 UI 仕様)。Plan 以外はすべて Activity コンテキスト配下 (§3.0) |

## 2. 使えるバックエンド (実装済み・要認証)

`KIVRA_AUTH_MODE` 設定時のみ登録。読み取り READ、作成 ORDER_MANAGE。ID はサーバ採番 UUID。

| 機能 | API |
|---|---|
| Activity 一覧・作成・取得 | `GET /api/hierarchy/activities?parentId=`、`POST /api/hierarchy/activities`、`GET /api/hierarchy/activities/{id}` |
| Order 一覧・作成・取得 | `GET /api/hierarchy/orders?activityId=`、`POST /api/hierarchy/orders`、`GET /api/hierarchy/orders/{id}` |
| Task 一覧・作成・取得 | `GET /api/hierarchy/tasks?orderId=`、`POST /api/hierarchy/tasks`、`GET /api/hierarchy/tasks/{id}` |
| 子一覧 | `GET /api/hierarchy/activities/{id}/children`、`GET /api/hierarchy/orders/{id}/children`、`GET /api/hierarchy/tasks/{id}/children` |
| Message 送信・一覧・受領 | `POST /api/hierarchy/messages`、`GET /api/hierarchy/messages?recipientKind=&recipientId=` / `?conversationId=`、`POST /api/hierarchy/messages/{id}/acknowledge` |
| Modification 要求・決定・適用 | `POST /api/hierarchy/modifications`、`GET /api/hierarchy/modifications?targetKind=&targetId=`、`GET .../{id}`、`GET .../{id}/revisions`、`POST .../{id}/decide`、`POST .../{id}/apply` |
| 割当記録・失効 | `GET /api/hierarchy/{activities|orders|tasks}/{id}/bindings` (既定は対象への割当、`?role=granter` でその対象からの委譲先)、`GET /api/hierarchy/bindings/impact` (失効影響のプレビュー、READ・変更なし)、`DELETE /api/hierarchy/bindings` |
| 依存関係 | `GET|POST|DELETE /api/hierarchy/orders/{id}/dependencies`、`GET|POST|DELETE /api/hierarchy/tasks/{id}/dependencies` |
| 実行・成果物 | `GET|POST /api/hierarchy/tasks/{id}/runs`、`POST /api/hierarchy/runs/{id}/stop` (停止要求)、`POST /api/hierarchy/runs/{id}/finish`、`GET|POST /api/hierarchy/runs/{id}/artifacts` |
| 変更通知 (SSE) | `GET /api/hierarchy/events` (READ。接続直後に `event: ready`、書き込みのたびに `event: refresh`、無通信時は heartbeat コメント)。内容は送らず UI が既存 GET で読み直す | 2026-12-25 |
| Operation 更新 | `PATCH /api/hierarchy/activities/{id}/operation` |
| 予算・消費 | `GET|POST /api/hierarchy/activities/{id}/budgets`、割当・予約・精算・コスト (`.../costs`)、`GET /api/hierarchy/orders|tasks/{id}/costs` (Order/Task の消費集計、2026-12-23)。UI は Order / Task 詳細の Costs タブ (通貨別合計と明細、2026-12-25)。上限は Activity のみのまま |
| MCP (AI 向け) | `kivra_hierarchy_*` (Activity/Order/Task の get/create/update/delete、子一覧、Message、Modification、Run、Artifact、Bind、Dependency。一覧は docs/design/18 §外部公開 (MCP)) |

制約 (docs/design/18 §暫定):

- Activity/Order status は暫定値。Task の revision あり (V79)。
- `domain_binds` / `scoped_binds` / `exec_perms` は JSON (`resource/actions/constraints`、最大 50件)。Domain/Scoped は独立 (Scoped ⊆ Domain の制約なし)。
- テキスト (名称・説明・本文) は `KIVRA_MCP_HIERARCHY_TEXT_ENABLED` 時のみ運用者に返却。
- 駆動方式は 2026-12-11 に確定・実装済み (18 参照): 定期 = `HierarchyPoller` (`KIVRA_HIERARCHY_POLL_ENABLED`)、イベント = 到着 push (`HierarchyReactiveTrigger`) + pending pull、手動 = 明示実行口 (`POST /api/hierarchy/activities/{id}/execute`)。既定 controller は noop / manual / reactive-passive + reactive 標準配線 (`ReactiveAcknowledgeOperation`、2027-01-02 確定: 受信 Message の受領記録) で、未登録の kind (polling 等) は fail-closed で拒否する。polling の振る舞い本体は未配線維持で確定 (18 確定表 #9)。業務処理は配線ごとに与える。

## 3. ナビゲーション対応付け (提案書 §2 → 現行16 + 本書の追加)

### 3.0 確定 UI 仕様 (2026-12-25)

- **トップレベルナビゲーションは Activities (Root Operation) と Plans の2つのみ**。Plan 以外の機能画面はすべて
  Activity コンテキスト配下に置く。独立 Dashboard / Inbox / Runs / Project / Budget / Settings は設けず、相当機能を
  Activity 画面へ統合する (認証・アカウントの共通操作は例外)。
- **Activities は 3 ペイン**: 左に Root Operation からの再帰的な Activity Tree (`ActivityTreeSidebar`、
  Root Operation からの深さ付きで並べ、行を選ぶと Activity 詳細を開く。Activities 配下のルートでのみ表示)、
  中央に選択中 Activity の画面、必要時だけ右に詳細パネル (Inspector、1024dp 以上のときだけ)。
  パンくず・Activity 種別 (USER 青 `#2563EB` / AI 紫 `#818CF8` / SYSTEM オレンジ `#D97706`)・状態を表示する。
  Root も通常の Activity と同じ画面構成。`#/activities` の中央は Root Operation の Activity 詳細
  (`rootActivityOf` で決定) にし、Overview に全体の承認待ちキューを出す。従来の全体グラフは
  「全体グラフ」チップで切り替え、Root が無いときは作成画面にする。
- **Activity タブ**: Overview (配下の稼働状況・予算・最近のイベント・関連 Project への導線) /
  Activities (子 Activity) / Orders (Order Tree) /
  Messages / Permissions (Domain と Scoped を独立して表示・割当・付与元/対象リソース/制約/委譲先確認) /
  Budget (上限・消費・子への配分) / Modifications (申請・承認) / Settings。Root 以外の自己改変は親承認、
  親による子改変と混同しない (Modifications の各行に自己改変 / 子からの改変の別と、申請者・承認者・対象を表示)。
  権限のない操作は拒否・無効表示。
  **既存 Project ページの機能は Activity コンテキストへ移行**する: Activity の `projectId` があるとき、
  Overview の「Project」節にダッシュボード・タスク・記憶・履歴・担当・予算・設定・Operation への導線と
  「この Project を再計画 (REPLAN)」を出し、既存 `Route.ProjectPage` の画面と機能はそのまま使う
  (トップレベルに Project 項目は置かない)。再計画は `#/plans/replan/<projectId>` (`Route.PlanReplan`) で
  Plan 作成フォームを REPLAN・対象 Project 選択済みで開く。Project の履歴ページからも開始できる。
- **Order Tree と Task Tree は別々の階層**で表示。Order 詳細は子 Order / 所属 Task / Message / Bind Perm / 改変申請、
  Task 詳細は子 Task / 許可された Message / Exec Perm / Run 履歴、Run 詳細は状態 (CANCELLING を含む) / ログ / 成果物。
  Order / Task に個別予算上限は置かない (上限は Activity のみ)。
- **Plans は独立トップレベル**。一覧・Activity による新規作成・Planner 招待/開始・Plan Workspace
  (Discussion / Proposal / Planners / Decision / History)・途中追加・離脱。計画案で Project の親を指定し、
  決定により Project 作成、作成先 Activity への導線を出す。既存 Project から Replan 可能。
  既存の Task 分割 Planner と混同しない。計画決定の未確定ルールは固定しない。
- **ライト/ダーク、レスポンシブ、共通の操作体系、実データ使用**: テーマは `prefers-color-scheme` に追従
  (`lightColorScheme` / `darkColorScheme`)、狭い画面では Inspector を隠しタブは折り返す。数値は実データから数え、
  固定のサンプル値を置かない。ロード/空/エラー/権限拒否の状態を各画面で扱う。

実装済み (2026-12-25): 左 Activity Tree (`ActivityTreeSidebar` + `activityTreeRows`)、Activity タブ名と
Overview の稼働状況・予算・最近のイベント、Permissions の委譲先表示 (`?role=granter`、応答に `target`)、
Order / Task の木表示 (`hierarchyOrderTreeRows` / `hierarchyTaskTreeRows`)、Run 詳細
(`#/activities/<aid>/orders/<oid>/tasks/<tid>/runs/<rid>`、`HierarchyRunDetailScreen`)、Plans のタブ
(Proposal / Decision / History)、計画案の親 Activity 指定 (`parentActivityId`、V86) と適用後の作成先 Activity への導線、
ダークモード、`#/activities` の Root 詳細化 (確定 UI 仕様) と全体グラフ切替、Activity からの既存 Project ページ導線
(`activityProjectLinks`) と既存 Project からの再計画導線 (`Route.PlanReplan`)、改変の自己改変 / 子改変の区別表示
(`modificationOriginLabel` 等)、Hierarchy / Plan / Project 変更通知の SSE (`GET /api/hierarchy/events` + UI `EventSource`)。
実ブラウザ確認 (2026-12-25): `#/activities` を PC 1280×800 とスマホ 360×800 で開き、既定が Root の
Activity 詳細であること、「全体グラフ」チップで従来の Graph 画面に戻ること、横方向の溢れ 0・ページ例外 0 を確認。

実装済み (2026-12-28、確定設計との画面照合):
- `#/activities` の Root は一覧に親が無い最上位 Activity とする。通常モードの一覧は選択中 User Activity の部分木なので、
  選択中 User Activity 自身が Root として同じ 8 タブの Activity 詳細で開く (全体グラフへはチップで切替)。Root 詳細の Overview に
  サーバが範囲を絞った承認待ちキューを出す。
- 詳細の Activities / Orders / Messages / Modifications、Task の Runs / Tasks / Messages / Modifications では、作成・送信・改変・
  Run 開始の操作を一覧が空でも常に出す (`LoadedList` の `header`)。一覧が空のとき操作が消えて詰まらない。
- 最上位 (parentId = null) の Activity 作成は通常モードの配下スコープ外のため、全体グラフ / Project の Activity 画面では
  特権モード中だけ出す。通常モードでは選択中 User Activity の詳細から子として作成する。
- 計画一覧 (`#/plans`) は、通常モードでまだ参加していない PENDING 招待も `GET /api/invitations?activityId=` から補って
  「招待待ちの計画」行として出し、「招待に応える」を開ける。招待 JSON の `planName` (最小メタデータ) があれば Plan 名を表示し、無ければ Plan ID と招待 ID を表示する (Plan 本体の説明・Definition は読めないまま)。
  Plan 詳細の Invitations タブに招待の取消ボタンを追加した。
- 改変要求詳細はサーバが解決した承認者 (`m.approver`) を表示して送信し、状態に合う操作だけを出す
  (REQUESTED: 承認/却下、APPROVED: 適用、それ以外: 操作なし)。Task 詳細にも Modifications タブを追加した。
- 特権モードを開始ボタンは `/api/selfdev/me` の実効権限に `PRIVILEGED_MODE` が含まれるときだけ出す
  (OFF/SHADOW でも `can()` が常に true になる規則を流用しない)。
- 操作コンテキスト (通常の User Activity / 特権) の切替時は Activity Tree も前の木を残さず読み直す。

実装済み (2027-01-02、操作画面の直感性改善。確定設計・API 認可・ルートは不変):
- 表示文言は `UiIntuitiveRules.kt` に集約し、生コード (USER/ACTIVE/OPEN/PENDING/RUNNING/SUCCEEDED 等) を
  Activity 種別・状態・Order/Task/Run 状態・改変種別/パス・Operation 種別で日本語ラベルにする。ID・Revision は
  主画面から減らし、詳細情報 (Inspector) と各「設定」タブに寄せる。時刻は短い形式 (`shortTimestamp`)。
- パンくずは実体名を表示する (`breadcrumbsWithNames`。名前が読めないときは種別名)。Activity/Order/Task/Run/Plan/
  改変要求の UUID はパンくずに出さない。Workspace タブ名にも実体名を添える (`tabLabelOf(route, entityName)`)。
- ヘッダーは主要操作だけに整理: スマホはメニュー / 戻る / 検索 / 操作主体メニュー / 更新 / 詳細 (コンパクトな
  ボタン)、PC はプロジェクト切替 / 検索 / 承認待ち / 操作主体メニュー / 更新 / 表示メニュー。役割・接続・最終更新と
  サイドバー・詳細情報・状態パネルの開閉は PC の「表示」メニューに格納し、特権モード開始は操作主体メニューに統合
  (特権中は既存の警告バナーで明示)。Inspector は「詳細情報」、Bottom Panel は「状態パネル」と呼ぶ。
- スマホ/タブレットではタブ列 (`WorkspaceTabBar`) を出さず、パンくず + 「戻る」で 1 画面ずつ遷移する。
- 左 Activity Tree は選択中の行を背景で強調し、操作主体の行に「操作中」バッジを付ける。サイドバー上部に
  「操作主体: <名前>」を表示する。
- Activity 概要は重複フィールドを廃止し、「次の操作」(子 Activity 作成 / Order 作成 / 予算確認 / 改変申請) +
  子 Activity・Order のプレビュー + 承認待ち + 予算 + 最近のイベント + Project 導線にする。タブは日本語
  (概要 / 子Activity / Order / メッセージ / 権限 / 予算 / 改変 / 設定)。子 Activity から親へのリンクを出す。
- Order 詳細は 概要 / 子Order / Task / メッセージ / 権限 / 改変 / 依存 / 費用、Task 詳細は 概要 / 子Task / Run /
  メッセージ / 権限 / 改変 / 依存 / 費用。概要に「Task を作成」「子 Order を作成」「Run を開始」などの次の操作、
  Task / Run / 子 Order / 子 Task のプレビュー、親 Order / Activity への名前リンクを置く。Run の停止要求・終了は
  日本語ボタン + 確認ダイアログ、成果物名の検証を出す。
- Plan 詳細は 概要 / 参加者 / 招待 / 議論 / 提案 / 決定 / 履歴 / 適用 の日本語タブ。状態ごとの次工程を
  `planNextStepText` で案内する。確定・適用・取り消し・アーカイブは確認ダイアログを経る。主要な前進操作は塗り
  ボタン、取り消しは赤枠、その他は枠ボタン。参加者・提案者・発言者・操作主体は Activity 名で表示する。
  Plans 一覧は状態フィルタが 1 種類だけなら重複表示しない。
- 権限不足で操作を出せないときは黙って隠さず「表示のみ: 作成・変更には ORDER_MANAGE 権限が必要です。」を添える
  (`writePermissionHint`)。作成・送信・改変・Run 開始の成功時は画面内に短い通知を出す。空一覧は
  `emptyListHint` で次の操作を案内する。
- 回帰確認: `UiIntuitiveRulesTest` / `RouteTest` / `HierarchyRouteTest` / 既存 `jvmTest` 全件、Wasm コンパイル、
  ローカル実サーバ (oidc-jwt + H2) で PC 1280×900・スマホ 390×844・ダークのスクリーンショットと横溢れ 0・
  コンソール例外 0 を確認。

### 3.1 旧トップレベル (2026-12-23 確定、上記に統合)

- **トップレベルは Root Operation (最上位 Activity の Operation とその階層) と独立した Plans のみ**。
- **Plan 以外のすべては Activity 配下**にある: Activity / Order / Task / Run / Message / Perm / Budget / 改変承認、および Project (Activity の `projectId` 鎖) も Activity から辿る。
- **Order / Task / Run は所属 Activity から開く** (`#/activities/<aid>` → `#/activities/<aid>/orders/<oid>` → `#/activities/<aid>/orders/<oid>/tasks/<tid>`)。トップレベルの一覧 (旧 Project の `orders` / `tasks` 画面) は入口にしない。
- Plans は親を持たない独立した計画空間なのでトップレベルのまま (`#/plans`、docs/design/20 §1)。
- Project の既存ページは Activity の `projectId` から開く (`activityProjectLinks`)。Activity 詳細の Overview の「Project」節が入口。

実装済み (2026-12-23): `sidebarSections` は 2 項目 (Root Operation = Activities、ラベル "Root Operation" / 計画) を返し、
`App.kt` のサイドナビからプロジェクト一覧・ホーム・プロジェクトの項目を外した。Activities / Hierarchy Order / Task / 改変の各画面は
いずれも `nav = Activities` なので、Root Operation の項目が選択状態になる。

提案書の「Workspace/Activity Tree/Orders/Tasks/Messages/Approvals/Permissions/Runs/Audit/Resources」を、
現行のプロジェクト中心構造を壊さずに載せる。

| 提案書 | 現行 (16) | 方針 |
|---|---|---|
| Overview | Home (`#/`) + Dashboard (`#/projects/<id>/dashboard`) | Home は全体サマリのまま残す。Activity 横断の稼働は Dashboard の Activity カード (状態別件数 + Activity ページへの入口) に足した |
| Activities | なし | **追加**: `#/activities` (全体の Activity Tree) + `#/projects/<id>/activities` (V70 の `project_id` で絞る。無所属は全体の画面で見る) |
| Orders | Order (`#/projects/<id>/orders`) = 継続ループの order | Hierarchy Order と名前衝突あり。要確認: 現行 order と hierarchy order の統合か別立てか。本書では別立て (hierarchy は `#/activities/...` 配下) |
| Tasks | Task = Run 一覧 (`#/projects/<id>/tasks`) | 同上。hierarchy task は `#/activities/...` 配下 |
| Messages | なし | **追加**: Activity/Order 詳細のタブ + `#/activities/<aid>/messages`。API は `recipientKind+recipientId` / `conversationId` |
| Approvals | 承認 (`stop-requests`) | Modification 承認 (`decide`/`apply`) を別キューで追加。既存の停止要求承認と混ぜない |
| Permissions | なし (担当 Assignees のみ) | **追加**: Activity/Order 詳細の Perms タブ。DomainBind / ScopedBind の表示 + `revokeDetailed` 影響範囲 |
| Runs | Run 詳細 | Task 詳細の Runs タブと Run 詳細 (`#/.../runs/<rid>`) に接続済み (`GET|POST /api/hierarchy/tasks/{id}/runs`、`POST .../runs/{id}/stop` (停止要求)、`POST .../runs/{id}/finish`、`GET|POST .../runs/{id}/artifacts`)。終了の選択肢は状態ごとに変わる (RUNNING: 成功/失敗、CANCELLING: 取消)。ログはバックエンド未配線のため、その旨を表示 |
| Audit | Dashboard activity + `docs/dashboard-audit.md` | 流用。新規 API なし |
| Resources | 予算 (全体/配下) | 流用。新規 API なし |

URL 追加案 (hash、16 §3 の流儀):

- `#/activities` (全体の Tree)
- `#/activities/<activityId>` (Activity 詳細: 概要/子Activity/Order/メッセージ/権限/予算/改変/設定 タブ)
- `#/activities/<aid>/orders/<oid>` (Order 詳細: 概要/子Order/Task/メッセージ/権限/改変/依存/費用)
- `#/activities/<aid>/orders/<oid>/tasks/<tid>` (Task 詳細: 概要/子Task/Run/メッセージ/権限/改変/依存/費用)
- `#/activities/<aid>/orders/<oid>/tasks/<tid>/runs/<rid>` (Run 詳細: 状態 (CANCELLING を含む)・成果物・停止/終了)

`Route.kt` / `Navigation.kt` に追加し、`resolveLegacy`・`breadcrumbs`・`sidebarSections` は 16 の規則に従う。
詳細 URL は projectId を持たない (hierarchy に projectId が無いため)。

## 4. 画面別の修正

### 4.1 メイン (Control Center)

- 3ペイン (左: Tree / 中央: 選択エンティティ / 右: Inspector)。左は `PermanentDrawerSheet` 200.dp。
  右 Inspector (幅 320dp) は 2026-12-25 に追加: ヘッダーの「Inspector を隠す/表示」で開閉し、状態は
  `ShellLayout` として端末に保存 (`encodeShellLayout` / `decodeShellLayout`)。画面幅が
  `INSPECTOR_MIN_WIDTH_DP` (1024dp) 未満のときは開いていても出さない (16 §5 のドロワー化の方針を継続)。
  内容は `inspectorOf(route)` が選択中のルートから作り、エンティティの ID・階層と関連画面への導線を出す
  (一覧・ホーム・不正なリンクでは出さない)。
- Workspace のタブ列 (`WorkspaceTabBar`) とサイドバー開閉を `ShellLayout` に接続 (2026-12-25)。
  タブは開いたルートを最大 8 件まで並べて端末に保存し、選ぶと移動、× で閉じる。`Ctrl/Cmd+B` で
  サイドバー、`Ctrl/Cmd+P` で検索ダイアログ、`Ctrl/Cmd+K` でコマンドパレット (`CommandPaletteDialog` +
  `filterPaletteCommands`: Activities / Plans / 新規 Plan / Messages / 検索 / 各ペイン切替 / 更新)、
  `Ctrl/Cmd+J` で Bottom Panel (`BottomPanel`: 現在のルート・接続・セッション・開いているタブの実状態) を切替。
  開閉状態は `ShellLayout` に保存する。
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
- **見る主体は常にヘッダーの現在の操作主体 (User Activity)** (2026-12-31)。`#/messages` の ID 自由入力と
  ACTIVITY / ORDER / TASK の切替・「最近の Activity から選ぶ」は廃止 (`messageViewerIdOf` / `messageViewerGuidance`)。
  選択中の User Activity が無いとき・特権モードのときは案内を出して空にする。ORDER / TASK 宛の Message は
  各 Activity / Order / Task 詳細の Messages タブ (`HierarchyMessagesSection`) から見る。

### 4.4 権限エディタ

- DomainBind / ScopedBind の表は `covers` 判定 (同一 resource + actions 部分集合 + 制約 ⊆) を表示するだけ。割当は `grant` (範囲検証あり) のみ。
- 親から未割当の権限はチェックボックス無効化 + 付与元・制約・失効影響 (`revokeDetailed` の件数) を表示。失効は Control Plane の安全動作であり自己改変承認は要さない (18 §権限割り当て管理)。
- Permissions タブに割当記録 (`GET /api/hierarchy/{activities|orders|tasks}/{id}/bindings`) の一覧と失効 (`DELETE /api/hierarchy/bindings`) を接続済み。各行に付与元・対象 (target)・割当種別・対象リソース・制約 (`resource:actions [constraints]`) を出し、`?role=granter` でその対象から付与した委譲先も一覧表示する。失効ボタンは ORDER_MANAGE のみ表示し、結果に失効件数と巻き戻し範囲 (`stripped`) を出す。最終判定はサーバー。
- 権限エディタの表示 (2026-12-27): 付与フォームは付与元の保有権限 (割当種別に応じた Domain/Scoped) と要求行ごとの `covers` 判定を表示し、付与元が保持していない行を「親から未割当」として赤字にし付与ボタンを無効化する (取得できないときはサーバー判定に委ねる)。各詳細の Permissions タブは親 (Activity は親 Activity の Scoped、Order は親 Order の Scoped または所属 Activity の Domain+Scoped、Task は所属 Order の Domain) が保持しているが対象が持っていない権限を、無効チェックボックス + 付与元 + 制約付きで表示する。割当記録の各行は `GET /api/hierarchy/bindings/impact` (`RevocationService.preview`、変更なし) で `revokeDetailed` と同じ走査の失効件数・巻き戻し対象・停止対象 Run 件数を表示する。

### 4.5 承認画面

- Modification (`request/decide/apply`) 専用キュー。`concurrency: 2 → 4` のような diff は閉じたパス集合 (Activity: name/description/status、Order/Task: title/description/status) のみ。未知パスは拒否 (18 §外部公開)。
  DELETE (leaf の自己削除、親の承認) と CREATE_CHILD (親種別ごとの固定 JSON、親 ID はサーバー導出。Activity: name/type/operation、Order: title、Task: title/execPerms。子 Task の Exec 付与は Order) も 2026-12-19 に適用可能。UI の newValue 欄に JSON を入れる。
- 承認者はサーバ解決 (`resolveRequestApprover`)。UI は承認可能なものだけ出すが、最終判定はサーバ (`decide` は承認者本人のみ)。
- Activities 画面に承認待ち (REQUESTED) の一覧を出す。一覧 API は対象指定なし (`GET /api/hierarchy/modifications`) でも全件返す。

## 5. 制約 (Compose Wasm 版の継承)

- 配信: `GET /ui/compose` (`kivra-web` が `kivra-compose-ui` の Wasm 成果物を同梱)。`/ui`・`/ui/` は `/ui/compose` へ 302。`/` は公開ランディングページ ([29-landing-page.md](29-landing-page.md))。アプリの CSP は `default-src 'none'; script-src 'self'; ...` + `nosniff`/`no-referrer`/`no-store`。インライン style・外部 CDN は不可。
- 認証: 画面自体に秘密なし (`/ui/compose` は認証なし)。呼ぶ `/api/*` は Task API と同じ認証 (本番 oidc-jwt)。`KIVRA_AUTH_MODE` 未設定なら UI ルートごと 404。
- フォント: Canvas 描画のため同梱 Noto Sans JP (`KivraTheme`) を `preload` してから描く。システムフォント依存の CSS 指定はしない。
- 色: 提案書 §9 のパレットは Material3 に写像する (例: Root #64748b / User #2563eb / AI #818cf8 / System #d97706 / Order #0d9488 / Task #a8556f を `colorScheme` の seed・`tertiary` 等に割当)。CSS 変数として持たない。
- ハッシュルーティング (`#/activities/...`) で履歴同期。`documentTitleOf`・`breadcrumbs` に追加。

## 6. 後続 (本書では決めない)

1. ~~現行 order/task と hierarchy order/task の統合方針~~ → **C: hierarchy 一本化に決定 (2026-12-10)**。
   対応表・段階 (P0〜P4)・受入条件は 18 の「現行 order の hierarchy 一本化」節に記録。P0 (決定記録) 済み。
   P1 (PAUSED・期限延長の語彙確定) は済み。P2 (サイクル→Run) は `CycleTaskRecorder` で記録し、P4c で現行 order ループを退役済み (18 参照。P2 は polling ハンドラ仕様を待たずに別方式で確定した)。
   V70 の `project_id` で `#/projects/<id>/activities` は結線済み。Order/Task は Activity 鎖で project を解決する (自テーブルに列は持たない)。
   一時停止/再開・期限延長は廃止 (P1 決定)。中断は CANCELLED、再開は新規 Order。
2. Activity Tree の永続 Polling / reactive 駆動: **駆動方式は 2026-12-11 に確定・実装済み** (18 参照: 定期=poller tick、イベント=到着 push + pending pull、手動=明示実行口、常駐=なし)。reactive の標準配線は受領記録 (`ReactiveAcknowledgeOperation`) で確定 (2027-01-02)。polling の振る舞い本体は未配線維持で確定 (18 確定表 #9)。業務処理は配線ごとに与える。
3. ~~Graph 自動配置の改善 (ELK 相当を自前でやるかは利用状況で判断)~~
   → 深さ×葉順の tidy 配置 (`layoutActivityTree`、純粋関数+単体試験) に置換済み。ラベル描画は一覧に残す。
4. リアルタイム更新: **Hierarchy 変更通知の SSE を実装済み (2026-12-25)**。
   - 書き込み側: `HierarchyStores.kt` の永続化書き込みが成功すると `HierarchyChangeHub.publish()` を呼ぶ
     (Activity / Order / Task / Run / Artifact / Message / Modification / Binding / Budget / Dependency 等)。
     `PlanStores.kt` (Plan / Planner / Invitation / Revision / PlanMessage / Project / ProjectRevision) も
     同じ通知を出し、Plan / Project の変更も UI へ届く (2026-12-25 追加)。
   - サーバー: `GET /api/hierarchy/events` (`HierarchyEventRoutes.kt`)。認証と READ 権限を確認し、
     接続直後に `event: ready`、変更ごとに `event: refresh` (`{"action":"refresh","seq":N}`)、
     15 秒無通信なら SSE コメントの heartbeat を返す。エンティティ内容は送らない。
   - UI: `BrowserBridge.connectHierarchyEvents` が `EventSource('/api/hierarchy/events')` を張り、
     `refresh` 受信時に `shouldAutoRefresh` と同じ条件 (非表示・送信中・セッション切れでない) で読み直す。
     接続状態は Bottom Panel の「リアルタイム」に表示する。既存の 1 秒 tick + `shouldAutoRefresh`
     (30 秒間隔) のポーリングは接続できない環境向けの予備として残す。
   - **未実装**: WebSocket、複数プロセス間の通知配信 (現状はプロセス内の `SharedFlow`)。
   - 既存 Run 実行の管理者向け SSE (`/api/admin/runs/{runId}/execution/stream`) はそのまま。
   - 実装確認 (2026-12-25): ローカル検証サーバーで `GET /api/hierarchy/events` が 200 `text/event-stream` を返し、
     接続直後の `event: ready`、Order 作成 (ストア書き込み) 後の `event: refresh` を受信することを確認。
     ブラウザでは `window.__kivraHierarchyEvents.readyState === 1`、変更通知後に画面の GET が即時再実行される
     (1.5 秒以内に `/api/hierarchy/activities` の取得が 2 回増える) ことを確認。
   測定手順 (2026-12-11。実施は運用時): UI は 1 秒 tick で `shouldAutoRefresh` が通るときだけ読み直す
   (`App.kt` の定期更新。非表示・送信中・ダイアログ表示中は止まる)。開いたタブごとの `/api/*` 要求数/分を
   reverse proxy の access log で数え、タブ数で割って 1 画面あたりの負荷を出す。SSE 化の判断はその実測で行う。
   現状の間引き (`shouldAutoRefresh`) を変える必要があれば、そのときに仕様化する。

## 7. 実装状況 (Phase 1〜7、2026-12-09〜10)

提案書の Phase 1〜7 を `kivra-compose-ui` に実装した (未コミット、他作業の hierarchy 基盤の上に載る)。
純粋ロジックは commonMain＋単体試験、描画は実サーバ＋headless Chrome で確認済み。

| Phase | 内容 | 主なファイル |
|---|---|---|
| 1 Workspace Shell | Title/Activity/Explorer/Inspector/Bottom/Status、タブ、Identity Selector（V87 で User Activity 選択 + 特権モードへ実体化） | `WorkspaceShellRules.kt`、`App.kt` |
| 2 Entity 管理 | 詳細の Overview タブ、Inspector のエンティティ結線 | `EntityOverviewRules.kt`、`HierarchyScreens.kt` |
| 3 Communication | Messages ワークスペース（`#/messages`、受信/会話/送信、受領） | `MessageRules.kt`、`MessagesScreen.kt`、`Navigation.kt` |
| 4 Governance | 権限マトリクス表示＋失効、改変の差分・Revision 一致・承認キュー強化 | `GovernanceRules.kt` |
| 5 Execution | Run 状態概要・停止要求・終了・成果物名検査（ログ/Terminal/Diff は未配線の旨を表示） | `HierarchyRunRules.kt` |
| 6 Visualization | Message/Permission の強調辺、詳細へ遷移 | `GraphRules.kt` |
| 7 Customization | レイアウト・タブの端末保存/復元、Ctrl+B (サイドバー開閉)・Ctrl+P (検索)・Ctrl+K (コマンドパレット)・Ctrl+J (Bottom Panel)。タブ列は開いたルートを最大 8 件並べ、選ぶ・閉じる (`WorkspaceTabBar`) | `WorkspaceShellRules.kt`（永続化部）、`WorkspaceTabBar.kt`、`CommandPaletteRules.kt`、`CommandPaletteDialog.kt`、`BottomPanel.kt`、`BrowserBridge.kt` |

バックエンドの制約で UI だけではできないもの: 受け入れ条件項目、Run のログ/Terminal/Diff/実行環境、
Canvas ノードの直接操作。
grant 用 POST は接続済み (2026-12-15)。Perms タブの「権限を付与」から、Activity→子 Activity /
Activity→自 Order / Order→子 Order / Order→自 Task の割当種別を選び、対象の現在 Revision で CAS する
(範囲検証はサーバー)。Budget レイヤーは `#/activities` の Budget モードに接続済み。
複数 Workspace の名前管理は範囲外（単一 Workspace の復元のみ）。
`wasmJsBrowserTest` は当該マシンでは karma が Chrome を捕捉できず失敗する（環境要因。jvmTest は緑）。

## 8. 実サーバでの確認 (2026-12-09, wt/control-center-ui)

- worktree に主 checkout の hierarchy バックエンド (core/hierarchy、app の stores/routes/mcp、V73/V74) を取り込んで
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

## 9. モバイル UI 仕様 (スマートフォン対応、2026-12-25 追加)

確定 UI 仕様 (Activities / Plans の 2 トップレベル、Activity コンテキスト中心) を維持したまま、
Compose Multiplatform (Wasm) の画面幅に応じたレイアウトを追加した。判定はすべて画面幅 (dp / CSS px) だけで行い、
縦横回転しても同じルールが再計算される (`ResponsiveRules.kt`)。

### 9.1 幅別のペイン構成

| 幅 | レイアウト | 左ナビ (Top-level + Activity Tree) | Inspector | 対象端末の例 |
|---|---|---|---|---|
| 0〜599 | **1 ペイン** (`SINGLE`) | 常設せず、ヘッダーの「メニュー」で**全画面の選択画面**を開く | **シート** (全画面の詳細オーバーレイ) | 320〜480 CSS px のスマートフォン (360×800 / 390×844 など) |
| 600〜1023 | **2 ペイン** (`TWO`) | 常設ドロワー (既存 200dp) | シート | タブレット (768 など) |
| 1024〜 | **3 ペイン** (`THREE`) | 常設ドロワー | 常設ペイン (既存 320dp、開閉設定に従う) | PC (従来どおり) |

- 境界は `TABLET_MIN_WIDTH_DP = 600f` / `DESKTOP_MIN_WIDTH_DP = 1024f` (既存の Inspector 境界を維持)。
- 1 ペインでは `ShellLayout` の `explorerVisible` に関係なく常設サイドバーを出さない。2/3 ペインでは従来どおり
  開閉設定 (端末保存) に従う。
- Inspector は 3 ペインのときだけ常設し、1/2 ペインではヘッダーの「Inspector」から全画面シートで開く
  (選択中のルートから `inspectorOf` が作る内容と同じ。リンクを選ぶとシートを閉じて遷移)。
- トップレベルはスマホでも **Activities (Root Operation) と Plans の 2 つのみ**。全画面ナビは
  常設ドロワーと同じ `SidebarNavContent` を使い、Activity コンテキストでは Activity Tree も出す。

### 9.2 モバイルでの操作・表現

- **ヘッダー**: 1 ペインでは「メニュー」「戻る (親がある画面のみ)」を追加し、他の操作 (プロジェクト切替・検索・
  操作主体・更新・Bottom 等) は `FlowRow` で折り返す。2/3 ペインの操作は従来のまま (PC レイアウトを壊さない)。
- **戻る・パンくず**: パンくずは既存どおり `FlowRow` で折り返す。「戻る」はブラウザ履歴ではなく
  `parentRouteOf(route)` (`ResponsiveRules.kt`) で親ルートへ遷移する (Order→Activity、Task→Order、Run→Task、
  Activity→Root Operation 一覧、Plan→Plans、Project ページ→ダッシュボード等)。ブラウザ戻る/進む・直接 URL・
  ハッシュルーティングは従来どおり (`addHashChangeListener` / `toHash` / `parseRoute`) 維持する。
- **タブ**: Activity 8 タブ、Order/Task タブ、Plan Workspace 8 タブは既存の `FlowRow` + `FilterChip` で折り返す
  (横スクロールにしない)。狭い幅でも画面外に欠けない。
- **フォーム・表・ログ**: 入力欄は `fillMaxWidth` の縦積み。`DetailRow` は内容幅 360dp 未満で
  ラベルと値を縦積みにする (`detailRowStacks`)。一覧はカード/縦積みで、長い ID・長文は折り返す。
  Bottom Panel は `heightIn(max = 200.dp)` の領域内だけで縦スクロールする。
- **ダイアログ**: 検索・コマンドパレットは `fillMaxWidth().widthIn(max = 480.dp)` にして 320px 幅でも収める。
- **タッチ・キーボード**: ナビ項目と Activity Tree の行は最小高さ 48dp (`TOUCH_TARGET_MIN_DP`)、
  ヘッダーの主要モバイルボタンも 48dp。本文領域に `imePadding()` を付け、ソフトキーボード表示時の
  入力欄の見切れを抑える。ライト/ダークは `prefers-color-scheme` 追従のまま。
- **状態**: ローディング/空/エラー/権限拒否は既存の `Loaded*` / `CallerPermissions` をそのまま使い、
  実データ/API のみで表示する (サンプル値なし)。ナビ/Inspector の開閉は画面遷移で閉じる。

### 9.3 純粋ルールとテスト

`kivra-compose-ui/src/commonMain/.../ResponsiveRules.kt` に幅判定・ペイン表示判定・詳細行の縦積み・
親ルートを置き、`ResponsiveRulesTest.kt` で 320/360/375/390/414/480/599/600/768/820/1023/1024/1280/1440/
1920 の境界、1/2/3 ペイン、常設サイドバー/Inspector の表示、親ルートを回帰テストする。
Wasm ビルド (`:kivra-compose-ui:compileKotlinWasmJs`) と UI jvmTest を実行する。

### 9.4 実ブラウザ確認 (2026-12-25)

ローカル検証サーバー (`scripts/compose-ui-crawl/run-local-server.sh`、空の H2 DB に API で Activity / Order / Task / Run / Plan を
実データとして作成) と headless Chrome (puppeteer-core) で、360×800・390×844・1280×800 の各ビューポートに対して
`#/activities`・Activity 詳細・Order 詳細・Task 詳細・`#/plans`・Plan 詳細・`#/plans/new` の 21 画面を確認した。

- 全 21 画面でページ例外 0、横方向の溢れ (`documentElement.scrollWidth > clientWidth` / Canvas のはみ出し) 0。
- スマートフォン (360/390) は常設サイドバーと Inspector が出ず、ヘッダーは FlowRow で折り返し、
  8 タブは折り返して表示。PC (1280) は左 200dp・本文・右 Inspector の 3 ペインを維持。
- ローカル検証サーバー固有の `/api/selfdev/me`・`/api/selfdev/stop-requests` の 404/接続失敗は既知のノイズで、
  Hierarchy / Plan の API 失敗は 0 だった。
- **操作と回転の追加確認 (2026-12-25)**:
  - 360×800 でヘッダー「メニュー」→全画面ナビ→「計画」で `#/plans` へ遷移し、全画面ナビが閉じることを確認。
  - 同ナビの Activity Tree 行から `#/activities/<aid>` へ遷移し、ナビが閉じることを確認。
  - Activity 詳細の「Inspector」でシートが開き、閉じる操作で元画面に戻ることを確認。
  - Order 詳細の「戻る」で `#/activities/<aid>`、Task 詳細の「戻る」で `#/activities/<aid>/orders/<oid>` へ遷移することを確認。
  - 320×568・480×800・横向き 844×390、および 390×844 ↔ 844×390 のビューポート変更で、すべて横方向の溢れ 0・ページ例外 0 を確認。
- ソフトキーボード表示の実機確認と実機タッチの感覚確認は未実施 (`imePadding()` の実装のみ)。

### 9.3 操作主体 (User Activity) と特権モード (V87, 2026-12-27)

- **既定は通常モード**。ヘッダに「通常モード / 特権モード」の状態と、対応付け済み User Activity だけを候補にした「操作:」切替を出す。
  認証ユーザー自身 (Operator) は候補にしない。候補が空なら「操作できる User Activity がありません」を表示し、操作はサーバ側で
  403 になる (UI だけで権限を作らない)。
- 通常モードは選択した User Activity の配下だけを扱う。切替時は全画面を読み直し (`refreshCount`)、詳細画面は
  `safeRouteOnContextChange` で安全な Activities 一覧へ移す。活動一覧・計画一覧はその場で新しい主体の内容だけを表示する。
- `PRIVILEGED_MODE` を持つ利用者 (ENFORCE では ADMIN) には「特権モードを開始」を出す。特権中は PC・スマホ共通で
  常設の目立つ警告バナー (認証ユーザーの管理操作であり User Activity のなりすましではない) と「特権モードを終了」ボタンを出し、
  ヘッダの操作主体切替は隠す (なりすましを選ばせない)。終了時も一覧へ読み直す。
- 特権の期限切れ・サーバの拒否・セッション切れ・ログアウトではトークンと選択を破棄して通常モードへ戻る。トークンはメモリのみに保持する。
- Plan 画面: 通常モードでは選択中 User Activity を `createdBy` / Planner として扱い、作成フォームの Activity を固定する。
  招待の応答・離脱・Revision 提案・議論送信は `actingMatches` とサーバの主体一致で判定する。特権中は管理操作として
  `actingMatches` を許可するが、サーバは User Activity を偽装しない。

- **対応付け管理 UI (2026-12-29、2026-12-31 Keycloak 検索)**: 特権モード中かつ `ASSIGNEE_MANAGE` を持つときだけ、USER Activity 詳細の
  Permissions タブに「認証ユーザーの対応付け」節を出す。一覧は `memberRef` だけを表示し、`解除` は `DELETE .../members/{memberRef}` を呼ぶ。
  追加は担当に紐付く候補 (`GET /api/operation-context/member-candidates`) か、Keycloak 検索
  (`GET /api/operation-context/keycloak-users?query=`) で表示名・ユーザー名を選んで `sub` を `POST .../members` に送る。
  一覧に無い場合は Keycloak の sub 手入力も補助に残す。owner key / email は応答に返らず、UI にも出さない。
- **境界 Activity の Permissions (2026-12-29)**: 通常モードで選択中 User Activity 自身の Permissions タブは
  Activity の閲覧が全 Activity に許されるため、親 Activity を取得して表示する (以前は親を取得せず範囲外と明示していた)。
  自分の割当済み権限・割当記録はそのまま表示する。
- **招待待ちの Plan 名 (2026-12-29)**: Plans 一覧の招待待ち行と招待応答画面は `planName` があれば Plan 名を表示する。
  これは招待対象者に認可された最小メタデータで、Plan 本体は従来どおり参加まで読めない。
- **旧来 API 画面の scope (2026-12-29)**: Project 配下の Run/Task/Request/Memory/Assignee 画面や旧 Project 画面は、
  通常モードでは選択中 User Activity の Project 集合に絞られた API 結果だけを表示する。App 起動時の Project 一覧・
  selfdev status・budget は操作コンテキスト (User Activity 選択 / 特権) が決まってから読み、通常モードでは全体状態の
  自律運転 API (`/api/selfdev/autopilot`) を呼ばない (サーバも通常モードでは拒否する)。
