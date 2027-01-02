# 18. Activity / Order / Task 階層 (基本設計仕様の実装)

- 対応: 基本設計仕様 §1〜§11 (Activity・Order・Task・Run・Artifact・Message・Perm・Modification・管理層・動作例・永続化。§13 未確定事項は暫定値で対応)
- 上位仕様: Kivra 全体設計仕様 (2026-12-09) §1〜§11・§20 を正本とし、本書はその実装記録。全体仕様で確定とされた階層構造・改変権限・通信範囲・Perm名称分類に準拠する
- 状態: 実装中 (kivra-core の純粋ドメインモデル + kivra-app の永続化・REST・MCP・poller)
- 日付: 2026-12-08 (2026-12-09 に全体仕様との照合、2026-12-19 に仕様判断7件を確定)

## 仕様判断の確定 (2026-12-19)

| # | 項目 | 判断 |
|---|---|---|
| 1 | CREATE_CHILD | JSON形式を採用。`parentId` / `activityId` / `orderId` は改変対象からサーバー側で導出し、要求には含めない。親種別ごとの固定スキーマ。子の生成と検証は通常の作成処理と共通化。子 Task への Exec 付与は Order のみ (親 Task は行わない) |
| 2 | manual / reactive | 未登録のハンドラは拒否 (fail-closed)。ハンドラ登録 (`OperationController` への注入) が唯一の拡張点であり、コアは `PassiveActivityOperation` (何もしない) を標準添付する。振る舞いはコアの種別定義ではなく配線で与える。reactive の標準配線は到着時の受領記録 (`ReactiveAcknowledgeOperation`、2027-01-02 確定)。manual は passive のまま (人間の駆動で、明示実行口は駆動の成否のみ返す) |
| 3 | Domain / Scoped Bind | 独立した権限集合。Scoped ⊆ Domain の制約なし。自身の Domain と Scoped の相互変換も不可。Domain は自身の管理領域での割当、Scoped は子の管理主体への引き継ぎを意味する |
| 4 | Task への Bind Perm | 付与しない (Exec のみ) |
| 5 | 予算上限 | Activity 単位のみ。Order・Task は消費額の集計のみ可、上限は持たない |
| 6 | exkes 強制停止 | 停止要求と停止完了を区別。RUNNING → CANCELLING → (exkes 停止確認) → CANCELLED。停止失敗は再試行と通知。権限失効後は新規の権限利用を拒否。exkes アダプタは実装済み (`KIVRA_EXKES_BASE_URL` 設定時。未設定は未連携) |
| 7 | Message の gapless seq | 不要。配送確認・再配送・重複排除は必要 (実装済み) |
| 8 | 値域 | ActivityStatus = ACTIVE / SUSPENDED / ARCHIVED、OrderStatus = OPEN / IN_PROGRESS / COMPLETED / CANCELLED、MessageType = INFO_SHARE / QUESTION / RESPONSE / REQUEST / PROPOSAL / REPORT / NOTIFY (§6.3 の 7 用途)。値の追加は将来の仕様変更として扱う |
| 9 | polling の振る舞い本体 | 未配線を維持 (fail-closed、2027-01-02 確定)。既定 controller は polling のハンドラを持たず、polling Activity は実行を拒否されスケジュールも進めない。業務振る舞いは配線 (`OperationController` の handlers 登録) で与える |
| 10 | 更新・削除に伴う自動巻き戻し | 不要 (2027-01-02 確定)。更新は権限集合を変更しない (UPDATE の閉じたパスは name/description/status、権限変更は grant/revoke 専用)。削除は削除ガード (子・所属・参照が残れば削除不可。直接削除は `canDelete*Child`、自己削除は `ModificationApplier` の同等ガード) により削除対象が granter の割当は残らず、target 側の割当は `purgeEntity` が消す (対象自身も消えるため巻き戻し先がない)。standalone grant の対象も階層の子・直下・own に限られガードと整合する |

- `TASK_TO_CHILD_EXEC` (親 Task → 子 Task の Exec 委譲) は #1 に従い完全廃止 (2026-12-19)。通常の `createChild` 経路も含む。
  子 Task の Exec 付与は Order (`ORDER_TO_OWN_TASK_EXEC`) のみが行う。
- 変更対象 (コード、2026-12-19 に実施済み):
  - `BindAssignment.TASK_TO_CHILD_EXEC` の廃止と `checkBindAssignment` の該当分岐・`checkTaskChildExecAssignment` の削除。
    `TaskManager.createChild` の記録を `ORDER_TO_OWN_TASK_EXEC` (granter は Order) に統一し、`GrantService` / `RevocationService` の連鎖からも除外。
    既存データは dev 未適用 (V70+ 未デプロイ) のため影響なし。
  - `checkBindConsistency` (Scoped ⊆ Domain) の廃止: Activity/Order の作成・改変・standalone 付与の検証から外す。
  - `TaskRunStatus` に `CANCELLING` を追加し、`TaskRunManager` に停止要求 (`RUNNING → CANCELLING`) と停止確認 (`CANCELLING → CANCELLED`) を追加。
    `finish(CANCELLED)` を RUNNING から直接不可にし、`RevocationService` は停止要求を出して `CANCELLING` にする。停止確認は exkes 連携 (別途) のポートを待つ。
  - `ModificationApplier` の `CREATE_CHILD` 適用 (JSON payload、サーバー側 ID 導出、通常作成との検証共通化)。
  - exkes 停止連携の port (`RunStop.kt`: `RunStopPort` / `StopDispatch` / `StopConfirm` / `StopDispatchPolicy` / `RunStopNotifier`)
    と呼び出し側 (`HierarchyRunStopService`)。REST・MCP・revoke の3経路に配線 (2026-12-19)。
    exkes アダプタ (`ExkesRunStopPort`、`kivra-run-<runId>` の Workspace / Runtime を停止・観測) を 2026-12-25 に追加
    (`KIVRA_EXKES_BASE_URL` 設定時のみ接続。未設定は既定の `RunStopPort.None`)。

## 実装場所

`kivra-core/src/main/kotlin/net/kigawa/kivra/core/hierarchy/`

| ファイル | 内容 | 仕様 |
|---|---|---|
| `Ids.kt` | ActivityId / OrderId / TaskId / TaskRunId / ArtifactId / MessageId / ConversationId / ModificationRequestId | §3.5 §4.4 §5.3 §6.3 §8.3 |
| `Activity.kt` | ActivityType / ActivityStatus (値域・遷移表は確定) / Activity / ActivityOperation / OperationDefinition | §3 |
| `Order.kt` | OrderStatus (値域・遷移表は確定) / Order | §4 |
| `Task.kt` | TaskStatus(実行イベント駆動で確定) / Task / TaskRun / Artifact | §5 §1 |
| `Perm.kt` | ExecPerm / BindPerm / DomainBindPerm / ScopedBindPerm / covers | §7 |
| `Message.kt` | EntityRef / MessageType / Message | §6 |
| `Modification.kt` | ModificationStatus / Modification / ModificationRequest / 承認者解決 | §8 |
| `Rules.kt` | 管理権限・送信権限・割当検証・Revision 検証の純粋関数 | §3.4 §4.2 §6.2 §7.3 §8.1 §8.3 |
| `Stores.kt` | Store 契約 + インメモリ実装 (永続化は kivra-app 側 Exposed) | §9 |
| `Managers.kt` | ActivityManager / OrderManager / TaskManager / MessageService / ModificationManager | §9 |
| `PermissionManager.kt` | Binding 記録・失効カスケード (`revokeDetailed`) | §7.6 |
| `Grants.kt` | 作成後 standalone 付与 (`GrantService`: 範囲検証・書き戻し・記録。ROOT_BOOTSTRAP は拒否。TASK_TO_CHILD_EXEC は 2026-12-19 に廃止) | §7 |
| `Runs.kt` | `TaskRunStore` / `ArtifactStore` + `TaskRunManager` (start/finish/attachArtifact。Task 状態は最新の実行イベントを反映) | §1 |
| `Revocation.kt` | `RevocationService`: 失効時の巻き戻し (revision 進行) と実行中 Run の停止要求 (CANCELLING) | §7.6 |
| `Operations.kt` | `OperationKind` (noop/manual/polling/reactive/custom)・`OperationController` | §3.2 |
| `ModificationApplier.kt` | 承認済み改変の適用 (閉じたパス集合、revision 進行、要求 APPLIED 化) | §8 |
| `Dependencies.kt` | 依存関係・配送状態・改変履歴のモデルと `DependencyService` | §5.1 §6.3 §8 |

## 他概念との区別

- `hierarchy.TaskId` は Kivra 内部の Task 階層の ID。`core.TaskId` (fusha-task 参照 `fusha:{env}:{id}`) とは別物。
- `hierarchy.TaskRunId` は Task の個別実行。`core.RunId` (DevelopmentRun) とは別物。

## 永続化 (V73・V74 + V78・V79)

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
  - MigrationChainTest の `MIGRATION_FILES` / `EXPECTED_APPLIED_VERSIONS` に V73・V74 (main が V68・V69 を振り直し済み) と V78・V79・V80・V81 を追加。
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
  `ORDER_TO_CHILD_*` (子 Order) / `ORDER_TO_OWN_TASK_EXEC` (直下 Task と子 Task、granter は Order)。空集合は何も残さない。本番配線 (`Application.kt`) では
  `DbBindingStore` を渡す。`TASK_TO_CHILD_EXEC` は 2026-12-19 に完全廃止 (子 Task の付与は Order のみ)。
  Domain Bind と Scoped Bind は独立した権限集合 (2026-12-19 確定)。Scoped ⊆ Domain の制約は設けない (`checkBindConsistency` 廃止)。
  Order / Activity の Bind は operator 指定を verbatim 保存。
  Root の初期権限は検証対象 (親) がないため、作成を許可された運営者 (ORDER_MANAGE) の主張を
  `ROOT_BOOTSTRAP` の自己辺として記録する (発行元は最初のブートストラップ操作。2026-12-09 に確定)。
- 読み出し: 記録した割り当ては `GET /api/hierarchy/activities|orders|tasks/{id}/bindings` (REST) /
  `kivra_hierarchy_activity|order|task_binding_list` (MCP) で列挙する (READ)。由来監査用。exec 権限は機械値として常時返す。
  応答には付与元 (`granter`)・付与先 (`target`)・割当種別・exec 権限 (resource/actions/constraints) を含める。
  REST は `?role=granter` でそのエンティティが付与元の割当 (委譲先) を返す (2026-12-25、UI Permissions タブ用)。
- 失効影響のプレビュー (2026-12-27): `GET /api/hierarchy/bindings/impact?granterKind=&granterId=&targetKind=&targetId=` (READ) が
  `RevocationService.preview` を返す。`PermissionManager.revokeImpact` は `revokeDetailed` と同じ走査を変更なしで行い、
  失効件数・巻き戻し対象 (`stripped`)・停止対象の RUNNING Run (`stoppedRuns`) を返す。UI の Permissions タブが各行に表示する。
- 失効: `DELETE /api/hierarchy/bindings` (REST) / `kivra_hierarchy_binding_revoke` (MCP、ORDER_MANAGE + write) が
  granter -> target の割り当てを消し、派生を連鎖失効させ、対象エンティティの権限集合を巻き戻す (`RevocationService`)。
  巻き戻しで権限を失った Task の実行中 (RUNNING) の Run には停止要求を出し `CANCELLING` にする (2026-12-19)。
  停止完了 (`CANCELLED`) は exkes の停止確認後 (連携は別途)。応答の `stoppedRuns` / `stopped_runs` に返す。
  Control Plane の安全動作であり対象の自己改変ではないため親の承認は要さない。対応する割り当てが無ければ 404。
- `revoke` は失効カスケード (§7.6): granter -> target の直接割り当てを消し、target が付与者となった割り当てを再帰的に消す。返値は消した件数。
  Task は付与者にならない (2026-12-19) のため、Order の失効は Order→Task の直接エッジに留まる (親 Task を経る連鎖は無い)。
  `revokeDetailed` は消した割り当ての一覧を返し、巻き戻しに使う。明示失効は REST `DELETE /api/hierarchy/bindings` と
  MCP `kivra_hierarchy_binding_revoke` で配線済み。更新・削除に伴う自動巻き戻しは不要と確定 (2027-01-02、確定表 #10):
  更新は権限集合を変えず、削除は削除ガードにより対象が granter の割当が残らないため (target 側は `purgeEntity` が消す)。
  `DbBindingStore` (kivra-app): `hierarchy_permission_bindings` への永続化 (AUTO_INCREMENT の id 採番)。
- standalone 付与: `POST /api/hierarchy/bindings` (REST) / `kivra_hierarchy_binding_grant` (MCP、ORDER_MANAGE + write) が
  `GrantService` (core) で作成後の後付け付与を行う (暫定運用則: 付与者は割り当て表の種別実体、対象は階層関係にある子・直下・own のみ。
  `ROOT_BOOTSTRAP` は作成・起動経路に閉じるため拒否。`TASK_TO_CHILD_EXEC` は 2026-12-19 に廃止済み)。
  範囲は `checkBindAssignment` で検証する。Domain/Scoped は独立 (2026-12-19) のため holder 一貫性の検証は無い。
  revision は CAS 付きで +1 し、記録の id を返す。
  失効は既存の revoke 経路で辿れる。
- `RevocationService` (core): 失効カスケードで消した割り当てごとに、対象エンティティの権限集合から該当 Exec Perm を除去して書き戻す。
  空になった Bind 項目は除去する。revision を進める。巻き戻しで権限を失った Task について、`TaskRunManager` 配線時は
  実行中の Run に停止要求を出して `CANCELLING` に遷移させる (2026-12-19。exkes の停止確認を経てから CANCELLED にする。
  停止確認前は CANCELLED にしない。停止失敗は再試行と通知)。終端済みは不変。権限失効後は新規の権限利用を拒否する
  (2026-12-19: 利用可否は `checkExecPermUse(holder, requested)` が保持集合の `covers` で判定し、覆わなければ `EXCEEDS_HELD_PERMS` で
  fail-closed 拒否。巻き戻しが保持集合をその場で消すため失効直後から拒否される)。Control Plane の安全動作であり対象の自己改変ではないため、
  親の承認は要さない (設計判断。§8.1 の自己改変とは別経路)。

## 操作コンテキストと特権モード (V87, 2026-12-27)

- **通常モード (既定)**: 認証ユーザーと実際の操作主体 (User Activity) を分離する。`GET /api/operation-context/user-activities` は
  `hierarchy_user_activity_members` で対応付けられた ACTIVE な `USER` Activity だけを返す。REST 要求は
  `X-Kivra-Operation-Mode: normal` と `X-Acting-Activity` を送る。ヘッダ無し (ENFORCE)・未対応付け・不一致・非 USER・非 ACTIVE は
  fail-closed (403 `ACTING_REQUIRED` / `ACTING_FORBIDDEN`、または `FORBIDDEN_SCOPE`)。
- **通常モードの範囲と権限**: 操作・変更は選択中 User Activity の配下 (subtree) だけ。認証ユーザーが Root や ADMIN でも
  それだけで全対象を操作できない。範囲外の作成・変更・削除は 403 `FORBIDDEN_SCOPE`。ただし **Activity の閲覧はすべての Activity に許す**
  (一覧・詳細・子・割当の読み取りは部分木で絞らない。2026-12-29)。自己改変・承認・
  Message 送信権限・Domain/Scoped Bind・Budget・Plan 参加などは既存のドメイン規則をそのまま適用する。Plan は通常モードで
  選択中 User Activity に対応する Planner としてのみ動作する。
- **特権モード**: `POST /api/operation-context/privileged/start` (`PRIVILEGED_MODE`、ENFORCE では ADMIN のみ) で 30 分の
  不透明トークンを発行する。DB (`operation_mode_grants`) には SHA-256 ハッシュだけを保存し、応答は `Cache-Control: no-store`。
  利用は `X-Kivra-Operation-Mode: privileged` + `X-Kivra-Privileged-Token`。開始・明示終了 (`POST .../privileged/stop`)・期限切れ・
  ログアウト (本人の全付与失効)・権限剥奪で無効。サーバは利用のたびに現在も `PRIVILEGED_MODE` を持つか再確認する。
- **特権の意味**: 全対象・全管理操作を許し、通常の承認者一致・Message 通信制限・Plan 参加範囲を管理操作として上書きできる。
  ただし参照整合性・循環禁止・Revision の CAS などのドメイン不変条件は維持し、User Activity を偽装しない (操作コンテキストの
  `actingActivity` は null、監査の `actingActivityId` も null)。MCP は下記「MCP の操作コンテキスト」を参照。
- **監査**: `operation_audit_events` に認証ユーザーのハッシュ `actor_ref` (12 hex)・モード (`NORMAL`/`PRIVILEGED`)・操作主体 ID
  (通常のみ)・操作 (`method + path` または `PRIVILEGED_MODE_START`/`STOP`)・対象・結果を追記専用で記録する。owner key やトークンは
  記録しない。
- **通常モードの承認・招待範囲 (2026-12-28 補強)**: Modification の `decide` と Budget 追加申請の `decide` は、通常モードでは対象だけでなく
  承認者 (親 Activity / Order / Task 等) も選択中 User Activity の配下に限る。境界の User Activity 自身の自己改変を、範囲外の親を名乗って
  承認することを防ぐ。Plan の招待は通常モードで選択中 User Activity の配下の Activity だけを招待先にできる。特権モードだけがこれらを
  管理操作として上書きする。特権開始の可否も、トークン利用時と同じ実効権限 `PRIVILEGED_MODE` で判定する (SHADOW の legacy 権限で開始だけ通らない)。
- **対応付け管理 (2026-12-29 補強、2026-12-31 Keycloak 検索・特権強制)**: USER Activity を作成すると作成者は自動対応付けされる。対応付け管理 API は
  特権モード + `ASSIGNEE_MANAGE` の両方を要求する。`GET /api/operation-context/activities/{id}/members` で対応付け一覧を取得し (owner key は
  返さず、SHA-256 先頭 16 hex の `memberRef` のみ)、`GET /api/operation-context/member-candidates` (担当に紐付く認証ユーザーと要求者本人の候補を
  `memberRef` + 表示名・ロール・状態 + `self` で返し owner key は返さない)、`GET /api/operation-context/keycloak-users?query=` (担当に紐付かない
  認証ユーザーを Keycloak Admin API で表示名・ユーザー名検索。`sub` / 表示名 / username のみを返し owner key / email は返さない) で候補を得る。
  `POST/DELETE .../members` は `principal` (owner key または旧来 principal)・`sub` (Keycloak の sub。サーバが `KIVRA_OIDC_ISSUER` から owner key を
  組み立てる)・`memberRef` (担当の紐付けから owner key に戻す) のどれか 1 つ。issuer 未設定で `sub` のときは 503 で拒否する (fail closed、推測しない)。
  UI は担当に紐付く候補一覧・Keycloak 検索候補から選び、手動入力も補助として残す。対応付けの変更後は `/api/operation-context/user-activities` を
  取り直す (対応付け直後にヘッダの候補が空表示のままにならない)。
  管理 UI は特権モード中かつ `ASSIGNEE_MANAGE` を持つ利用者だけに、Activity 詳細の Permissions タブ内
  「認証ユーザーの対応付け」節として出す (独立した第三系統・サイドナビは追加しない)。
- **旧来 API の Project scope (2026-12-29 補強)**: `/api/projects`、`/api/projects/{id}/*`、`/api/plan-projects/{id}/*`、
  `/api/runs*`、`/api/tasks`、`/api/admin/runs*`、`/api/selfdev/*`、Project 配下の Run/Task/Request/Memory/Assignee 画面向け API も
  通常モードでは選択中 User Activity の範囲に従う。通常モードで見える Project 集合は、選択中 User Activity の部分木に属する
  Activity の `Activity.projectId` と、その部分木の Activity を `parentActivityId` に持つ Plan 由来 Project の和。
  一覧は `ProjectFilter.Within` と既存 ReadScope の交差で絞り、範囲外の直接参照・変更は 403 `FORBIDDEN_SCOPE`
  (既存の隠蔽方針を通る経路は従来どおり 404)、選択中 User Activity の Project に紐づけられない全対象操作
  (Project 新規作成・backfill・`POST /api/tasks`・全体 autopilot 操作・条件一括記憶削除・assignee 全体管理など) は
  通常モードで拒否する (fail-closed)。既存 Project は V92 で `parent_activity_id` を Root 直下へ一括移行し、Root 直下の Project は
  通常モードでも共有対象とする (Activity 木の一覧は選択中 User Activity の部分木のまま)。特権 / LEGACY は従来どおり全対象。
- **MCP の操作コンテキスト (2026-12-29)**: `/mcp` は操作ヘッダ (`X-Kivra-Operation-Mode` / `X-Acting-Activity` /
  `X-Kivra-Privileged-Token`) を持つ要求だけ操作コンテキストを解決する (REST と同じ `OperationContextService`)。解決が拒否されれば
  その要求は JSON-RPC error (HTTP 403 `acting_required` / `acting_forbidden` / `privileged_*`、400 は `invalid_operation_mode`) で
  fail-closed。ヘッダの無い要求は従来どおりのアクセス (コンテキスト未解決) を保つ。
  - `kivra_hierarchy_message_send` は sender / recipient が、`kivra_hierarchy_modification_decide` は approver (通常モード) が
    選択中 User Activity の配下にあることを要求する (範囲外は `FORBIDDEN_SCOPE`)。ヘッダの無い呼び出しでは主体を名れず
    `OPERATION_CONTEXT_REQUIRED` で拒否する (なりすまし防止)。特権モードは REST と同じく通信制限・承認者一致を上書きする。
    Activity の閲覧 tool (`activity_get` / `activity_children` / `activity_binding_list`) は REST と同じく通常モードでも
    すべての Activity を読める (2026-12-29)。操作コンテキスト service の未配線構成 (tool 単体テストなど) ではこの検証を skip する (従来どおり)。
  - 書き込み tool の呼び出しは `operation_audit_events` に記録する (操作 `MCP <tool 名>`・対象 runId・結果。ヘッダの無い呼び出しは
    `LEGACY` として記録)。
  - 残りの tool も操作ヘッダ付きの要求では同じ範囲検証をする (2026-12-29 補完): 階層の取得・一覧・作成・更新・削除・依存・
    付与・通信・改変・実行/成果物、Plan 系 (通常モードでは選択中 User Activity が Plan の作成者か Planner のときだけ、
    Plan の定義が参照する親 Project/Activity も範囲内、招待は範囲内 Activity のみ)、Project に紐づく tool
    (`kivra_selfdev_start`・`kivra_task_request_*`・`kivra_run_*`・`kivra_task_*`) は選択中 User Activity の Project のみ。
    範囲外は `FORBIDDEN_SCOPE`。**操作ヘッダの無い呼び出しは従来どおり (LEGACY) 範囲検証をしない**ので、
    AI エージェントの self-development 経路 (API トークン) は影響を受けない。特権モードは全対象を許す。
- **互換**: 権限モード OFF の開発用で、明示的な操作ヘッダの無い従来要求だけ `LEGACY` として全対象を許す。SHADOW/ENFORCE では
  ヘッダ無しも既定の通常モードとして扱う。

## exkes 停止連携 (port)

状態機械は `RUNNING → CANCELLING → (exkes の停止確認) → CANCELLED` (2026-12-19 確定)。停止要求と停止完了を区別し、
確認前に CANCELLED にしない。契約 (port) と失敗の扱いをここで固定し、exkes アダプタ (`ExkesRunStopPort`) を 2026-12-25 に接続した。

- `RunStopPort` (core、`RunStop.kt`): 実行者への停止要求と停止確認の2つの口。
  - `requestStop(run) → StopDispatch`: `Accepted` (受付) / `Absent` (権威的な 404) / `Refused` (確定的な拒否) /
    `Retry` (未送信の失敗) / `Unknown` (送信済み・結果不明) / `Unsupported` (capability なし) / `NotLinked` (未連携・既定)。
  - `confirmStop(run) → StopConfirm`: `Confirmed` (停止確認) / `Running` (まだ動いている) / `Unknown` (観測不能)。
    `Confirmed` のときだけ呼び出し側は `CANCELLING → CANCELLED` にする。
  - 既定の `RunStopPort.None` は未連携を表す (送信 `NotLinked`・観測 `Unknown`)。状態遷移のみを行い、
    CANCELLED は実行者自身の `finish(CANCELLED)` を待つ。
- `StopDispatchPolicy` (core): 失敗の扱いを決める純粋関数 (再試行の上限は既定 3)。
  `Retry` (未送信) は上限まで再送し超えたら `Notify`、`Unknown` (送信済み) は ADR 0005 に従い自動再送せず `Observe`、
  `Refused` / `Unsupported` は即時 `Notify`、`Absent` は `Confirm`、`NotLinked` は `Ignore`。
  `StopDispatch.kindCode()` は journal・通知用の機械値 (メッセージ本文は含めない)。
- `HierarchyRunStopService` (kivra-app): port の呼び出しと再試行・通知だけを持つ呼び出し側 (状態遷移は `TaskRunManager`)。
  - `requestStop(runId)`: 状態遷移のあと port へ送る。REST `POST /api/hierarchy/runs/{id}/stop` と
    MCP `kivra_hierarchy_run_stop` がこれを使う。
  - `dispatchStop(runId)`: 既に `CANCELLING` の Run へ送る (失効の巻き戻し = `RevocationService` の停止要求のあと、
    REST の revoke 応答前)。
  - `confirmStop(runId)`: `Confirmed` のときだけ `finish(CANCELLED)`。それ以外は CANCELLING のまま。
  - 失敗の通知は `RunStopNotifier`。`HierarchyMessageStopNotifier` が warn ログに加えて
    hierarchy Message (sender = 対象 Task、recipient = 親 Task または所属 Order、type = NOTIFY) を
    送る (§6.2 の関係が解決できないときは Message を残さずログのみ。2026-12-25)。
  - 再試行の待機は既定で 1 秒後・5 秒後 (呼び出し側の待機。ポーリングループは持たない)。
- `ExkesRunStopPort` (kivra-app、`hierarchy/ExkesRunStopPort.kt`): exkes の実アダプタ。
  Run の実行者側の資源は `KivraNaming.workspaceName` (`kivra-run-<runId>`) の Workspace と Runtime で表す。
  - `requestStop`: `findWorkspaceByName` で Workspace を引き、生きている Runtime (RUNNING/STOPPING/CREATING/STARTING/DELETING/
    観測不能な UNRECOGNIZED) を `stopRuntime` する。Workspace なしは `Absent`、全部止まっていれば `Accepted`。
    未送信 (`Transient`/`Retryable`) は `Retry`、送信済みで結果不明 (`Unknown`/`IdentityMismatch`) は `Unknown` で再送しない。
    `Unsupported`/`Rejected` はそのまま写像する。
  - `confirmStop`: Workspace なし / DELETED・ARCHIVED / Runtime が 1 つも生きていないとき `Confirmed`。
    STOPPING 等が残っていれば `Running`、読めなければ `Unknown`。
  - Workspace の状態が削除中・削除済み・アーカイブ済みなら、新たな停止は送らず確認経路に進む (`Accepted`)。
- 配線: `Application` が `HierarchyRunStopService(hierarchyRunManager, port)` を作り、REST / MCP / revoke の3経路に渡す。
  `KIVRA_EXKES_BASE_URL` があるときは `ExkesAdapter` を包んだ `ExkesRunStopPort`、未設定は `RunStopPort.None` (未連携)。
- 受入: `RunStopTest` (core、失敗区分と再試行・通知の判定・未連携の既定)、
  `HierarchyRunStopServiceTest` (再試行の上限・未送信のみ再送・結果不明は再送しない・確認でのみ CANCELLED)、
  `ExkesRunStopPortTest` (停止要求・停止確認・失敗写像・service との結合)、
  `HierarchyRunRoutesTest` (stop 経路が service を通る)。

## Operation の種類

- `OperationKind` (core): `noop` (テスト/プレースホルダ) / `manual` (人間駆動) / `polling` (定期実行、間隔は config の `intervalSeconds`) /
  `reactive` (Message 駆動) / `Custom` (拡張用)。`parse` で `OperationDefinition.kind` と相互変換する。
- `OperationController` (core): ハンドラ表で解決して `execute` / `onMessage` を実行する。未知の種類・未配線・ハンドラ例外は
  `UNKNOWN_OPERATION` で拒否 (fail-closed)。`noop` には `NoopActivityOperation`、`manual` / `reactive` の execute 側には
  何もしない `PassiveActivityOperation` を標準添付する。reactive の標準配線は `ReactiveAcknowledgeOperation`
  (受信 Message の受領記録。処理本体は配線で上書きする、2027-01-02 確定)。
- `polling` は内部ポーラ (`HierarchyPoller`) で駆動する。`manual` は明示実行口 (`POST activities/{id}/execute`)、
  `reactive` は Message 到着 push (`HierarchyReactiveTrigger`) で駆動する (下記「polling 駆動」)。
  いずれも振る舞い本体は controller に登録されたハンドラで、未登録は fail-closed で拒否する。

## 外部公開 (MCP)

- `McpHierarchyTools` (kivra-app): 読み取りは `activity_get` / `order_get` / `task_get` / `message_list` /
  `order_dependency_list` / `task_dependency_list` / `modification_get` / `modification_list` / `modification_revisions` /
  `run_list` / `artifact_list` / `activity_children` / `order_children` / `task_children` /
  `activity_binding_list` / `order_binding_list` / `task_binding_list` (READ + `kivra.hierarchy.read`)。
  書き込みは `{activity,order,task}_create` / `message_send` / `message_acknowledge` / `modification_request` /
  `modification_decide` / `modification_apply` / `{order,task}_dependency_add` / `run_start` / `run_stop` / `run_finish` / `artifact_attach` /
  `binding_grant`
  (ORDER_MANAGE + `kivra.hierarchy.write`、MCP write switch が on のときのみ登録)。
- 作成 ID はサーバ採番 UUID。`order_create` / `activity_create` は `domain_binds` / `scoped_binds` を受け、Task の Exec は
  Order の Domain 範囲で検証する (直下 Task・子 Task とも granter は Order。§7.3。親 Task の部分集合検証は 2026-12-19 に廃止)。
- 親→子の直接更新 tool は `kivra_hierarchy_activity|order|task_update` (ORDER_MANAGE + write)。
  同種の親を持つ子だけが対象で、Root・トップレベルは改変フローを案内して拒否する。閉じた集合のみ (上記 REST と同じ)。
- 名称・説明・本文・理由・成果物名のテキストは `KIVRA_MCP_HIERARCHY_TEXT_ENABLED=true` のときだけ運用者に返し、AI には返さない (`kivra_task_list` の title 則と同一)。
  get 系・message_list・artifact_list には `untrusted` 注意書きを付与する。run の id/status 等の機械値は常時返す。
  `modification_apply` は承認済み・Revision 一致の UPDATE・DELETE・CREATE_CHILD を適用し、対象を更新する (2026-12-19)。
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
- standalone 付与: `POST /api/hierarchy/bindings` (ORDER_MANAGE、CAS)。
  granter・target・assignment・execPerms・expectedRevision を受け、`GrantService` で範囲検証・書き戻し・記録する。記録の id を 201 で返す。
- Message 送信・改変承認の route は `HierarchyCommsRoutes` にあり (下記)。run 記録の route は `HierarchyRunRoutes` にある:
  `POST /api/hierarchy/tasks/{id}/runs` (開始、ORDER_MANAGE) / `GET .../runs` (一覧、READ) /
  `POST /api/hierarchy/runs/{id}/stop` (停止要求、ORDER_MANAGE。RUNNING → CANCELLING) /
  `POST /api/hierarchy/runs/{id}/finish` (終端化、ORDER_MANAGE。SUCCEEDED/FAILED は RUNNING からのみ、
  CANCELLED は停止確認として CANCELLING からのみ。確認前に CANCELLED にしない。2026-12-19) /
  `POST /api/hierarchy/runs/{id}/artifacts` (添付、ORDER_MANAGE) / `GET .../artifacts` (一覧、READ)。

## 外部公開 (REST, 通信・改変)

- `HierarchyCommsRoutes` (kivra-app):
  - `POST /api/hierarchy/messages` (ORDER_MANAGE): 送信権限 (§6.2) をサーバ側で関係解決 (`resolveMessageRelation`) して検証。未知の送受信者は 404。
    `GET /api/hierarchy/messages` (READ): `recipientKind+recipientId` または `conversationId` で最大 50 件。
  - `POST /api/hierarchy/modifications` (ORDER_MANAGE): 承認者をサーバ側で解決 (`resolveRequestApprover`)。自己改変要求のみ (要求者 = 対象)。
    Root Activity は承認不要のため要求不可 (400)。
  - `GET /api/hierarchy/modifications/{id}` (READ)、`POST .../{id}/decide` (ORDER_MANAGE、承認者本人のみ、他は 403)、
    `POST .../{id}/apply` (ORDER_MANAGE、承認済み・Revision 一致の UPDATE/DELETE/CREATE_CHILD を適用)。
  - `POST /api/hierarchy/messages/{id}/acknowledge` (ORDER_MANAGE): 受信側の受領記録。未知の Message は 404、再受領は冪等に 200 (`DELIVERED`)。
- `ModificationApplier` (core): UPDATE は閉じたパス集合 (Activity: name/description/status、Order/Task: title/description/status) のみ適用。
  DELETE は自己削除として適用する (2026-12-11。承認済み要求との紐付けで親の承認を検証。Root 削除不可・leaf のみ・他種の参照残存は拒否。
  割り当て記録は掃除し、Message・改変要求は履歴として残す)。
  CREATE_CHILD は子定義を JSON で newValue に格納して適用する (2026-12-19 確定):
  `parentId` / `activityId` / `orderId` は改変対象からサーバー側で導出し、要求には含めない。親種別ごとの固定スキーマ
  (Activity: name/type/operation、Order: title、Task: title/execPerms)。子の生成と検証は通常の作成処理と共通化し、
  通常作成と同じ検証を通す (子 Task の Exec 付与は Order が行う)。未知パスは拒否。
  適用後に revision を進め (UPDATE/CREATE_CHILD は改変対象の親、DELETE は行消滅) 要求を APPLIED 化する。
- MCP の対応 tool は `message_send` / `message_list` / `message_acknowledge`、`modification_request` / `modification_get` /
  `modification_list` / `modification_decide` / `modification_apply` / `modification_revisions` (上記「外部公開 (MCP)」の権限則)。
- 名称・説明・本文・理由のテキストは TEXT flag 時のみ運用者に返し、AI には返さない。

## 依存・配送・改変履歴

- `DependencyService` (core): Order / Task 間の依存関係。両端の存在確認、自己依存の拒否、循環の拒否 (追加する辺の依存先から辿って起点に戻れば循環)。
  親子関係とは分離する (§5.1)。依存先の activity / order 一致は問わない (仕様に制限なし)。
- `MessageService` に配送記録を追加 (任意の `MessageDeliveryStore`): 送信時に QUEUED、受信側の `acknowledge` で DELIVERED。
  再受領は冪等に成功する。未知の Message は拒否。
- 読み出し順序は `(createdAt, id)` 昇順で確定 (2026-12-10、§19 の一部)。`MessageStore.forRecipient` / `conversation` の契約であり、
  InMemory (`inDeliveryOrder`) と DB (`orderBy createdAt, id`) の双方で強制する。
- 再送は at-least-once で確定 (2026-12-10、§19 の一部)。同一 `MessageId` の二重送信は `send` が `ALREADY_EXISTS` で拒否し、
  何も書かない (内容の一致は問わない)。未受領 (QUEUED) の再読出しは `pendingFor` (受信者別・配送順) と `redeliver` (単一可否:
  未知は `NOT_FOUND`、受領済みは `WRONG_STATUS`)、確定は冪等な `acknowledge`。REST (`GET .../messages/pending`、
  `POST .../messages/{id}/redeliver`) と MCP (`message_pending`、`message_redeliver`) に公開する。gapless seq は不要と確定 (2026-12-19)。
  配送確認・再配送・重複排除は必要で、いずれも実装済み。
- `ModificationManager` に履歴記録を追加 (任意の `ModificationRevisionStore`): `decide` / `markApplied` の遷移を (from, to, seq) で追記する。
- REST: `POST /api/hierarchy/orders|tasks/{id}/dependencies` (追加) + `DELETE .../dependencies` (除去、ORDER_MANAGE) +
  `GET .../dependencies` (依存先・被依存の一覧)、`GET /api/hierarchy/modifications/{id}/revisions`。
- MCP: `kivra_hierarchy_order|task_dependency_add` / `..._remove` (ORDER_MANAGE + write) / `..._list` (READ)、
  `kivra_hierarchy_modification_revisions` (READ)、`kivra_hierarchy_message_acknowledge` (ORDER_MANAGE + write、冪等)。

## polling 駆動
- `HierarchyPoller` (kivra-app): `KIVRA_HIERARCHY_POLL_ENABLED=true` で起動し、固定間隔 (`KIVRA_HIERARCHY_POLL_INTERVAL_SECONDS`、既定 60s、5〜3600) で
  ACTIVE かつ `operation.kind == polling` の Activity のうち、前回実行から有効間隔が経過したものだけを `OperationController.execute` する。
  controller は poller・reactive push・手動実行口・MCP で共有する単一インスタンス (Application 配線)。
- 手動駆動: `POST /api/hierarchy/activities/{id}/execute` (REST) / `kivra_hierarchy_activity_execute` (MCP) が
  ACTIVE の Activity をその場で1回駆動する (ORDER_MANAGE)。poller・push と同一 controller のため、未配線 kind は同じく拒否する。
- イベント駆動: `HierarchyReactiveTrigger` が送信成功後に ACTIVE かつ reactive の受信者へ `onMessage` を1回試行する
  (REST `POST /api/hierarchy/messages` + MCP `messageSend` の両経路。拒否時は QUEUED のまま pull で代替)。
- 有効間隔は `operation.config["intervalSeconds"]` (秒)。5〜3600 の整数のとき採用し、未設定・不正時は poller の固定間隔に倒す
  (不正値は warn ログ。5 秒未満の busy-loop には絶対にしない)。拒否された実行はスケジュールを進めない (次 tick で再試行)。
- `operation.config` は `hierarchy_activities.operation_config` (JSON) に永続化済み。設定は activity 作成時に受け付ける:
  REST `operationConfig` (camelCase)、MCP `operation_config` (snake_case)。キー・値は validatedText (256 文字)、50 項目まで。
- 作成後の変更は `PATCH /api/hierarchy/activities/{id}/operation` (REST) / `kivra_hierarchy_activity_operation_update` (MCP) で受け付ける
  (ORDER_MANAGE)。種別・設定は省略可 (省略側は現状維持、両方省略は 400)。`expectedRevision` の CAS 付きで更新後に revision を +1 する。
  対象の自己改変ではなく Control Plane の運転調整のため親の承認は要さない (RevocationService と同じ整理)。
- polling の振る舞い本体は controller に登録されたハンドラであり、未登録なら拒否として記録して次に進む (fail-closed)。本番配線は `OperationController` (noop/manual/reactive-passive + reactive 標準配線 `ReactiveAcknowledgeOperation`) のため、
  polling Activity は現状すべて拒否される。振る舞いの実装が揃ってから interval を有効化する。
- Store への `all()` / `ofActivity()` 追加 (REST 一覧と poller の走査用)。
- ai-scheduler 連携: `HierarchyScheduleTrigger` (`ScheduleTriggerSink`) が外部 wake-up で同一 poller の `tick()` を回す (tick は冪等)。
  Application.kt では scheduler 有効時に `<env>-hierarchy-poll` job を ai-scheduler に登録する (cron は orchestrator tick と同じ)。
- 配送 (callback 受け口): `POST /api/scheduler/callback` が ai-scheduler からの発火を受け、job 名で配線済み sink
  (orchestrator tick / hierarchy-poll / reaper) に振り分ける。reaper の sink は local Reaper で、
  `KIVRA_EXKES_BASE_URL` 設定時のみ実体を持つ (既定 `ReaperConfig` は dryRun=true で削除しない)。未設定時は skip する。
  認証は共有シークレット (`X-Kivra-Scheduler-Secret` vs `KIVRA_SCHEDULER_CALLBACK_SECRET`、定数時間比較)。
  未設定時は 503 で拒否する (fail-closed)。at-least-once 配送は `ScheduleTriggerHandler` が `(jobId, scheduledAt)` で重複排除する:
  accepted/duplicate/not_started は 200、held_unknown は 409、stale/far-future は 400。
  二経路配送: callback に加え、`SchedulePollLoop` が各 job の `lastRunAt` を再観測して同一ハンドラに流す
  (callback を受け損ねても wake-up する。再観測は重複排除で無害。ai-scheduler 停止を含む job 単位の失敗は
  ログに残し、ループは継続する)。reaper も対象に含まれる (exkes 未設定時は sink が skip)。`KIVRA_SCHEDULER_POLL_ENABLED`
  (既定 on) / `KIVRA_SCHEDULER_POLL_INTERVAL_SECONDS` (既定 60、5〜3600) で調整する。
  (orchestrator tick / reaper の job 登録は従来通り。2027-01-02 に reaper の local sink も配線)。

## 受入 (§10 動作例)

- `HierarchyScenarioTest` (core): AI Activity の問題発見→調査 Order→調査 Task→Task/Order の報告→修正 Order→実装 Task→範囲内実行→完了・成果物、
  および自己改変の申請→承認→適用の全工程を Manager 層で通す。exkes 実行は除く。

## 暫定事項 (仕様 §13 未確定のため)

- ActivityStatus / OrderStatus / MessageType の値域は確定済み (2026-12-31。§19 の一部。遷移表は 2026-12-10 に確定):
  ActivityStatus = ACTIVE / SUSPENDED / ARCHIVED、OrderStatus = OPEN / IN_PROGRESS / COMPLETED / CANCELLED、
  MessageType = INFO_SHARE / QUESTION / RESPONSE / REQUEST / PROPOSAL / REPORT / NOTIFY (§6.3 の 7 用途)。
  値の追加は将来の仕様変更として扱う。TaskStatus は実行イベント駆動で確定済み
  (PENDING→RUNNING→COMPLETED/FAILED/CANCELLED、再実行で RUNNING に戻る)。
- Task の改変権限は確定済み (2026-12-09。Activity/Order と同型): 子は親 Task が `updateChild` で改変 (CAS 付き、付け替え不可)、
  自己改変は `updateSelf` で親の承認が必須。承認者は親 Task、トップレベル Task は所属 Order。
  適用は `ModificationApplier` の閉じたパス集合 (title/description/status)。永続化は V79 (`revision` 列)。
- Task の子への Exec 委譲: 廃止 (2026-12-19)。子 Task への Exec 付与は Order のみが行い (`ORDER_TO_OWN_TASK_EXEC`)、
  親 Task は付与しない。子の Exec は Order の Domain 範囲内であることを検証する (`checkTaskChildExecAssignment` は廃止)。
  Task が Bind Perm (Domain/Scoped) を持つことはない (Activity/Order のみ)。
- `covers` は確定済み (2026-12-11): 同一 resource かつ actions 部分集合かつ付与側制約 ⊆ 要求側制約で判定する。
  Domain Bind と Scoped Bind は独立した権限集合 (2026-12-19 確定): Scoped ⊆ Domain の制約は設けず、
  自身の Domain と Scoped の相互変換も許可しない。Domain は自身の管理領域での割当、Scoped は子の管理主体への引き継ぎを意味する。
  (`checkBindConsistency` は 2026-12-19 に廃止)。
- Store はテスト用のインメモリ実装に加え、kivra-app 側に Exposed 永続化 (`DbActivityStore` 等 + Flyway V73・V74) を実装済み。
  値域は確定済み (上記)。reactive の標準配線は受領記録 (`ReactiveAcknowledgeOperation`、2027-01-02) で確定、
  manual は passive のまま。polling の振る舞い本体は未配線維持で確定 (確定表 #9)。配線ごとの業務処理 (上書き) は配線時の登録で与える。永続化の仕組み自体は後続ではない。
- Operation の種類は定義済み (`noop` / `manual` / `polling` / `reactive` / `Custom`)。`polling` は内部ポーラで駆動する。
  `intervalSeconds` は作成・更新時に検証し (5〜3600 の整数。2026-12-09 に確定)、範囲外・非数値は拒否する。
  実行側は従来通り、不正な既存値を既定間隔へ倒して warn する (防御の多層化)。
- Activity 実行方式は確定済み (2026-12-11。§19 の一部): 定期 = `HierarchyPoller.tick` (内部タイマ + ai-scheduler callback は同一 tick、
  ACTIVE の polling のみ、有効間隔ごと)。イベント = 到着 push (`HierarchyReactiveTrigger.onSent` が ACTIVE かつ reactive の受信者に
  `onMessage` を1回試行。拒否時は QUEUED のまま `pendingFor` で pull) + pull (`pendingFor` + `acknowledge`)。手動 = 明示実行口
  (`POST activities/{id}/execute` + `kivra_hierarchy_activity_execute`。ACTIVE のみ、poller・push と同一 controller で解決)。
  常駐はなし (Activity 単位の常駐プロセスは持たない。常駐するのは poller のループのみ)。
  駆動源ごとの種別割当 (polling→poller、reactive→到着、manual→明示実行) が自動駆動の割当であり、明示実行口は運営者の override として種別を問わない。
  未配線の kind はいずれの経路でも fail-closed で拒否する。

## 現行 order の hierarchy 一本化 (2026-12-10 決定)

- 方針: 現行 order/task (SelfDev の継続ループ) を hierarchy order/task (組織の命令系統) に一本化する (19 §6 項目1の決定)。
  両 API は移行完了まで併存する。現行側は `orderSettings.enabled` で 503 gate 済みのため、無効化は設定でできる。
- 前提: Order の状態遷移表は確定済み (OPEN→IN_PROGRESS→COMPLETED/CANCELLED、終端あり、スキップ不可)。
  現行の状態・停止要求は下表のとおり hierarchy の既存機構に載せる。一時停止/再開・期限延長は廃止 (2026-12-10 決定)。
  サイクル予算は廃止で確定 (2026-12-19 確定表 #5: 予算上限は Activity 単位のみ)。現行の金額ガード
  (orderBudget/allocated/spent/cycleBudget) は移植せず、Activity Budget (P3 S1〜S4b 済) に置き換えた。
  cycle 単位の上限は持たず、消費額の集計は S3b の costs API (`GET /api/hierarchy/orders|tasks/{id}/costs`) で行う。

| 現行 (SelfDev order) | hierarchy での表現 |
|---|---|
| Order (project 直結、ACTIVE/PAUSED/STOP_REQUESTED/STOPPED) | Order (Activity 所属。project は Activity 鎖で解決、V78)。STOP_REQUESTED→Modification の REQUESTED、STOPPED→CANCELLED。PAUSED は廃止のため対応なし |
| 停止要求 (作成/一覧/承認/却下/取消) | 改変フロー (request/decide/apply、REQUESTED→APPROVED/REJECTED→APPLIED) + 承認キュー UI。取消は却下で代用 |
| 一時停止/再開 | 廃止 (2026-12-10 決定)。中断は CANCELLED、再開は新規 Order で行う |
| サイクル (開始/一覧/破棄) | TaskRun (start/finish)。破棄は停止要求 (`requestStop`、RUNNING → CANCELLING。停止確認は exkes 連携・別途)。cycle 単位の予算上限は廃止 (2026-12-19 確定表 #5。消費額の集計は S3b costs API) |
| 子 order・分割提案 | 子 Order + CREATE_CHILD 改変 |
| 担当割当 (bind/unbind/assignments) | 割当記録 (grant/bindings 一覧) + 失効 (revoke)。UI の Perms タブに接続済み |
| 期限延長 | 廃止 (2026-12-10 決定)。期限・上限の語彙は持たない |
| 承認一覧 (project 別) | 改変一覧 (byTarget) + 承認待ちキュー。project 絞り込みは Activity 鎖で解決 |
| autopilot 連携 (TaskPoller→サイクル) | polling Operation ハンドラ (未配線維持、確定表 #9)。P4c で現行の TaskPoller→サイクルは退役済み。階層版の業務振る舞いは配線で与える |

- 対象外: project chat の action 提案・project member の増減は project 領域に残す。autopilot 本体は触らない。
- 段階:
  - P0 (本節): 決定記録 + 対応表 + 受入条件。コード変更なし。
  - P1: 廃止決定の記録 (一時停止/再開・期限延長は廃止。遷移表の変更なし)。残作業は stop→modification の運用手順のみ。受入: 本節の更新。
- 停止の運用手順 (現行の停止要求の置換。P1 完了):
  1. 対象 Order の revision を取得する (`GET /api/hierarchy/orders/{id}`)。
  2. 改変要求を作る (`POST /api/hierarchy/modifications`: targetKind=ORDER、targetId、expectedRevision、
     modificationKind=UPDATE、targetPath=status、newValue=CANCELLED、reason=停止理由)。
  3. 承認待ちで REQUESTED を確認する (UI の承認キュー、または `GET /api/hierarchy/modifications?targetKind=ORDER&targetId=`)。
  4. 承認者 (親 Order・直下は所属 Activity) が承認する (`POST .../{id}/decide`、approved=true。本人のみ受付)。
     却下は approved=false (現行の取消・却下に相当)。
  5. 適用する (`POST .../{id}/apply`)。Order が CANCELLED になる (終端)。
  6. 再開は新規 Order の作成で行う (子 Order として作り直す)。一時停止・再開・期限延長の概念はない。

  - P2: サイクル→Run 移行。受入: autopilot 駆動の cycle が Run として記録される (`CycleRunRecordingTest`)。
  - P2 仕様案 (2026-12-10。構造的事実):
    現行 cycle は order 単位の反復 (cycleNo + fusha Task の goalId + `current_goal_id`)。
    hierarchy Run は Task 単位の実行記録 (`taskId` 必須、Order 直付け不可) で、start→RUNNING、finish→SUCCEEDED/FAILED/CANCELLED。
    よって cycle→Run には cycle を載せる hierarchy Task が要る。案は三つ:
    - (a) ミラー自動生成: 現行 order ごとに hierarchy Order + cycle ごとに Task を自動生成し Run を記録。自動生成の副作用あり。
    - (b) 手動リンク: 運用者が hierarchy Task を作り現行 order と連結 (link 列) し、autopilot はそこに Run を書く。明示的だが手間。
    - (c) 集約タスク: order ごとに「cycle 用 Task」1件だけ自動生成し、全 cycle の Run をそこに記録。自動生成は1回のみ。
    決定は (c) (2026-12-10)。実装: 現行 order ごとに集約 Task 1件だけ自動生成し、全 cycle の Run をそこに記録する。
    鎖は Root → project Activity (project_id。無所属 order は Root 直下) → mirror Order (IN_PROGRESS) → cycle Task。
    対応は `hierarchy_cycle_task_links` (V80、追記のみ) で保持し、Bind は空のまま。
    記録点は4箇所 (`SelfDevOrderRepository` の sink 引数、既定 null): 自動開始・手動開始→Run 開始、
    `evaluateEndedCycles`→SUCCEEDED/FAILED、`abandonCycle`→停止要求 (CANCELLING。停止確認は exkes 連携・別途)。記録の失敗は cycle 動作に影響させない (fail-open)。
    配線: `Application` が `CycleTaskRecorder` を作り `OrderWatch` と `SelfDevOrderRouteDeps` に渡す。

  - P3: Activity 階層の予算管理 (2026-12-10 決定。chat actions は対象外のため P4 削除対象に移動済み)。
    現行の金額ガード (orderBudget/allocated/spent/cycleBudget) は移植せず、Activity ごとの独立 Budget に置き換える。
  - P3 設計 (2026-12-10):
    - Budget Model は全 Activity 種別 (User/AI/System) 共通: 上限・子への割当・予約・消費・利用可能・期間・Policy。
    - 割当は親→子のみ、親の上限以内。自身の上限変更は親の承認が必要 (Root 除外)。追加予算は親へ申請する。
    - 対象コストは LLM/COMPUTE/STORAGE/NETWORK/EXTERNAL_API/TOOL。サブスク LLM は内部配賦コストで管理する。
    - 期間は DAILY/WEEKLY/MONTHLY/YEARLY/LIFETIME/CUSTOM の複数同時設定。開始時は全制限を満たす必要がある。
    - 強制は自己申告でなく Control Plane (Budget Manager): 要求→上限・祖先確認→予約 (アトミック)→実行→確定→精算。
      Policy は HARD_LIMIT/SOFT_LIMIT/REQUEST_INCREASE/DOWNGRADE_MODEL/DEFER/NOTIFY の組合せ。
      子の Policy で親の上限は突破できない。基本機能 (Message保存・停止・監査) は予算不足でも維持する。
    - 永続化は `budgets` / `budget_periods` / `budget_allocations` / `budget_reservations` /
      `cost_entries` / `budget_requests` / `budget_revisions` の7テーブル。子の消費は親に集約するが二重控除しない。
    - `Activity` に `budgetIds` を追加する。制約は Hierarchy/Permission/Budget の3本立て。
    - Order・Task への個別予算上限は持たない (2026-12-19 確定。上限は Activity のみ)。Order・Task 単位の消費額の集計は可能とする。
    - UI は Activity 詳細の Budget タブ・Budget Graph レイヤー・コスト分析 (後続スライス)。
  - 実装スライス:
    - S1 (済): コアの値モデルと検証則 (`Budget.kt`: Money/Period/Policy/CostType、利用可能額・割当可否の純粋関数 + 試験)。
    - S2 (済): `Activity.budgetIds` の追加と7テーブルの永続化 (V81 + Db stores + round-trip 試験)。
    - S3 (済): Budget Manager (割当・回収・予約・精算・期限切れ掃除・申請・決定) と REST
      (`HierarchyBudgetRoutes`: Budget 一覧・作成、割当一覧・作成・回収、予約作成・取消・精算、
      コスト一覧、申請一覧・作成・決定。読み取り READ、書き込み ORDER_MANAGE。上限の直接変更 API は無し)。
      受入は `BudgetManagerTest` + `HierarchyBudgetRoutesTest`。
    - S3b (済、2026-12-23): Order / Task 単位の消費額の集計 (上限は持たない)。`CostEntryStore.byExecutor` /
      `BudgetManager.costsOfExecutor` / `costTotalsOfExecutor` / `sumCostsByCurrency` (通貨別、上限なし) と
      REST `GET /api/hierarchy/orders|tasks/{id}/costs` (READ。通貨別 totals と entries を返す)。
      受入は `BudgetManagerTest` (集計と通貨別) + `HierarchyBudgetRoutesTest`。
    - S4a (済): UI の Budget タブ (予算一覧・作成、割当 in/out・割当・回収、予約・精算・取消、
      コスト一覧、申請・承認却下。Activity 詳細のタブに接続)。固定デモ数値は置かない。
    - S4b (済): Budget Graph レイヤー (`GET /api/hierarchy/budget-overview` の
      使用率でノード色分け・割当額で親子線の太さ・一覧に上限と利用可能額) と
      コスト分析 (Budget タブに用途別の集計バー。固定デモ数値は置かない)。固定デモ数値は置かない。
  - P4: 現行 API の deprecated 化→データ移行 (`selfdev_orders` → `hierarchy_*`)→削除。受入: 現行ルート・テーブル・UI 参照がゼロ + 全テスト緑。
  - P4 実行計画 (2026-12-11):
    - P4a (非破壊): 非推奨化の明示。`configureSelfDevOrderRoutes` と `SelfDevOrderRouteDeps` に KDoc で
      hierarchy 移行先を案内する。挙動は変えない (無効化は従来どおり `orderSettings.enabled` の 503 gate)。
    - P4b (非破壊): 移行 mapping の確定と dry-run (件数・対応プレビュー)。移行は新規 migration で行い、既存行は消さない。
    - P4c (破壊的): 移行の適用→現行の削除。手順は下記「P4c 実行計画」に固定し、実行は別途合意後。
      合意の材料は P4b の dry-run 結果 (件数・対応プレビュー) とする。
  - P4b mapping (2026-12-11 決定。`P4bMappingTest` で dry-run):
    - root 現行 order → project Activity 配下の mirror Order。ACTIVE→IN_PROGRESS、STOPPED→CANCELLED、
      STOP_REQUESTED→IN_PROGRESS + 停止の改変要求 (REQUESTED、status→CANCELLED)、PAUSED→IN_PROGRESS (旧状態を注記)。
    - 子 order → 子 mirror Order (親子維持)。cycle 履歴は移さない (記録は移行後のみ。旧テーブル削除で消える)。
    - 予算・assignee は移さない (予算は P3 の新 Budget で作り直す)。
  - P4c 実行計画 (2026-12-11。実行は未承認のため着手しない。順序と受入だけを固定する):
    - c1 合意: P4b dry-run の件数・対応プレビューを提示し、本番調整 (実施日時・書込停止の周知) と共に承認を取る。
    - c2 書込停止: `orderSettings.enabled=false` (503 gate) で現行 order 系の書込を止める。hierarchy 側は通常動作。
    - c3 直前 backup: 日次 CronJob の直近世代を確認 (`docs/runbook-db-backup-restore.md` §2)。無ければ手動取得。
    - c4 V82 移行適用 (INSERT のみ。既存行は消さない): P4b mapping 通りに mirror Order (+ STOP_REQUESTED 分の改変要求) を作る。
      冪等にし、適用後に「現行件数 = mirror 件数 (+改変要求数)」を照合する。不一致は c3 に戻る (リストア)。
    - c5 V83 旧テーブル drop + コード削除 (同 PR で一体にし、分離しない):
      REST (`SelfDevOrderRoutes` 全 23 経路の登録)・`SelfDevOrderRepository` / `SelfDevOrderAssignmentRepository`・
      `selfdev_orders` 系テーブル (V23・V25〜V29・V42・V49・V53・V58 由来の drop は新規 migration で行い既存 migration は触らない)・
      MCP (`McpOrderTools` と配線)・autopilot (`OrderWatch`、`OrderCycleGoalStop`、`LlmStopJudgeWiring/Job`、`SelfDevOrderSettings`)・
      UI (Orders 画面・`ApiClient` order 系・`Navigation` entries)・chat (`ChatToolExecutor` の order 参照)。
      参照側 (`ProjectRepository`、`ProjectDrain`、`ProjectBackfill`、`SelfDevOperatorRepository`、`ProjectChatActionRepository`) も同時に切る。
      `MigrationChainTest` の期待版に V82・V83 を追加する。
    - c6 受入: `selfdev_orders` / `SelfDevOrder*` / `kivra_order_*` の grep がゼロ + 全テスト緑。
      失敗時はコード revert (V83 適用済み DB には戻さない。DB は c3 の世代へリストア)。
    - c7 ロールバック則: c4 までは DB リストアで戻る。c5 以降の戻しは revert PR + リストアの組合せとし、部分的な戻しはしない。
  - P4c 実施結果 (2026-12-11。working tree のみ。DB への適用なし。ブランチ `wt/kivra-ui-shell`、未コミット):
    - V82 (`V82__hierarchy_p4c_mirror.sql`) は INSERT のみ・冪等 (NOT EXISTS ガード)。fresh DB では no-op。`HierarchyP4cMirrorTest` (H2) 緑 + `MigrationChainTest` に V82 追加。dev で read-only dry-run Job (root order 3 件 PAUSED・project 1 件・STOP_REQUESTED 0・hierarchy root なし。Job は削除済み)。
    - V83 (`V83__hierarchy_p4c_drop_orders.sql`) は order 系 6 テーブル drop + 生存側の detach。V82 root ガード付き。`MigrationChainTest` + hierarchy 緑。`MigrationExpandOnlyTest` に V83 の 11 件 (selfdev_tasks detach 5 + drop 6) を許可リスト追加。
    - コード削除: order routes・repos・McpOrderTools・OrderWatch・LlmStopJudge 配線/job/store・SelfDevOrderSettings・chat ORDER_*・order UI 画面/route/nav。`SelfDevEnv` 等の共有部は移設し重複させない。`ProjectChatActionRepository.refresh()` は ORDER 提案の失効のみに縮小。
    - 受入: main 側の旧 order loop 参照は grep ゼロ (hierarchy `HierarchyOrderDetail` の誤検出のみ)。`:kivra-app:test` 2264 件 0 失敗・`:kivra-compose-ui:jvmTest` 緑 (JDK 21)。MariaDB 実機は未実施 (docker daemon なし。H2 のみ。CI が MariaDB を担う)。V70+ は dev 未デプロイのため V82 の本番対象はまだ無い。
  - P4 削除対象 (2026-12-10 時点の棚卸し。P2/P3 完了後に着手):
    - REST 23経路 (`SelfDevOrderRoutes`): `/api/selfdev/orders*`、`/api/selfdev/stop-requests*`、
      `/api/projects/{projectId}/orders*`、`/api/projects/{projectId}/approvals`、chat actions の confirm/dismiss。
    - DB: `SelfDevOrderRepository`、`SelfDevOrderAssignmentRepository`、`selfdev_orders` 系テーブル
      (V23・V25〜V29・V42・V49・V53・V58。削除は新規 migration で drop し既存は触らない)。
      参照側: `ProjectRepository`、`ProjectDrain`、`ProjectBackfill`、`SelfDevOperatorRepository`、`ProjectChatActionRepository`。
    - MCP: `McpOrderTools` (`kivra_order_create/list/get/request_stop/extend/resume` 他) と配線。
    - autopilot 連携: `OrderWatch`、`OrderCycleGoalStop`、`LlmStopJudgeWiring/Job`、`SelfDevOrderSettings`。
    - UI: 現行 Orders 画面と `ApiClient` の order 系メソッド、`Navigation` の entries。
    - chat: `ChatToolExecutor` の order 参照。project chat/member 自体は残す (対象外)。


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
- Task の親子と依存分離 (§6.1 相当): `Dependencies.kt` + V74 で親子 FK と依存テーブルを分離。
- Message トポロジー (§7.1〜§7.2): `canSendMessage` + `resolveMessageRelation` が Network 型 (Activity) / ドメイン限定 (Order) / ツリー型 (Task) を実装。
  Order→子 Task 送信は全体仕様の設計案注記 (※) 通りに存置し、双方向成立用とする。
- Perm 分類 (§8.1〜§8.2): `ExecPerm` / `DomainBindPerm` / `ScopedBindPerm` を型分離。Activity/Order は `BindPermHolder` のみ、Task は `ExecPermHolder` のみ。
  Bind を Exec として行使する経路は無い。
- Bind ルール案 (§8.3): `checkBindAssignment` の分岐 (`ACTIVITY_TO_CHILD_*` / `ACTIVITY_TO_OWN_ORDER_*` / `ORDER_TO_CHILD_*` / `ORDER_TO_OWN_TASK_EXEC`) は
  全体仕様表と一致。比較演算子 `covers` (同一 resource・actions 部分集合・付与側制約 ⊆ 要求側制約) は確定ルールとして採用し、
  全検証経路 (作成・改変・委譲・standalone 付与) で強制する。
  `TASK_TO_CHILD_EXEC` (親 Task の部分集合委譲) は 2026-12-19 に完全廃止 (子 Task の付与は Order のみ)。
  `ROOT_BOOTSTRAP` (創世記録) は確定仕様として追加し、作成外の付与経路では拒否する。
- Bind holder の一貫性 (§19): 廃止 (2026-12-19)。Domain Bind と Scoped Bind は独立した権限集合であり、
  Scoped ⊆ Domain の制約は設けない (`checkBindConsistency` は検証から外す)。相互変換も不可。
- 失効カスケード・上限突破不可 (§8.6): `PermissionManager.revokeDetailed` + `RevocationService` で派生連鎖失効と巻き戻し。Message・自己改変による上限突破は検証層で拒否。
- 自己改変フロー・Revision 紐付け (§9.2〜§9.4): `ModificationRequest(expectedRevision)` + `checkModificationRevision` + `ModificationApplier`
  (閉じたパス集合のみ適用: Activity name/description/status、Order/Task title/description/status) で実装。

### 乖離・暫定 (全体仕様 §19 に対応)

- Task の改変権限・Revision: 確定・実装済み (2026-12-09、V79)。子への Exec 委譲 (`TASK_TO_CHILD_EXEC`) は 2026-12-19 に廃止し、
  子 Task の付与は Order のみ (Domain/Scoped の割り当て規則詳細も 2026-12-19 に独立として確定。Task への Bind Perm は付与しない)。
- ライフサイクル: Task は確定・実装済み (2026-12-09。最新の実行イベントを反映、再実行で再開)。
  Activity / Order も確定・実装済み (2026-12-10。状態遷移表を `checkActivityStatusTransition` / `checkOrderStatusTransition` で強制)。
  Activity: ACTIVE↔SUSPENDED・→ARCHIVED (ARCHIVED は終端)。Order: OPEN→IN_PROGRESS→COMPLETED/CANCELLED・OPEN→CANCELLED (終端あり、スキップ不可)。
- `covers`: 確定・実装済み (2026-12-11)。同一 resource・actions 部分集合・付与側制約 ⊆ 要求側制約で判定する。
  Domain/Scoped 間の関係は 2026-12-19 に確定: 独立した権限集合 (Scoped ⊆ Domain 制約なし、相互変換不可)。
  holder の一貫性 (`checkBindConsistency`) は 2026-12-19 に廃止。
- Root の初期権限の発行元: 確定・実装済み (2026-12-09)。Root に親はいないため検証対象がなく、
  作成を許可された運営者 (ORDER_MANAGE) の主張を `ROOT_BOOTSTRAP` の自己辺 (granter = target = Root) として記録する。
  発行元は最初のブートストラップ操作であり、単一 Root 制約 (§2) により後から差し替えはできない。
  自己辺の失効はカスケード均一適用により全体に及ぶ。`grant` 経路での付与は不可。
- 権限失効の実行中 Run への反映: 状態遷移は 2026-12-19 に確定。RUNNING は停止要求で `CANCELLING` に遷移し、
  exkes の停止確認を経てから `CANCELLED` にする (停止確認前に CANCELLED にしない)。停止失敗は再試行と通知。
  権限失効後は新規の権限利用を拒否する。exkes とは `ExkesRunStopPort` で連携する (`KIVRA_EXKES_BASE_URL` 設定時。
  階層 Run の実行側の資源は `kivra-run-<runId>` の Workspace / Runtime を前提とする)。
- 技術スタック: 全体仕様案の Spring Boot / React / NATS JetStream に対し、実装は Ktor / Compose Multiplatform Wasm / ai-scheduler 駆動。
  MariaDB + Flyway・OIDC・Kubernetes・OpenBao/Qorynth 方針は一致。テーブル名は `hierarchy_*` prefix 付きで §15 案を具体化 (V73・V74・V78)。
- UI: 全体仕様 §13 の Control Center 構想に対し、現状は最小 UI + API 先行。対応付け・差分は `19-control-center-ui.md` に維持し、本書では重複させない。
- Operation 種類: `noop` / `manual` / `polling` / `reactive` / `Custom` を定義し、未知・未配線は fail-closed で拒否する。
  polling の `intervalSeconds` は作成・更新時に検証する (5〜3600 の整数。2026-12-09 に確定)。
  実行方式は確定・実装済み (2026-12-11。定期=poller tick、イベント=到着 push + pending pull、手動=明示実行口、常駐=なし)。
  scheduler callback 配送も確定・実装済み (2026-12-13 に確認。callback 受け口 + `SchedulePollLoop` の二経路、
  `(jobId, scheduledAt)` の永続重複排除、時間窓 (未来 5 分・遅延 24 時間) の外は拒否、シークレット未設定は 503)。
  `manual` / `reactive` の未登録ハンドラ拒否は 2026-12-19 に確定。reactive の標準配線は受領記録 (`ReactiveAcknowledgeOperation`)
  で確定 (2027-01-02)。manual は passive のまま (人間の駆動)。polling の振る舞い本体は未配線維持で確定 (2027-01-02、確定表 #9)。
  配線ごとの業務処理 (上書き) は配線時の登録で与える。
