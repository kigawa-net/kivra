# 16. サイト構成(運用者向け Web UI の情報設計)
状態: 改訂 4(2026-12-31 改訂 3 に追補、2027-01-02)。**正は Compose Wasm 版(`/ui/compose`)**。vanilla JS 版は撤去済みで、`/ui` と `/ui/` は `/ui/compose` へ 302 で転送する。`/` は公開ランディングページ (LP、[29-landing-page.md](29-landing-page.md)) で、アプリの構成は変えない。画面・URL・ナビゲーションの構成を定める。
改訂 2 は「プロジェクトを最上位の概念」にしたが、**改訂 3 では docs/design/19 §3.0 の確定 UI 仕様 (2026-12-23/25) に合わせる**: トップレベルのナビゲーションは **Root Operation (Activities) と Plans の 2 項目**のみ。Plan 以外の機能は Activity コンテキスト配下から辿り、旧来のプロジェクト配下の画面と全体の画面は URL 互換で残す。
画面遷移の詳細は [21-screen-transitions.md](21-screen-transitions.md)、Plan の設計は [20-plan-project.md](20-plan-project.md)、確定 UI 仕様は [19-control-center-ui.md](19-control-center-ui.md) §3.0 を参照。

## 1. 前提と方針
- 利用者は運用者(kigawa とその担当 Assignee)。アプリは公開サイトではない。認証は `KIVRA_AUTH_MODE` 有効時のみ UI を出す(現行どおり)。
  `/` だけは公開のランディングページ (LP、[29-landing-page.md](29-landing-page.md)) で、アプリへは `/ui/compose` から入る。
- **ナビゲーションは Root Operation (Activities) と Plans の 2 項目**。Order / Task / Run / Message / 権限 / 予算 / 改変承認は所属 Activity から開き、既存 Project のページも Activity の Overview にある「Project」節から開く(`activityProjectLinks`)。
- **全体の画面**(ホーム、プロジェクト一覧、メッセージ、予算・FX、Operation、自動化、担当)はサイドナビには出さず、URL 互換で残す(§3・§4)。
- 操作主体(通常モードの User Activity / 特権モード)はヘッダーの「操作:」で切り替える([23-acting-activity.md](23-acting-activity.md))。切替時は画面のデータを読み直す。
- URL はハッシュルーティング。ハッシュをブラウザ履歴と同期させ、リンクを共有できるようにする。
- 旧 URL は、退役した order / 承認を除いて壊さない(§4)。退役画面の URL は案内だけを出す。

## 2. サイトマップ
```
/                                         … 公開ランディングページ (LP、認証なしの静的ページ。アプリは /ui/compose)
/ui/compose
├─ Root Operation (#/activities)          … サイドナビ項目「Root Operation」。選択中 User Activity を Root とする Activity 詳細
│   ├─ Activity 詳細 #/activities/<aid>    Overview / Activities / Orders / Messages / Permissions / Budget / Modifications / Settings
│   │   └─ Hierarchy Order 詳細 #/activities/<aid>/orders/<oid>     Children / Tasks / Messages / Perms / History / Deps
│   │       ├─ Hierarchy Task 詳細 #/activities/<aid>/orders/<oid>/tasks/<tid>  Overview / Runs / Tasks / Messages / Perms / Deps / Modifications
│   │       │   └─ Run 詳細 #/activities/<aid>/orders/<oid>/tasks/<tid>/runs/<rid>
│   │   └─ 改変要求 詳細 #/modifications/<requestId>
│   └─ 「全体グラフ」チップで従来の Graph 画面に切替
│
├─ 計画 (#/plans)                          … サイドナビ項目「計画」。参加中の Plan と招待待ち
│   ├─ 新規作成 #/plans/new                 CREATE の作成
│   ├─ 再計画   #/plans/replan/<projectId>  REPLAN・対象 Project 選択済みで作成フォームを開く
│   ├─ Plan ワークスペース #/plans/<planId>  Proposal / Discussion / Planners / Invitations / Decision / History
│   │   └─ Revision 詳細 #/plans/<planId>/revisions/<revisionId>
│   └─ 招待の応答 #/invitations/<invitationId>
│
├─ プロジェクト配下 (Activity の Overview「Project」節から開く。URL 互換で直接も開ける)
│   ├─ ダッシュボード #/projects/<id>/dashboard   Run 状態別件数・最近の Run・費用・活動・Activity・リポジトリの対応・チャット
│   ├─ タスク       #/projects/<id>/tasks        このプロジェクトの Run の一覧 + Task の投入
│   │   └─ Run 詳細 #/projects/<id>/runs/<runId>
│   ├─ 記憶         #/projects/<id>/memory       selfdev memory(ADR 0016)の検索・削除
│   ├─ 履歴         #/projects/<id>/revisions    Project Revision の一覧と状態変更(Plan 適用の結果)
│   │   └─ Revision 詳細 #/projects/<id>/revisions/<revisionId>
│   ├─ 担当         #/projects/<id>/assignees    このプロジェクトのメンバー(ADR 0020)
│   ├─ 予算         #/projects/<id>/budget       今月の上限と使用量(運用者だけ。設定と解除)
│   ├─ 設定         #/projects/<id>/settings     Claude アカウントの対応など
│   └─ Operation    #/projects/<id>/operations   Operation の一覧
│
└─ URL のみで残す全体の画面 (サイドナビには出さない)
    ├─ ホーム       #/              全プロジェクト横断の要対応(マージ待ち PR・失敗/解放待ち・実行中・予算の超過)
    ├─ プロジェクト #/projects      一覧と作成(ProjectChooser でも使う)
    ├─ メッセージ   #/messages      見る主体はヘッダーの「操作:」で選んだ User Activity に固定
    ├─ 予算・FX     #/budget        全体の予算と為替(運用者だけ)
    ├─ Operation    #/operations    Operation の一覧(全体)
    ├─ 自動化       #/autopilot     自律運転・自動マージ・kill-switch
    └─ 担当(全体)   #/assignees     Assignee・トークン(全プロジェクト横断)

未分類(疑似プロジェクト・id は `unassigned`。プロジェクトの実体が無いので、一覧のデータだけ)
    ├─ タスク #/projects/unassigned/tasks
    │   └─ Run 詳細 #/projects/unassigned/runs/<runId>
    └─ 記憶   #/projects/unassigned/memory
```
- 退役した画面 (P4c): プロジェクト配下の `orders` / `approvals` と旧 order 詳細 (`#/orders/<id>` 等)。URL は解釈できるが、**画面は案内だけ**を出す(「Order と改変の承認は Activity から開きます」+ Activity へのボタン)。
- Order / Task / Run は所属 Activity から開く。プロジェクト配下のタスクは Run(旧タスク)の一覧。
- 計画(Plan)は親を持たない独立した計画空間。確定した Plan を適用すると Project が作られる(または既存 Project の Revision が増える)。
- 「未分類」の項目はタスクと記憶だけ。ダッシュボード・担当・予算・履歴・Operation・設定は、プロジェクトの実体が要るので出さない。

## 3. URL 体系
| 種別 | 形 | 例 |
|---|---|---|
| 公開ランディングページ | `/` (`/lp/...` は CSS と favicon のみ) | `https://kivra-dev.kigawa.net/` |
| 全体の URL 互換画面 | `#/`、`#/<項目>`(`projects` `activities` `plans` `messages` `budget` `operations` `autopilot` `assignees`) | `#/activities` |
| プロジェクト配下のページ | `#/projects/<id>/<page>`(`dashboard` `tasks` `memory` `revisions` `assignees` `budget` `settings` `operations`) | `#/projects/01J…/tasks` |
| プロジェクト配下の詳細 | `#/projects/<id>/runs/<runId>`、`…/revisions/<revisionId>`、`…/operations/<opId>` | `#/projects/01J…/runs/01K…` |
| Activity 階層 | `#/activities/<aid>`、`…/orders/<oid>`、`…/orders/<oid>/tasks/<tid>`、`…/tasks/<tid>/runs/<rid>`、`#/modifications/<requestId>` | |
| 計画 | `#/plans/new`、`#/plans/replan/<projectId>`、`#/plans/<planId>`、`#/plans/<planId>/revisions/<revisionId>`、`#/invitations/<invitationId>` | |
| 旧い詳細(互換) | `#/runs/<id>`、`#/operations/<id>`、`#/operations/<id>/operations` | プロジェクトは URL に入らない |
| 旧い一覧(互換) | `#/tasks` `#/memory` `#/runs` | §4 のとおり置き換える |
- `<id>` は ULID を `encodeURIComponent` 相当で符号化する。壊れた符号化・余分な区切りは「リンクが正しくありません」。
- 未分類の id は `unassigned`(ULID ではない)。`#/projects/unassigned` は未分類のタスク。`#/projects/unassigned/dashboard`・`…/assignees`・`…/budget`・`…/revisions` は解釈できないリンク(「リンクが正しくありません」)。
- `#/projects/<id>` はダッシュボードと同じ画面を開く。
- **退役した URL (P4c)**: `#/projects/<id>/orders`・`…/approvals` と旧一覧 `#/orders`・`#/approvals` は退役案内の画面になる。旧 order 詳細 `#/orders/<id>`・`#/orders/<id>/cycles`・`#/projects/<id>/orders/...` も同じ案内を出す。

## 4. 旧 URL との互換
| 旧 | 新 | 動き |
|---|---|---|
| `#/` | `#/`(ホーム) | 変えない。サイドナビには出さないが、URL で開ける |
| `#/tasks` `#/memory` `#/runs` | プロジェクトの同じページ | **置き換え**(§4.1) |
| `#/orders` `#/approvals` | プロジェクトの退役案内 | 退役(P4c)。「Activity から開きます」を出す |
| `#/orders/<id>` 等 | 退役案内 | 退役(P4c)。同じ案内を出す |
| `#/budget` | `#/budget`(全体の予算・FX) | 変えない(プロジェクトの予算は `#/projects/<id>/budget`) |
| `#/autopilot` | `#/autopilot` | 変えない |
| `#/assignees` | `#/assignees`(全体の担当) | 変えない |
| `#/projects/<id>/budget` | 予算のページ | 独立したページ |
| `#/projects/<id>/dashboard` | 変えない | |
| `#/runs/<id>` `#/operations/<id>` 等 | 変えない(同じ画面) | プロジェクトは URL に入らない。ブックマークはそのまま開く |
### 4.1 旧い一覧の置き換え(`resolveLegacy`)
旧い一覧の URL は、次の順でプロジェクトを決めて `#/projects/<id>/<page>` に置き換える(履歴に残さない)。
1. **最後に選んだプロジェクト**(この端末のブラウザに保存。プロジェクトの中の画面を開くたびに更新。保存値は ULID か `unassigned` の形を検証してから使う)が、今のプロジェクト一覧にあれば、それ。未分類(`unassigned`)は一覧に依らず有効。
2. なければ、**プロジェクトが 1 つだけ**ならそれ。
3. どちらでもなければ、**プロジェクト一覧**(`ProjectChooser`)を出す。案内文「この一覧はプロジェクトごとのページです。プロジェクトを選んでください。」を添える。URL は `#/projects` になる。
4. 一覧の取得に失敗したときは、保存しているプロジェクトだけを使う(なければ 3)。
置き換えるまでは「読み込み中…」を出す。退役した `orders` / `approvals` に置き換わったときは、その画面で案内を出す。

## 5. ナビゲーション
- **ヘッダー(常設)**: パンくず / 今いるプロジェクトの切替 / 検索 / 改変の承認待ち件数 / 役割(`/api/selfdev/me`)/ 操作(Identity Selector)/ 更新。
  - 切替は「絞り込み」ではなく**「今いるプロジェクト」の切替**。選ぶと、今の画面と同じ種類の画面をそのプロジェクトで開く。全体の画面からは、そのプロジェクトのダッシュボードを開く。「プロジェクト一覧へ」も選べる。
  - 検索は Run と Hierarchy Order(id / タイトル / 状態)を対象にする。Order は所属 Activity の階層 Order 詳細へ開く。
  - 改変の承認待ちの件数は `GET /api/hierarchy/modifications` の `REQUESTED` を数え、押すと Activities 画面(承認待ちキュー)へ行く。
  - 操作(Identity Selector)は通常モードの User Activity と特権モードを切り替える([23-acting-activity.md](23-acting-activity.md))。
- **サイドナビ**: 2 項目だけ(docs/design/19 §3.0)。Root Operation(ラベル「Root Operation」)と計画。プロジェクト配下の項目・ホーム・プロジェクト一覧・全体の画面は出さない。
- **プロジェクトの画面のリンク**: プロジェクト配下の項目(タスク・記憶・履歴・担当・予算・設定・Operation)へのリンクは、プロジェクトのどの画面でも本文の上に並べる(`ProjectLinks`)。退役した order / 承認は出さない(`projectLinksFor`)。
- **Activity から Project へ**: Activity 詳細の Overview「Project」節に、ダッシュボードと各ページへの導線と「この Project を再計画 (REPLAN)」を出す(`activityProjectLinks`)。
- **パンくず**: 「プロジェクト › <プロジェクト名> › <ページ> › <詳細>」。
  - 全体の画面: 「全体 › <項目>」(プロジェクト一覧だけは「プロジェクト」、計画は「計画 › …」)。
  - 旧い詳細(プロジェクトを持たない URL): 「プロジェクト › <ページ> › <詳細>」(ページはプロジェクトの一覧へ置き換えて開く)。
- 狭い画面ではサイドナビをドロワー化し、Inspector を隠す(現行の方針を継続)。

## 6. ホームとプロジェクト一覧、プロジェクト未選択のとき
- **ホーム(全体)**: 全プロジェクトの要約を足した件数(マージ待ち PR・失敗/解放待ち・実行中・予算の超過)。その下に、プロジェクトごとの行。行の各ボタンは、そのプロジェクトの該当ページへ行く(失敗・解放待ち/実行中 → タスク、予算 → 予算、「開く」→ ダッシュボード)。
- **プロジェクト一覧(全体)**: 一覧と作成。各行に要約(PR 待ち・実行中・失敗/解放待ち・今月の費用と上限)。読めなかった項目は「取得できません」と出し、他の項目は出す。
- **未分類の行**: ホームの「プロジェクト別」の最後と、プロジェクト一覧の一覧の上に出す(プロジェクトが 1 つも無くても出す)。「開く」はタスク(Run の一覧)。データが 0 件なら薄く出し、「未分類のデータはありません」と添える。予算の行は無い。
- **プロジェクトを選んでいないとき**: サイドナビは「Root Operation・計画」と、プロジェクト名のリンクだけ。プロジェクト配下のページは、Activity からか旧 URL から開く(§4.1)。
要約は既存の API だけで作る。Run の件数(マージ待ち PR・失敗/解放待ち・実行中)と予算はダッシュボード(`/api/projects/{id}/dashboard`)。失敗は `FAILED` と `UNKNOWN`(運用者の解放待ち、ADR 0009)、実行中は終わった状態(`FAILED` `COMPLETED` `CANCELLED` `NOT_EXECUTED`)以外。旧 order / 承認の API(`stop-requests` 等)は退役したため数えない。
未分類の要約はダッシュボードが無いので、Run の一覧 API から数える: `GET /api/admin/runs?projectId=unassigned`(運用者)、それ以外は `GET /api/runs?projectId=unassigned`(運用者以外は 403 の後に自分の分)。**件数は一覧の上限(最大 100 件)の範囲**。0 件かどうかは読めた Run の数で決める。

## 7. 権限と見える範囲
- 運用者(ORDER_MANAGE など)は、全プロジェクトのダッシュボード(scope ALL)、予算、リポジトリの対応、全体の項目を見られる。
- 運用者以外は、ダッシュボードが scope OWN(自分の Run だけ)になり、予算・リポジトリの対応・全体の項目は出さない(API が拒否するか、画面が見せない)。
- 書き込み操作の出し分けは `CallerPermissions`(`/api/selfdev/me` の権限)と、操作主体(通常モードの User Activity)の一致で行う。最終判定はサーバー。特権モードは `PRIVILEGED_MODE` の実効権限があるときだけ開始できる(V87)。
- **目標: 運用者以外が見られるのは、メンバーとして属するプロジェクトだけ。** 担当の登録(`project_members`)を、プロジェクトの一覧と項目の出し分けに使う。
  - 現状: `GET /api/projects` はプロジェクトを絞らない(READ があれば全件を返す)。`project_members` による読み取りの絞りは、まだ入っていない(ADR 0022 PR-D は書き込みの判定まで)。UI だけでは絞れない。**後続の課題**(サーバー変更を伴うため、この PR ではサーバーを変えない)。

## 8. 画面ごとの責務(要点)
| 画面 | 主目的 | 主な操作 | 読む API |
|---|---|---|---|
| Activities | Root Operation からの Activity Tree と、選択中 Activity の詳細 | 子 Activity の作成・Order/Task/Run・改変の承認キュー | `/api/hierarchy/*`、`/api/hierarchy/events` (SSE) |
| Activity 詳細 | Overview / 子 Activity / Order Tree / Messages / Permissions / Budget / Modifications / Settings | 作成・送信・割当・改変の申請と承認 | `/api/hierarchy/*` |
| Hierarchy Order / Task / Run 詳細 | 階層の実行の追跡 | 子の作成・Run 開始・停止・成果物 | `/api/hierarchy/*` |
| 改変要求 詳細 | 改変の承認・適用 | 承認 / 却下 / 適用(状態に応じて) | `/api/hierarchy/modifications*` |
| 計画 | Plan の作成・招待・議論・Proposal・決定 | 招待、承諾/辞退/取消、提案、決定、適用、再計画 | `/api/plans/*`、`/api/invitations` |
| メッセージ | 選択中 User Activity 宛の Message | 受信・会話・送信・受領 | `/api/hierarchy/messages*` |
| ダッシュボード | 1 プロジェクトの状態 | リポジトリの対応・振り分け(運用者)、チャット | `/api/projects/{id}/dashboard`、`…/repos`、`…/chat` |
| タスク | このプロジェクトの Run と投入 | 投入(自己開発はこのプロジェクトに入る) | `GET /api/runs?projectId=`、`POST /api/projects/{id}/runs` 等 |
| Run 詳細 | 1 件の追跡 | 解放(運用者)・再投入・PR AI レビュー表示 | `/api/runs/{id}`、`/api/admin/runs/{id}` |
| 記憶 | selfdev memory の検索と削除 | 検索・削除(理由必須) | `/api/projects/{id}/memory` |
| 履歴 | Project Revision と状態 | 状態変更(運用者)、Revision 詳細へ、再計画 | `/api/plan-projects/{id}/revisions`、`…/status` |
| 担当(配下) | このプロジェクトのメンバー | 一覧 | `/api/projects/{id}/assignees` |
| 予算(配下) | 今月の上限と使用量(運用者) | 上限の設定・解除(確認の後) | dashboard の budget、`PUT/DELETE /api/projects/{id}/budget` |
| 設定 | プロジェクトの設定 | Claude アカウントの対応 | `/api/projects/{id}/...` |
| Operation | Activity / Project に紐づく Operation の追跡 | 詳細・子一覧へ | `/api/operations/*` |
| 予算・FX(全体) | 全体の予算と為替 | 未確定予約の解除(理由必須) | `/api/admin/budget/*` |
| 自動化(全体) | 自律運転の状態と操作 | 一時停止・再開・ブレーカー | `/api/selfdev/autopilot` |
| 担当(全体) | Assignee・トークン | 追加・失効(運用者) | `/api/selfdev/assignees` |
- 理由入力ダイアログ(解放・中止・予算解除)は共通コンポーネント 1 つに寄せる(`docs/dashboard-audit.md` 課題 2)。
- 作成フォーム(Task の自己開発)の作成先は、そのプロジェクトに固定する。選ばせない。表示だけする。
- **未分類では作成フォームを出さない**(タスク)。代わりに、画面の一文で理由を示す。未分類にデータを増やさないため。

## 9. 実装への落とし込み(Compose 版)
- `Route.kt`: ハッシュと `Route` の純粋な解釈・生成(`parseRoute` / `toHash` / `breadcrumbs` / `withProjectOf` / `inProjectContext`)。退役したプロジェクト配下の order / 承認は `Route.ProjectPage` として解釈し、描画で案内を出す。
- `Navigation.kt`: `NavDestination` は全体(`globalPages`)とプロジェクト配下(`projectPages`)に分ける。`sidebarSections()` は 2 項目(Root Operation・計画)を返し、`projectLinksFor(projectId)` がプロジェクトの画面のリンク(退役を除く)を、`activityProjectLinks(projectId)` が Activity からの Project 導線を作る。
- `App.kt`: サイドナビ、プロジェクトの画面のリンク(`ProjectLinks`)、今いるプロジェクトの切替、操作コンテキスト(V87)、旧い一覧の置き換え(`LaunchedEffect`)、最後に選んだプロジェクトの保存(`localStorage`、読めなければ無視)。
- `ShellRules.kt` / `PermissionRules.kt` / `EmergencyStopRules.kt`: 表示の出し分け(予算は運用者だけ、自動化は有効なときだけ、担当は権限があるときだけ、記憶は READ_TEXT があるときだけ、既存の操作権限)。
- 一覧・作成の API path は `ProjectApi`、エンティティ API は `ApiClient`。退役した order / 停止要求の API は持たない。未接続・未実装の機能を画面に出さない(出せない項目は「取得できません」)。

## 10. 判断した点と未決事項
1. 旧 URL は「壊さない」方針だが、P4c で退役した order / 承認の画面は戻さない(データと API が無いため)。URL は解釈して案内を出す。
2. 詳細 URL(Run・Operation・Project Revision)は、プロジェクトを持つ形(`#/projects/<id>/…`)と、持たない旧い形の両方を解釈する。画面から開くときは、今のプロジェクトを引き継ぐ。旧い詳細は URL を変えない。
3. ヘッダーの承認待ち件数は、退役した停止要求の API ではなく改変の承認キュー(`GET /api/hierarchy/modifications` の `REQUESTED`)を数える。ホーム・プロジェクト一覧の要約からも退役 API の集計を外した。
4. サイドナビは確定 UI 仕様 (19 §3.0) の 2 項目。`sidebarSections()` 自体は全項目を返すのではなく、2 項目だけを返す(表示の出し分けは呼び出し側)。
5. 未分類の項目を増やすときは、`NavDestination.unassignedPages` と `projectLinkTargets` の両方を確認する。
