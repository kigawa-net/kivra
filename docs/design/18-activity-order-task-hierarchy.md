# 18. Activity / Order / Task 階層 (基本設計仕様の実装)

- 対応: 基本設計仕様 §1〜§11 (Activity・Order・Task・Run・Artifact・Message・Perm・Modification・管理層・動作例・永続化。§13 未確定事項は暫定値で対応)
- 上位仕様: Kivra 全体設計仕様 (2026-12-09) §1〜§11・§20 を正本とし、本書はその実装記録。全体仕様で確定とされた階層構造・改変権限・通信範囲・Perm名称分類に準拠する
- 状態: 実装中 (kivra-core の純粋ドメインモデル + kivra-app の永続化・REST・MCP・poller)
- 日付: 2026-12-08 (2026-12-09 に全体仕様との照合を追記)

## 実装場所

`kivra-core/src/main/kotlin/net/kigawa/kivra/core/hierarchy/`

| ファイル | 内容 | 仕様 |
|---|---|---|
| `Ids.kt` | ActivityId / OrderId / TaskId / TaskRunId / ArtifactId / MessageId / ConversationId / ModificationRequestId | §3.5 §4.4 §5.3 §6.3 §8.3 |
| `Activity.kt` | ActivityType / ActivityStatus(暫定) / Activity / ActivityOperation / OperationDefinition | §3 |
| `Order.kt` | OrderStatus(暫定) / Order | §4 |
| `Task.kt` | TaskStatus(実行イベント駆動で確定) / Task / TaskRun / Artifact | §5 §1 |
| `Perm.kt` | ExecPerm / BindPerm / DomainBindPerm / ScopedBindPerm / covers | §7 |
| `Message.kt` | EntityRef / MessageType / Message | §6 |
| `Modification.kt` | ModificationStatus / Modification / ModificationRequest / 承認者解決 | §8 |
| `Rules.kt` | 管理権限・送信権限・割当検証・Revision 検証の純粋関数 | §3.4 §4.2 §6.2 §7.3 §8.1 §8.3 |
| `Stores.kt` | Store 契約 + インメモリ実装 (永続化は後続) | §9 |
| `Managers.kt` | ActivityManager / OrderManager / TaskManager / MessageService / ModificationManager | §9 |
| `PermissionManager.kt` | Binding 記録・失効カスケード (`revokeDetailed`) | §7.6 |
| `Runs.kt` | `TaskRunStore` / `ArtifactStore` + `TaskRunManager` (start/finish/attachArtifact。Task 状態は最新の実行イベントを反映) | §1 |
| `Revocation.kt` | `RevocationService`: 失効時の巻き戻し (revision 進行) と実行中 Run の CANCELLED 化 | §7.6 |
| `Operations.kt` | `OperationKind` (noop/manual/polling/reactive/custom)・`OperationController` | §3.2 |
| `ModificationApplier.kt` | 承認済み改変の適用 (閉じたパス集合、revision 進行、要求 APPLIED 化) | §8 |
| `Dependencies.kt` | 依存関係・配送状態・改変履歴のモデルと `DependencyService` | §5.1 §6.3 §8 |

## 他概念との区別

- `hierarchy.TaskId` は Kivra 内部の Task 階層の ID。`core.TaskId` (fusha-task 参照 `fusha:{env}:{id}`) とは別物。
- `hierarchy.TaskRunId` は Task の個別実行。`core.RunId` (DevelopmentRun) とは別物。

## 永続化 (V68・V69・V70)

- マイグレーション: `V68__hierarchy.sql` (§11 のテーブル群、すべて新規 = expand-only)。
  - `hierarchy_activities` / `hierarchy_orders` (各々自己参照 parent FK + activity FK) / `hierarchy_tasks` (order FK + 自己参照 parent FK) /
    `hierarchy_task_runs` / `hierarchy_artifacts` / `hierarchy_messages` / `hierarchy_modification_requests` /
    `hierarchy_permission_bindings` (割当記録 §7.6、AUTO_INCREMENT)。
  - ID は不透明文字列 (VARCHAR(64))。権限集合・acceptance criteria・operation config は JSON text。
  - 時刻は DATETIME(6) UTC (V38 と同じ)。H2 は四捨五入、アプリ側は切り捨てのため、時刻の完全一致 assert は避ける。
- `V69__hierarchy_deps_deliveries_revisions.sql`: `hierarchy_order_dependencies` / `hierarchy_task_dependencies` (親子と分離 §5.1)、
  `hierarchy_message_deliveries` (非同期配送状態 §6.3)、`hierarchy_modification_revisions` (決定履歴 §8)。
- `V70__hierarchy_project.sql`: `hierarchy_activities` に `project_id` (CHAR(26) NULL、無所属は NULL) を追加。
  Activity の木は Root 単一 (§2) を維持し、プロジェクトの木は Root の子孫にぶら下がる。
  子は無所属の親の下で新規に名乗れるが、所属済みの親の下では同じ projectId のみ (PROJECT_MISMATCH)。
  Order/Task は Activity 鎖で project を解決し、自テーブルに列は持たない。
- Exposed 対応: `kivra-app/.../db/HierarchyTables.kt`。
- Store 実装: `kivra-app/.../db/HierarchyStores.kt` (`DbActivityStore` 等、core の Store 契約を実装。`put` は upsert、revision 管理は Manager 側)。
- `DbOrderDependencyStore` / `DbTaskDependencyStore` (重複は拒否せず false を返す: 呼び出し側が ALREADY_EXISTS を判定する)、
  `DbMessageDeliveryStore`、`DbModificationRevisionStore` (seq は要求内で採番)。
- テスト: `HierarchyDbTest` (round trip + Manager 経由の revision CAS + message/modification + binding 記録と失効カスケード + 巻き戻し永続化 + run/artifact + 依存・配送・履歴)。
  - MigrationChainTest の `MIGRATION_FILES` / `EXPECTED_APPLIED_VERSIONS` に V68・V69・V70・V71 を追加。
- `TaskRunManager` (core) と `DbTaskRunStore` / `DbArtifactStore` (kivra-app): Task 存在確認つきの run 開始、RUNNING からのみ終端状態へ (`WRONG_STATUS` 拒否で二重完了防止)、run 存在確認つきの artifact 添付。
  Task の状態は最新の実行イベントを反映する (2026-12-09 に確定): 開始で RUNNING、終端で結果に対応する状態
  (SUCCEEDED→COMPLETED、FAILED→FAILED、CANCELLED→CANCELLED)。再実行すれば再び RUNNING に戻り、PENDING は未開始を表す。
  revision は実行イベントごとに進む。親による直接更新 (PATCH) での状態変更は運用者の上書きとして許容し、
  次の実行イベントで再び実行結果を反映する。時刻は DATETIME(6) で micros 精度に丸まる。

## 権限割り当て管理

- `PermissionManager` (core): `grant` は `checkBindAssignment` (§7.3) を通過した割り当てだけを `BindingStore` に記録 (§7.6 割り当て元の記録)。
  範囲超過は拒否し、何も記録しない。
- 作成成功時の記録: `ActivityManager` / `OrderManager` / `TaskManager` は `BindingStore?` (既定 null) を受け、配線時は作成成功ごとに
  割り当てを残す (record-only)。対応は `ACTIVITY_TO_CHILD_*` (子 Activity) / `ACTIVITY_TO_OWN_ORDER_*` (直下 Order) /
  `ORDER_TO_CHILD_*` (子 Order) / `ORDER_TO_OWN_TASK_EXEC` (直下 Task、granter は Order) /
  `TASK_TO_CHILD_EXEC` (子 Task、granter は親 Task。2026-12-09 に確定)。空集合は何も残さない。本番配線 (`Application.kt`) では
  `DbBindingStore` を渡す。検証は holder の一貫性 (Scoped ⊆ Domain、`checkBindConsistency` で作成・改変時に検証。
  2026-12-09 に確定) に加え、Task の Exec は親の部分集合かつ Order の Domain 範囲内。
  Order / Activity の Bind は operator 指定を verbatim 保存。
  Root の初期権限は検証対象 (親) がないため、作成を許可された運営者 (ORDER_MANAGE) の主張を
  `ROOT_BOOTSTRAP` の自己辺として記録する (発行元は最初のブートストラップ操作。2026-12-09 に確定)。
  範囲検証の拡大は §13 確定後に判断する)。
- 読み出し: 記録した割り当ては `GET /api/hierarchy/activities|orders|tasks/{id}/bindings` (REST) /
  `kivra_hierarchy_activity|order|task_binding_list` (MCP) で列挙する (READ)。由来監査用。exec 権限は機械値として常時返す。
- 失効: `DELETE /api/hierarchy/bindings` (REST) / `kivra_hierarchy_binding_revoke` (MCP、ORDER_MANAGE + write) が
  granter -> target の割り当てを消し、派生を連鎖失効させ、対象エンティティの権限集合を巻き戻す (`RevocationService`)。
  巻き戻しで権限を失った Task の実行中 (RUNNING) の Run は CANCELLED で閉じ、応答の `cancelledRuns` / `cancelled_runs` に返す。
  Control Plane の安全動作であり対象の自己改変ではないため親の承認は要さない。対応する割り当てが無ければ 404。
- `revoke` は失効カスケード (§7.6): granter -> target の直接割り当てを消し、target が付与者となった割り当てを再帰的に消す。返値は消した件数。
  子 Task の委譲 (`TASK_TO_CHILD_EXEC`、granter は親 Task) も辿るため、Order の失効は親 Task を経て子 Task まで連鎖する。
  `revokeDetailed` は消した割り当ての一覧を返し、巻き戻しに使う。本番からの失効トリガ (更新・削除露出) は未配線のため、現状は記録の蓄積のみ。
  `DbBindingStore` (kivra-app): `hierarchy_permission_bindings` への永続化 (AUTO_INCREMENT の id 採番)。
- `RevocationService` (core): 失効カスケードで消した割り当てごとに、対象エンティティの権限集合から該当 Exec Perm を除去して書き戻す。
  空になった Bind 項目は除去する。revision を進める。巻き戻しで権限を失った Task について、`TaskRunManager` 配線時は
  実行中の Run を CANCELLED で閉じる (終端済みは不変)。Control Plane の安全動作であり対象の自己改変ではないため、
  親の承認は要さない (設計判断。§8.1 の自己改変とは別経路)。

## Operation の種類

- `OperationKind` (core): `noop` (テスト/プレースホルダ) / `manual` (人間駆動) / `polling` (定期実行、間隔は config の `intervalSeconds`) /
  `reactive` (Message 駆動) / `Custom` (拡張用)。`parse` で `OperationDefinition.kind` と相互変換する。
- `OperationController` (core): ハンドラ表で解決して `execute` / `onMessage` を実行する。未知の種類・未配線・ハンドラ例外は
  `UNKNOWN_OPERATION` で拒否 (fail-closed)。`noop` には `NoopActivityOperation`、`manual` / `reactive` の execute 側には
  何もしない `PassiveActivityOperation` を標準添付する (Message 受信の解釈は未配線)。
- `polling` は内部ポーラ (`HierarchyPoller`) で駆動する (下記「polling 駆動」)。`manual` / `reactive` の振る舞い本体
  (人間駆動、Message キュー) は未配線のため、種類の定義と拒否則のみ。

## 外部公開 (MCP)

- `McpHierarchyTools` (kivra-app): 読み取りは `activity_get` / `order_get` / `task_get` / `message_list` /
  `order_dependency_list` / `task_dependency_list` / `modification_get` / `modification_list` / `modification_revisions` /
  `run_list` / `artifact_list` / `activity_children` / `order_children` / `task_children` /
  `activity_binding_list` / `order_binding_list` / `task_binding_list` (READ + `kivra.hierarchy.read`)。
  書き込みは `{activity,order,task}_create` / `message_send` / `message_acknowledge` / `modification_request` /
  `modification_decide` / `modification_apply` / `{order,task}_dependency_add` / `run_start` / `run_finish` / `artifact_attach`
  (ORDER_MANAGE + `kivra.hierarchy.write`、MCP write switch が on のときのみ登録)。
- 作成 ID はサーバ採番 UUID。`order_create` / `activity_create` は `domain_binds` / `scoped_binds` を受け、Task の Exec は
  親 Task の部分集合かつ Order の Domain 範囲で検証する (直下 Task は Order の Domain 範囲。§7.3 + `TASK_TO_CHILD_EXEC`)。
- 親→子の直接更新 tool は `kivra_hierarchy_activity|order|task_update` (ORDER_MANAGE + write)。
  同種の親を持つ子だけが対象で、Root・トップレベルは改変フローを案内して拒否する。閉じた集合のみ (上記 REST と同じ)。
- 名称・説明・本文・理由・成果物名のテキストは `KIVRA_MCP_HIERARCHY_TEXT_ENABLED=true` のときだけ運用者に返し、AI には返さない (`kivra_task_list` の title 則と同一)。
  get 系・message_list・artifact_list には `untrusted` 注意書きを付与する。run の id/status 等の機械値は常時返す。
  `modification_apply` は承認済み・Revision 一致の UPDATE のみ適用し、対象を更新する。
- 配線: `KIVRA_MCP_HIERARCHY_ENABLED=true` で `buildMcpRouteDeps(hierarchy=...)` に登録。Application.kt で Db store + Manager を組み立てる
  (`MessageService` には `DbMessageDeliveryStore`、`ModificationManager` には `DbModificationRevisionStore` を渡す)。
- 子の削除の tool は `kivra_hierarchy_activity|order|task_delete` (ORDER_MANAGE + write) で提供する。
  親→子の leaf 削除のみ。Root・トップレベル・参照残存は拒否する。自己の直接更新は改変申請→承認→適用の経路を使う。

## 外部公開 (REST)

- `HierarchyRoutes` (kivra-app): `GET/POST /api/hierarchy/activities|orders|tasks` + `GET .../{id}` +
  `GET .../{id}/children` (直接の子の列挙、READ。activities は `GET ...?parentId=` でも可) +
  `GET .../{id}/bindings` (記録済み割り当ての列挙、READ。由来監査用) +
  `PATCH /api/hierarchy/activities/{id}/operation` (種別・設定の部分更新、ORDER_MANAGE、CAS)。Task API と同じ条件 (KIVRA_AUTH_MODE 設定時) で登録し、
  未認証は 401。読み取りは READ、作成・更新は ORDER_MANAGE (403)。
- 作成 ID はサーバ採番 UUID。Bind / exec_perms は MCP と同じ JSON 形 (camelCase) で受け、範囲検証は Manager が行う。404/409/400 の対応は `Refusal` から定まる
  (NOT_FOUND→404、ALREADY_EXISTS・REVISION_MISMATCH→409、その他→400)。テキスト検証は `validatedText` (Task API と同じ)。
- 親→子の直接更新: `PATCH /api/hierarchy/activities|orders|tasks/{id}` (ORDER_MANAGE、CAS)。
  同種の親を持つ子だけが対象で、親はサーバ側で現所属から解決する (要求側の親指定は受けない)。
  Root Activity・トップレベル Order/Task は親がいないため 400 (改変フローを使う)。
  更新できるのは改変適用と同じ閉じた集合 (Activity: name/description/status、Order/Task: title/description/status)。
  Bind/exec_perms・所属・operation は対象外。自己改変は改変申請→承認→適用のまま。
- 親→子の直接削除: `DELETE /api/hierarchy/activities|orders|tasks/{id}` (ORDER_MANAGE)。
  同種の親を持つ leaf の子だけが対象で、親はサーバ側で現所属から解決する。
  Root Activity・トップレベル Order/Task は親がいないため 400。子に同種の子・他種の参照
  (Activity: 所属 Order、Order: 直下 Task・依存辺、Task: 実行 Run・依存辺) が残れば 400。
  割り当て記録は掃除する。Message・改変要求は履歴として残す。
- Message 送信・改変承認の route は `HierarchyCommsRoutes` にあり (下記)。run 記録の route は `HierarchyRunRoutes` にある:
  `POST /api/hierarchy/tasks/{id}/runs` (開始、ORDER_MANAGE) / `GET .../runs` (一覧、READ) /
  `POST /api/hierarchy/runs/{id}/finish` (終端化、ORDER_MANAGE。RUNNING からのみ) /
  `POST /api/hierarchy/runs/{id}/artifacts` (添付、ORDER_MANAGE) / `GET .../artifacts` (一覧、READ)。

## 外部公開 (REST, 通信・改変)

- `HierarchyCommsRoutes` (kivra-app):
  - `POST /api/hierarchy/messages` (ORDER_MANAGE): 送信権限 (§6.2) をサーバ側で関係解決 (`resolveMessageRelation`) して検証。未知の送受信者は 404。
    `GET /api/hierarchy/messages` (READ): `recipientKind+recipientId` または `conversationId` で最大 50 件。
  - `POST /api/hierarchy/modifications` (ORDER_MANAGE): 承認者をサーバ側で解決 (`resolveRequestApprover`)。自己改変要求のみ (要求者 = 対象)。
    Root Activity は承認不要のため要求不可 (400)。
  - `GET /api/hierarchy/modifications/{id}` (READ)、`POST .../{id}/decide` (ORDER_MANAGE、承認者本人のみ、他は 403)、
    `POST .../{id}/apply` (ORDER_MANAGE、承認済み・Revision 一致の UPDATE のみ適用)。
  - `POST /api/hierarchy/messages/{id}/acknowledge` (ORDER_MANAGE): 受信側の受領記録。未知の Message は 404、再受領は冪等に 200 (`DELIVERED`)。
- `ModificationApplier` (core): 閉じたパス集合 (Activity: name/description/status、Order/Task: title/description/status) のみ適用。
  CREATE_CHILD/DELETE・未知パスは拒否。適用後に revision を進め要求を APPLIED 化する。
- MCP の対応 tool は `message_send` / `message_list` / `message_acknowledge`、`modification_request` / `modification_get` /
  `modification_list` / `modification_decide` / `modification_apply` / `modification_revisions` (上記「外部公開 (MCP)」の権限則)。
- 名称・説明・本文・理由のテキストは TEXT flag 時のみ運用者に返し、AI には返さない。

## 依存・配送・改変履歴

- `DependencyService` (core): Order / Task 間の依存関係。両端の存在確認、自己依存の拒否、循環の拒否 (追加する辺の依存先から辿って起点に戻れば循環)。
  親子関係とは分離する (§5.1)。依存先の activity / order 一致は問わない (仕様に制限なし)。
- `MessageService` に配送記録を追加 (任意の `MessageDeliveryStore`): 送信時に QUEUED、受信側の `acknowledge` で DELIVERED。
  再受領は冪等に成功する。未知の Message は拒否。
- `ModificationManager` に履歴記録を追加 (任意の `ModificationRevisionStore`): `decide` / `markApplied` の遷移を (from, to, seq) で追記する。
- REST: `POST /api/hierarchy/orders|tasks/{id}/dependencies` (追加) + `DELETE .../dependencies` (除去、ORDER_MANAGE) +
  `GET .../dependencies` (依存先・被依存の一覧)、`GET /api/hierarchy/modifications/{id}/revisions`。
- MCP: `kivra_hierarchy_order|task_dependency_add` / `..._remove` (ORDER_MANAGE + write) / `..._list` (READ)、
  `kivra_hierarchy_modification_revisions` (READ)、`kivra_hierarchy_message_acknowledge` (ORDER_MANAGE + write、冪等)。

## polling 駆動
- `HierarchyPoller` (kivra-app): `KIVRA_HIERARCHY_POLL_ENABLED=true` で起動し、固定間隔 (`KIVRA_HIERARCHY_POLL_INTERVAL_SECONDS`、既定 60s、5〜3600) で
  ACTIVE かつ `operation.kind == polling` の Activity のうち、前回実行から有効間隔が経過したものだけを `OperationController.execute` する。
- 有効間隔は `operation.config["intervalSeconds"]` (秒)。5〜3600 の整数のとき採用し、未設定・不正時は poller の固定間隔に倒す
  (不正値は warn ログ。5 秒未満の busy-loop には絶対にしない)。拒否された実行はスケジュールを進めない (次 tick で再試行)。
- `operation.config` は `hierarchy_activities.operation_config` (JSON) に永続化済み。設定は activity 作成時に受け付ける:
  REST `operationConfig` (camelCase)、MCP `operation_config` (snake_case)。キー・値は validatedText (256 文字)、50 項目まで。
- 作成後の変更は `PATCH /api/hierarchy/activities/{id}/operation` (REST) / `kivra_hierarchy_activity_operation_update` (MCP) で受け付ける
  (ORDER_MANAGE)。種別・設定は省略可 (省略側は現状維持、両方省略は 400)。`expectedRevision` の CAS 付きで更新後に revision を +1 する。
  対象の自己改変ではなく Control Plane の運転調整のため親の承認は要さない (RevocationService と同じ整理)。
- polling の振る舞い本体は controller に登録されたハンドラであり、未登録なら拒否として記録して次に進む (fail-closed)。本番配線は `OperationController()` (noop/manual/reactive のみ) のため、
  polling Activity は現状すべて拒否される。振る舞いの実装が揃ってから interval を有効化する。
- Store への `all()` / `ofActivity()` 追加 (REST 一覧と poller の走査用)。
- ai-scheduler 連携: `HierarchyScheduleTrigger` (`ScheduleTriggerSink`) が外部 wake-up で同一 poller の `tick()` を回す (tick は冪等)。
  Application.kt では scheduler 有効時に `<env>-hierarchy-poll` job を ai-scheduler に登録する (cron は orchestrator tick と同じ)。
- 配送 (callback 受け口): `POST /api/scheduler/callback` が ai-scheduler からの発火を受け、job 名で配線済み sink
  (orchestrator tick / hierarchy-poll。reaper は local Reaper 未配線のため 404) に振り分ける。
  認証は共有シークレット (`X-Kivra-Scheduler-Secret` vs `KIVRA_SCHEDULER_CALLBACK_SECRET`、定数時間比較)。
  未設定時は 503 で拒否する (fail-closed)。at-least-once 配送は `ScheduleTriggerHandler` が `(jobId, scheduledAt)` で重複排除する:
  accepted/duplicate/not_started は 200、held_unknown は 409、stale/far-future は 400。
  `SchedulePoller` の poll ループは未配線 (callback retry が再配送を担う)。
  (orchestrator tick / reaper の job 登録は従来通り)。

## 受入 (§10 動作例)

- `HierarchyScenarioTest` (core): AI Activity の問題発見→調査 Order→調査 Task→Task/Order の報告→修正 Order→実装 Task→範囲内実行→完了・成果物、
  および自己改変の申請→承認→適用の全工程を Manager 層で通す。exkes 実行は除く。

## 暫定事項 (仕様 §13 未確定のため)

- ActivityStatus / OrderStatus / MessageType の値は最小の暫定値。Activity・Order の遷移表は確定済み (上記)。
  TaskStatus は実行イベント駆動で確定済み (PENDING→RUNNING→COMPLETED/FAILED/CANCELLED、再実行で RUNNING に戻る)。
- Task の改変権限は確定済み (2026-12-09。Activity/Order と同型): 子は親 Task が `updateChild` で改変 (CAS 付き、付け替え不可)、
  自己改変は `updateSelf` で親の承認が必須。承認者は親 Task、トップレベル Task は所属 Order。
  適用は `ModificationApplier` の閉じたパス集合 (title/description/status)。永続化は V71 (`revision` 列)。
- Task の子への Exec 委譲は確定済み (2026-12-09): 子の Exec は親の部分集合 (`checkTaskChildExecAssignment`) かつ Order の Domain 範囲内。
  割り当て元は親 Task (`TASK_TO_CHILD_EXEC`) として記録し、失効は親子関係を辿って連鎖する。Task が Bind Perm (Domain/Scoped) を
  持つことはない (Activity/Order のみ)。`createChild` の検証はこの Exec 範囲に留める。
- Domain / Scoped の包含関係は未確定のため、`covers` は同一 resource かつ actions 部分集合かつ付与側制約 ⊆ 要求側制約で判定する。
- Store はテスト用のインメモリ実装に加え、kivra-app 側に Exposed 永続化 (`DbActivityStore` 等 + Flyway V68・V69) を実装済み。
  未確定なのは値域 (status 等の暫定値) と振る舞い本体であり、永続化の仕組み自体は後続ではない。
- Operation の種類は定義済み (`noop` / `manual` / `polling` / `reactive` / `Custom`)。`polling` は内部ポーラで駆動する。
  `intervalSeconds` は作成・更新時に検証し (5〜3600 の整数。2026-12-09 に確定)、範囲外・非数値は拒否する。
  実行側は従来通り、不正な既存値を既定間隔へ倒して warn する (防御の多層化)。
  未確定のため暫定なのは `manual` / `reactive` の振る舞い本体、scheduler callback 配送、Activity 実行方式 (常駐/イベント/定期) の詳細であり、
  `OperationDefinition` は kind + config のみを持つ。

## 全体設計仕様 (2026-12-09) との照合

- 位置づけ: 全体仕様 §3〜§9 のうち階層構造・改変権限・通信範囲・Perm の名称と分類は確定仕様。
  Bind ルール・技術スタック・DB・API・UI・ロードマップは設計案。以下は 2026-12-09 時点の照合。

### 一致 (確定仕様どおり)

- Activity Type USER/AI/SYSTEM の混在・Activity/Operation 分離 (§4.1〜§4.2): `ActivityType` / `ActivityOperation` / `OperationDefinition` で実装。
- Root Operation (§4.3): `isRoot = parentId == null`、自己改変の承認免除 (`needsApprovalForActivitySelfModification`)、
  Exec 不可・Bind のみ保持は型 (`BindPermHolder` のみ実装) で分離。Root も Control Plane の検証に従う点は `Rules` の fail-closed と一致。
- Activity の管理能力 (§4.4): `canManageChildActivity` / `canActivityModifyOwnOrder` で実装。外部リソース直接操作は Port を持たないことで禁止。
- Order の単一 Activity 所属・子は親と同一 Activity (§5.1): `checkChildOrderSameActivity` で強制。
- Order の管理主体 (§19): 所属 Activity の `ActivityType` (USER/AI/SYSTEM) に従う (`managingType`)。AI・User・System の区別は
  Order 側の別項目ではなく所属関係で定まる (作成・改変・承認は所属 Activity のみが行うため)。所属不明時は null (fail-closed)。
- Order 自己改変は例外なく承認 (§5.3, §9.1): `needsApprovalForOrderSelfModification() = true`。
  承認者は Activity 直下→所属 Activity、Order 直下→親 Order (`resolveSelfModificationApprover` / `resolveRequestApprover`) で全体仕様 §5.3 通り。
- Task の親子と依存分離 (§6.1 相当): `Dependencies.kt` + V69 で親子 FK と依存テーブルを分離。
- Message トポロジー (§7.1〜§7.2): `canSendMessage` + `resolveMessageRelation` が Network 型 (Activity) / ドメイン限定 (Order) / ツリー型 (Task) を実装。
  Order→子 Task 送信は全体仕様の設計案注記 (※) 通りに存置し、双方向成立用とする。
- Perm 分類 (§8.1〜§8.2): `ExecPerm` / `DomainBindPerm` / `ScopedBindPerm` を型分離。Activity/Order は `BindPermHolder` のみ、Task は `ExecPermHolder` のみ。
  Bind を Exec として行使する経路は無い。
- Bind ルール案 (§8.3): `checkBindAssignment` の分岐 (`ACTIVITY_TO_CHILD_*` / `ACTIVITY_TO_OWN_ORDER_*` / `ORDER_TO_CHILD_*` / `ORDER_TO_OWN_TASK_EXEC`) は
  全体仕様表と一致。全体仕様側では設計案扱いのため、本実装も暫定採用として `covers` 判定 (同一 resource・actions 部分集合・付与側制約 ⊆ 要求側制約) に留める。
  `TASK_TO_CHILD_EXEC` (親 Task の部分集合委譲) と `ROOT_BOOTSTRAP` (創世記録) は確定仕様として追加し、`grant` 経路では拒否する。
- Bind holder の一貫性 (§19): 確定・実装済み (2026-12-09)。同一ホルダーの Scoped は Domain の部分集合でなければならず、
  Activity/Order の作成・改変時に `checkBindConsistency` で検証する。違反は `INVALID_MODIFICATION` で拒否し、何も書かない。
- 失効カスケード・上限突破不可 (§8.6): `PermissionManager.revokeDetailed` + `RevocationService` で派生連鎖失効と巻き戻し。Message・自己改変による上限突破は検証層で拒否。
- 自己改変フロー・Revision 紐付け (§9.2〜§9.4): `ModificationRequest(expectedRevision)` + `checkModificationRevision` + `ModificationApplier`
  (閉じたパス集合のみ適用: Activity name/description/status、Order/Task title/description/status) で実装。

### 乖離・暫定 (全体仕様 §19 に対応)

- Task の改変権限・Revision・子への Exec 委譲: 確定・実装済み (2026-12-09、V71、`TASK_TO_CHILD_EXEC`)。
  残る未確定は Domain/Scoped 間の割り当て規則の詳細と、Task への Bind Perm 付与の要否 (現方針は付与しない) のみ。
- ライフサイクル: Task は確定・実装済み (2026-12-09。最新の実行イベントを反映、再実行で再開)。
  Activity / Order も確定・実装済み (2026-12-10。状態遷移表を `checkActivityStatusTransition` / `checkOrderStatusTransition` で強制)。
  Activity: ACTIVE↔SUSPENDED・→ARCHIVED (ARCHIVED は終端)。Order: OPEN→IN_PROGRESS→COMPLETED/CANCELLED・OPEN→CANCELLED (終端あり、スキップ不可)。
- `covers`: 同一 resource・actions 部分集合・付与側制約 ⊆ 要求側制約で判定する。
  加えて holder の一貫性 (Scoped ⊆ Domain) を `checkBindConsistency` で作成・改変時に強制する (2026-12-09 に確定)。
- Root の初期権限の発行元: 確定・実装済み (2026-12-09)。Root に親はいないため検証対象がなく、
  作成を許可された運営者 (ORDER_MANAGE) の主張を `ROOT_BOOTSTRAP` の自己辺 (granter = target = Root) として記録する。
  発行元は最初のブートストラップ操作であり、単一 Root 制約 (§2) により後から差し替えはできない。
  自己辺の失効はカスケード均一適用により全体に及ぶ。`grant` 経路での付与は不可。
- 権限失効の実行中 Run への反映: 確定・実装済み (2026-12-09)。巻き戻しで権限を失った Task の RUNNING の Run を CANCELLED で閉じる。
  残る未確定は実行基盤 (exkes) 側の強制停止連携のみ (hierarchy Run は状態遷移のみで、外部プロセスの kill は行わない)。
- 技術スタック: 全体仕様案の Spring Boot / React / NATS JetStream に対し、実装は Ktor / Compose Multiplatform Wasm / ai-scheduler 駆動。
  MariaDB + Flyway・OIDC・Kubernetes・OpenBao/Qorynth 方針は一致。テーブル名は `hierarchy_*` prefix 付きで §15 案を具体化 (V68・V69・V70)。
- UI: 全体仕様 §13 の Control Center 構想に対し、現状は最小 UI + API 先行。対応付け・差分は `19-control-center-ui.md` に維持し、本書では重複させない。
- Operation 種類: `noop` / `manual` / `polling` / `reactive` / `Custom` を定義し、未知・未配線は fail-closed で拒否する。
  polling の `intervalSeconds` は作成・更新時に検証する (5〜3600 の整数。2026-12-09 に確定)。
  残る未確定は `manual` / `reactive` の振る舞い本体、scheduler callback 配送、Activity 実行方式 (常駐/イベント/定期) の詳細。
