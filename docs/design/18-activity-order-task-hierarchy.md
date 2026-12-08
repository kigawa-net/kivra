# 18. Activity / Order / Task 階層 (基本設計仕様の実装)

- 対応: 基本設計仕様 §1〜§9 (Activity・Order・Task・Run・Artifact・Message・Perm・Modification、Control Plane の管理層)
- 状態: 実装中 (kivra-core の純粋ドメインモデルのみ)
- 日付: 2026-12-08

## 実装場所

`kivra-core/src/main/kotlin/net/kigawa/kivra/core/hierarchy/`

| ファイル | 内容 | 仕様 |
|---|---|---|
| `Ids.kt` | ActivityId / OrderId / TaskId / TaskRunId / ArtifactId / MessageId / ConversationId / ModificationRequestId | §3.5 §4.4 §5.3 §6.3 §8.3 |
| `Activity.kt` | ActivityType / ActivityStatus(暫定) / Activity / ActivityOperation / OperationDefinition | §3 |
| `Order.kt` | OrderStatus(暫定) / Order | §4 |
| `Task.kt` | TaskStatus(暫定) / Task / TaskRun / Artifact | §5 §1 |
| `Perm.kt` | ExecPerm / BindPerm / DomainBindPerm / ScopedBindPerm / covers | §7 |
| `Message.kt` | EntityRef / MessageType / Message | §6 |
| `Modification.kt` | ModificationStatus / Modification / ModificationRequest / 承認者解決 | §8 |
| `Rules.kt` | 管理権限・送信権限・割当検証・Revision 検証の純粋関数 | §3.4 §4.2 §6.2 §7.3 §8.1 §8.3 |
| `Stores.kt` | Store 契約 + インメモリ実装 (永続化は後続) | §9 |
| `Managers.kt` | ActivityManager / OrderManager / TaskManager / MessageService / ModificationManager | §9 |
| `PermissionManager.kt` | Binding 記録・失効カスケード (`revokeDetailed`) | §7.6 |
| `Runs.kt` | `TaskRunStore` / `ArtifactStore` + `TaskRunManager` (start/finish/attachArtifact) | §1 |
| `Revocation.kt` | `RevocationService`: 失効時のエンティティ側巻き戻し (revision 進行) | §7.6 |
| `Operations.kt` | `OperationKind` (noop/manual/polling/reactive/custom)・`OperationController` | §3.2 |
| `ModificationApplier.kt` | 承認済み改変の適用 (閉じたパス集合、revision 進行、要求 APPLIED 化) | §8 |
| `Dependencies.kt` | 依存関係・配送状態・改変履歴のモデルと `DependencyService` | §5.1 §6.3 §8 |

## 他概念との区別

- `hierarchy.TaskId` は Kivra 内部の Task 階層の ID。`core.TaskId` (fusha-task 参照 `fusha:{env}:{id}`) とは別物。
- `hierarchy.TaskRunId` は Task の個別実行。`core.RunId` (DevelopmentRun) とは別物。

## 永続化 (V73・V74)

- マイグレーション: `V73__hierarchy.sql` (§11 のテーブル群、すべて新規 = expand-only)。
  - `hierarchy_activities` / `hierarchy_orders` (各々自己参照 parent FK + activity FK) / `hierarchy_tasks` (order FK + 自己参照 parent FK) /
    `hierarchy_task_runs` / `hierarchy_artifacts` / `hierarchy_messages` / `hierarchy_modification_requests` /
    `hierarchy_permission_bindings` (割当記録 §7.6、AUTO_INCREMENT)。
  - ID は不透明文字列 (VARCHAR(64))。権限集合・acceptance criteria・operation config は JSON text。
  - 時刻は DATETIME(6) UTC (V38 と同じ)。H2 は四捨五入、アプリ側は切り捨てのため、時刻の完全一致 assert は避ける。
- `V74__hierarchy_deps_deliveries_revisions.sql`: `hierarchy_order_dependencies` / `hierarchy_task_dependencies` (親子と分離 §5.1)、
  `hierarchy_message_deliveries` (非同期配送状態 §6.3)、`hierarchy_modification_revisions` (決定履歴 §8)。
- Exposed 対応: `kivra-app/.../db/HierarchyTables.kt`。
- Store 実装: `kivra-app/.../db/HierarchyStores.kt` (`DbActivityStore` 等、core の Store 契約を実装。`put` は upsert、revision 管理は Manager 側)。
- `DbOrderDependencyStore` / `DbTaskDependencyStore` (重複は拒否せず false を返す: 呼び出し側が ALREADY_EXISTS を判定する)、
  `DbMessageDeliveryStore`、`DbModificationRevisionStore` (seq は要求内で採番)。
- テスト: `HierarchyDbTest` (round trip + Manager 経由の revision CAS + message/modification + binding 記録と失効カスケード + 巻き戻し永続化 + run/artifact + 依存・配送・履歴)。
  - MigrationChainTest の `MIGRATION_FILES` / `EXPECTED_APPLIED_VERSIONS` に V73・V74 を追加。
- `TaskRunManager` (core) と `DbTaskRunStore` / `DbArtifactStore` (kivra-app): Task 存在確認つきの run 開始、RUNNING からのみ終端状態へ (`WRONG_STATUS` 拒否で二重完了防止)、run 存在確認つきの artifact 添付。
  Task 自体の状態遷移は行わない (§13 未確定)。時刻は DATETIME(6) で micros 精度に丸まる。

## 権限割り当て管理

- `PermissionManager` (core): `grant` は `checkBindAssignment` (§7.3) を通過した割り当てだけを `BindingStore` に記録 (§7.6 割り当て元の記録)。
  範囲超過は拒否し、何も記録しない。
- `revoke` は失効カスケード (§7.6): granter -> target の直接割り当てを消し、target が付与者となった割り当てを再帰的に消す。返値は消した件数。
  `revokeDetailed` は消した割り当ての一覧を返し、巻き戻しに使う。
- `DbBindingStore` (kivra-app): `hierarchy_permission_bindings` への永続化 (AUTO_INCREMENT の id 採番)。
- `RevocationService` (core): 失効カスケードで消した割り当てごとに、対象エンティティの権限集合から該当 Exec Perm を除去して書き戻す。
  空になった Bind 項目は除去する。Activity / Order は revision を進める。Control Plane の安全動作であり対象の自己改変ではないため、
  親の承認は要さない (設計判断。§8.1 の自己改変とは別経路)。

## Operation の種類

- `OperationKind` (core): `noop` (テスト/プレースホルダ) / `manual` (人間駆動) / `polling` (定期実行、間隔は config の `intervalSeconds`) /
  `reactive` (Message 駆動) / `Custom` (拡張用)。`parse` で `OperationDefinition.kind` と相互変換する。
- `OperationController` (core): ハンドラ表で解決して `execute` / `onMessage` を実行する。未知の種類・未配線・ハンドラ例外は
  `UNKNOWN_OPERATION` で拒否 (fail-closed)。`NoopActivityOperation` を標準添付する。
- `manual` / `polling` / `reactive` の振る舞い本体 (Scheduler 駆動、Message キュー) は未配線のため、現状は種類の定義と拒否則のみ。

## 外部公開 (MCP)

- `McpHierarchyTools` (kivra-app): 読み取りは `activity_get` / `order_get` / `task_get` / `message_list` /
  `order_dependency_list` / `task_dependency_list` / `modification_revisions` / `run_list` / `artifact_list` /
  `activity_children` / `order_children` / `task_children` (READ + `kivra.hierarchy.read`)。
  書き込みは `{activity,order,task}_create` / `message_send` / `message_acknowledge` / `modification_request` /
  `modification_decide` / `modification_apply` / `{order,task}_dependency_add` / `run_start` / `run_finish` / `artifact_attach`
  (ORDER_MANAGE + `kivra.hierarchy.write`、MCP write switch が on のときのみ登録)。
- 作成 ID はサーバ採番 UUID。`order_create` / `activity_create` は `domain_binds` / `scoped_binds` を受け、Task の Exec は Order の Domain 範囲で検証する (§7.3)。
- 名称・説明・本文・理由・成果物名のテキストは `KIVRA_MCP_HIERARCHY_TEXT_ENABLED=true` のときだけ運用者に返し、AI には返さない (`kivra_task_list` の title 則と同一)。
  get 系・message_list・artifact_list には `untrusted` 注意書きを付与する。run の id/status 等の機械値は常時返す。
  `modification_apply` は承認済み・Revision 一致の UPDATE のみ適用し、対象を更新する。
- 配線: `KIVRA_MCP_HIERARCHY_ENABLED=true` で `buildMcpRouteDeps(hierarchy=...)` に登録。Application.kt で Db store + Manager を組み立てる
  (`MessageService` には `DbMessageDeliveryStore`、`ModificationManager` には `DbModificationRevisionStore` を渡す)。
- 子の更新・削除の tool は未提供 (get/create/list の垂直スライス。更新は改変申請→承認→適用の経路を使う)。

## 外部公開 (REST)

- `HierarchyRoutes` (kivra-app): `GET/POST /api/hierarchy/activities|orders|tasks` + `GET .../{id}`。Task API と同じ条件 (KIVRA_AUTH_MODE 設定時) で登録し、
  未認証は 401。読み取りは READ、作成は ORDER_MANAGE (403)。
- 作成 ID はサーバ採番 UUID。Bind / exec_perms は MCP と同じ JSON 形 (camelCase) で受け、範囲検証は Manager が行う。404/409/400 の対応は `Refusal` から定まる
  (NOT_FOUND→404、ALREADY_EXISTS→409、その他→400)。テキスト検証は `validatedText` (Task API と同じ)。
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
- `ModificationApplier` (core): 閉じたパス集合 (Activity: name/description/status、Order: title/description/status) のみ適用。
  Task 対象・CREATE_CHILD/DELETE・未知パスは拒否。適用後に revision を進め要求を APPLIED 化する。
- MCP の対応 tool は `message_send` / `message_list` / `message_acknowledge`、`modification_request` / `modification_decide` /
  `modification_apply` / `modification_revisions` (上記「外部公開 (MCP)」の権限則)。
- 名称・説明・本文・理由のテキストは TEXT flag 時のみ運用者に返し、AI には返さない。

## 依存・配送・改変履歴

- `DependencyService` (core): Order / Task 間の依存関係。両端の存在確認、自己依存の拒否、循環の拒否 (追加する辺の依存先から辿って起点に戻れば循環)。
  親子関係とは分離する (§5.1)。依存先の activity / order 一致は問わない (仕様に制限なし)。
- `MessageService` に配送記録を追加 (任意の `MessageDeliveryStore`): 送信時に QUEUED、受信側の `acknowledge` で DELIVERED。
  再受領は冪等に成功する。未知の Message は拒否。
- `ModificationManager` に履歴記録を追加 (任意の `ModificationRevisionStore`): `decide` / `markApplied` の遷移を (from, to, seq) で追記する。
- REST: `POST /api/hierarchy/orders|tasks/{id}/dependencies` + `GET .../dependencies` (依存先・被依存の一覧)、
  `GET /api/hierarchy/modifications/{id}/revisions`。
- MCP: `kivra_hierarchy_order|task_dependency_add` (ORDER_MANAGE + write) / `..._list` (READ)、
  `kivra_hierarchy_modification_revisions` (READ)、`kivra_hierarchy_message_acknowledge` (ORDER_MANAGE + write、冪等)。

## polling 駆動
- `HierarchyPoller` (kivra-app): `KIVRA_HIERARCHY_POLL_ENABLED=true` で起動し、固定間隔 (`KIVRA_HIERARCHY_POLL_INTERVAL_SECONDS`、既定 60s、5〜3600) で
  ACTIVE かつ `operation.kind == polling` の Activity のうち、前回実行から有効間隔が経過したものだけを `OperationController.execute` する。
- 有効間隔は `operation.config["intervalSeconds"]` (秒)。5〜3600 の整数のとき採用し、未設定・不正時は poller の固定間隔に倒す
  (不正値は warn ログ。5 秒未満の busy-loop には絶対にしない)。拒否された実行はスケジュールを進めない (次 tick で再試行)。
- `operation.config` は `hierarchy_activities.operation_config` (JSON) に永続化済み。設定は activity 作成時に受け付ける:
  REST `operationConfig` (camelCase)、MCP `operation_config` (snake_case)。キー・値は validatedText (256 文字)、50 項目まで。
  作成後の変更手段は未提供 (get/create の垂直スライス)。
- polling の振る舞い本体は controller に登録されたハンドラであり、未登録なら拒否として記録して次に進む (fail-closed)。本番配線は `OperationController()` (noop/manual/reactive のみ) のため、
  polling Activity は現状すべて拒否される。振る舞いの実装が揃ってから interval を有効化する。
- Store への `all()` / `ofActivity()` 追加 (REST 一覧と poller の走査用)。
- ai-scheduler 連携: `HierarchyScheduleTrigger` (`ScheduleTriggerSink`) が外部 wake-up で同一 poller の `tick()` を回す (tick は冪等)。
  Application.kt では scheduler 有効時に `<env>-hierarchy-poll` job を ai-scheduler に登録する (cron は orchestrator tick と同じ)。
  配送経路 (callback 受け口 / `SchedulePoller` の poll ループ) は未配線であり、内部 `HierarchyPoller` が当面の駆動を担う。
  (orchestrator tick / reaper と同じく、現段階は job 登録のみが配線済み)。

## 受入 (§10 動作例)

- `HierarchyScenarioTest` (core): AI Activity の問題発見→調査 Order→調査 Task→Task/Order の報告→修正 Order→実装 Task→範囲内実行→完了・成果物、
  および自己改変の申請→承認→適用の全工程を Manager 層で通す。exkes 実行は除く。

## 暫定事項 (仕様 §13 未確定のため)

- ActivityStatus / OrderStatus / TaskStatus / MessageType の値は最小の暫定値。ライフサイクル確定後に置換する。
- Task に Revision は無い (仕様 §5.3 に定義なし)。`TaskManager.update` は存在確認のみの置換。
- Task の子改変権限・Bind 可否は未確定のため、`createChild` は構造と Exec 範囲のみ検証。
- Domain / Scoped の包含関係は未確定のため、`covers` は同一 resource かつ actions 部分集合かつ付与側制約 ⊆ 要求側制約で判定する。
- Store はインメモリ。§11 の永続化 (activities / orders / tasks / messages / permissions / modification_requests 等) は後続 (Flyway + Exposed は kivra-app 側)。
- Operation の種類 (Root 以外)・Activity 実行方式 (常駐/イベント/定期) は未確定のため、`OperationDefinition` は kind + config のみ。
