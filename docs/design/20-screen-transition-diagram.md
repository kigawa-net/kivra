# 20. 画面遷移図(運用者向け Web UI)
状態: 初版(2026-12-17)。`kivra-compose-ui` の実装から作成した画面遷移図(スナップショット)。

- 遷移・URL の正は実装(`Route.kt` `Navigation.kt` `App.kt`)と [16. サイト構成](16-site-structure.md)。この文書は全体を 1 枚で見るための図で、新たな規定を設けない。
- 16 は Activity・Operation の全体画面が定義より前のため含まれない。この図は実装どおり含める([18](18-activity-order-task-hierarchy.md)・[19](19-control-center-ui.md))。

## 1. 画面の一覧と URL
| 分類 | 画面 | Composable(`App.kt` の割り当て) | URL |
|---|---|---|---|
| 全体 | ホーム | `HomeScreen` | `#/` |
| 全体 | プロジェクト一覧 | `ProjectsScreen` | `#/projects` |
| 全体 | Activity | `ActivitiesScreen` | `#/activities` |
| 全体 | 予算・FX | `BudgetScreen` | `#/budget` |
| 全体 | Operation | `OperationsScreen` | `#/operations` |
| 全体 | 自動化 | `AutopilotScreen` | `#/autopilot` |
| 全体 | 担当(全体) | `AssigneesScreen(null)` | `#/assignees` |
| 配下 | ダッシュボード | `ProjectDashboardScreen` | `` `#/projects/<id>` ``(landing)・`…/dashboard` |
| 配下 | タスク | `TasksScreen` | `…/tasks` |
| 配下 | order | `OrdersScreen` | `…/orders` |
| 配下 | 承認 | `ApprovalsScreen` | `…/approvals` |
| 配下 | 記憶 | `MemoryScreen` | `…/memory` |
| 配下 | 担当 | `AssigneesScreen(id)` | `…/assignees` |
| 配下 | 予算 | `ProjectBudgetScreen` | `…/budget` |
| 配下 | 設定 | `ProjectSettingsScreen` | `…/settings` |
| 配下 | Operation | `OperationsScreen(NodeRef(プロジェクト))` | `…/operations` |
| 詳細 | Run 詳細 | `RunDetailScreen` | `…/runs/<runId>`(旧 `#/runs/<runId>`) |
| 詳細 | order 詳細 | `OrderDetailScreen` | `…/orders/<orderId>`(旧 `#/orders/<orderId>`) |
| 詳細 | 周の一覧 | `OrderCyclesScreen` | `…/orders/<orderId>/cycles` |
| 詳細 | Operation 詳細 | `OperationDashboardScreen` | `` `#/operations/<opId>` ``・親がプロジェクトなら `` `…/operations/<opId>` ``・親が Operation なら `` `#/operations/<parent>/operations/<child>` `` |
| 詳細 | 子 Operation 一覧 | `OperationsScreen(NodeRef(Operation))` | `` `#/operations/<opId>/operations` `` |
| 詳細 | Activity 詳細 | `ActivityDetailScreen` | `` `#/activities/<activityId>` `` |
| 詳細 | Hierarchy order 詳細 | `HierarchyOrderDetailScreen` | `` `#/activities/<a>/orders/<o>` `` |
| 詳細 | Hierarchy task 詳細 | `HierarchyTaskDetailScreen` | `` `#/activities/<a>/orders/<o>/tasks/<t>` `` |
| 中間 | 旧い一覧(読み込み中) | — | `#/tasks` `#/orders` `#/approvals` `#/memory` `#/runs`(`Route.Legacy`) |
| 中間 | プロジェクト選択(案内つき一覧) | `ProjectsScreen(notice)` | `#/projects`(`Route.ProjectChooser`) |
| 例外 | 不正なリンク | 「このリンクは開けません」 | — (`Route.Invalid`) |

- 未分類(疑似プロジェクト `unassigned`)は配下の「タスク・order・承認・記憶」だけを持つ(ダッシュボード・担当・予算・設定は解釈できないリンク)。landing はタスク(16 §6)。
- 配下の画面は全プロジェクト共通(`NavDestination.projectPages`。サイドナビの並び順でもある)。全体は `globalPages`。

## 2. 遷移図
```mermaid
flowchart TB
  %% 常設ナビ
  NAV["サイドナビ<br/>ホーム / プロジェクト / Activity / プロジェクト名"]

  %% ==== 全体の画面 ====
  subgraph G["全体の画面"]
    HOME["ホーム<br/>#/"]
    PRJ["プロジェクト一覧<br/>#/projects"]
    ACT["Activity<br/>#/activities"]
    BUD["予算・FX<br/>#/budget"]
    OPS["Operation<br/>#/operations"]
    AUT["自動化<br/>#/autopilot"]
    ASG["担当(全体)<br/>#/assignees"]
  end

  %% ==== プロジェクト配下 ====
  subgraph P["プロジェクト配下 #/projects/＜id＞/…(未分類はタスク・order・承認・記憶のみ)"]
    DASH["ダッシュボード<br/>…/dashboard"]
    RUNS["タスク<br/>…/tasks"]
    ORD["order<br/>…/orders"]
    APR["承認<br/>…/approvals"]
    MEM["記憶<br/>…/memory"]
    PAS["担当<br/>…/assignees"]
    PBUD["予算<br/>…/budget"]
    SET["設定<br/>…/settings"]
    POPS["Operation<br/>…/operations"]
  end

  %% ==== 詳細 ====
  subgraph D["詳細"]
    RUN["Run 詳細<br/>…/runs/＜runId＞"]
    ORDD["order 詳細<br/>…/orders/＜orderId＞"]
    CYC["周の一覧<br/>…/orders/＜orderId＞/cycles"]
    OPD["Operation 詳細<br/>#/operations/＜opId＞<br/>親がプロジェクト: …/operations/＜opId＞<br/>親が Operation: #/operations/＜親＞/operations/＜子＞"]
    OPC["子 Operation 一覧<br/>#/operations/＜opId＞/operations"]
    ACTD["Activity 詳細<br/>#/activities/＜activityId＞"]
    HORD["Hierarchy order 詳細<br/>#/activities/＜a＞/orders/＜o＞"]
    HTASK["Hierarchy task 詳細<br/>#/activities/＜a＞/orders/＜o＞/tasks/＜t＞"]
  end

  %% ==== 中間状態と例外 ====
  LEG["旧い一覧の URL<br/>#/tasks・#/orders・#/approvals・#/memory・#/runs<br/>(置き換えが終わるまで「読み込み中…」)"]
  CHO["ProjectChooser<br/>#/projects(案内文つきのプロジェクト一覧)"]
  INV["このリンクは開けません<br/>(Route.Invalid・ハッシュが壊れている等)"]

  %% 常設ナビ
  NAV --> HOME
  NAV --> PRJ
  NAV --> ACT
  NAV -->|プロジェクト名・未分類| DASH

  %% 全体
  HOME -->|承認待ち| APR
  HOME -->|失敗・解放待ち / 実行中| RUNS
  HOME -->|予算の超過| PBUD
  HOME -->|開く| DASH
  PRJ -->|行をクリック| DASH
  PRJ -->|未分類の行| RUNS

  %% 配下(ダッシュボード上部のリンク)
  DASH -->|上部のリンク ProjectLinks| RUNS & ORD & APR & MEM & PAS & PBUD & SET & POPS
  DASH -->|Run の行| RUN
  DASH -->|予算欄| PBUD

  %% 一覧から詳細
  RUNS -->|Run の行| RUN
  ORD -->|order の行| ORDD
  POPS -->|Operation の行| OPD
  OPS -->|Operation の行| OPD
  ACT -->|Activity の行| ACTD

  %% 詳細どうし
  ORDD -->|周の一覧| CYC
  ORDD -->|親の order| ORDD
  OPD -->|子 Operation| OPC
  OPC -->|子の行| OPD
  ACTD -->|親・子の Activity| ACTD
  ACTD -->|order の行| HORD
  HORD -->|task の行| HTASK

  %% 旧 URL と中間状態
  LEG -->|resolveLegacy プロジェクトが決まる| P
  LEG -->|決まらないとき| CHO
  CHO -->|行をクリック| DASH
```

- ヘッダー(常設)の遷移: パンくず(上位へ)・プロジェクト切替(`inProjectContext`。同じ種類の画面をそのプロジェクトで開く)・承認待ちの件数(配下ならその承認、全体ならホーム)・検索・更新。
- 画面内のダイアログ(検索、理由入力、Operator・Option 選択)は遷移しない(`SearchDialog.kt` `ReasonDialog.kt` `OperatorDialogs.kt` `OptionPicker.kt`)。
- 図の `＜…＞` は URL の可変部。

## 3. 遷移のトリガ(コードの参照箇所)
| 画面 | 操作 | 行き先 | 場所 |
|---|---|---|---|
| ホーム | 各ボタン(承認・失敗/実行中・予算・開く) | 配下の各ページ | `screens/HomeScreen.kt` |
| プロジェクト一覧 | 行クリック | landing(dashboard、未分類は tasks) | `screens/ProjectsScreen.kt` |
| ダッシュボード | 上部のリンク | `projectLinkTargets`(dashboard を除く配下) | `Navigation.kt` |
| タスク・ダッシュボード | Run の行 | Run 詳細 | `TasksScreen.kt` `ProjectDashboardScreen.kt` |
| order | 行 | order 詳細 | `OrdersScreen.kt` |
| order 詳細 | 「周の一覧」・「親の order」 | 周の一覧・親の order 詳細 | `DetailScreens.kt` |
| Operation | 行 | Operation 詳細(`operationRoute`。親も保持) | `OperationsScreen.kt` `Node.kt` |
| Activity | 行・親子リンク | Activity 詳細 | `ActivitiesScreen.kt` |
| Activity 詳細 | order 行・task 行 | Hierarchy order → task 詳細 | `ActivitiesScreen.kt` |
| 旧い一覧 | URL を開く(自動) | `resolveLegacy`: 最後のプロジェクト → 1 つだけ → ProjectChooser | `Route.kt` 16 §4.1 |

## 4. 判断した点
1. この文書は実装のスナップショットであり、正は `Route.kt` / `Navigation.kt` / `App.kt` と 16。追従は図を書き直す(自動生成はしない)。
2. 16 のサイトマップ(§2)には Activity・Operation の全体画面が無いが、実装(`globalPages`・`sidebarSections`)に含まれるため、この図には出す。16 自体は改訂しない。
3. 中間状態(`Legacy`・`ProjectChooser`)と例外(`Invalid`)は遷移図に含めた。ダイアログは画面遷移ではないので含めない。
