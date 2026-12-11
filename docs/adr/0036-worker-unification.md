# ADR 0036: 実行主体を worker に統一する

- ステータス: 提案(Proposed)。運用者の承認待ち。承認まで実装は始めない(この PR は文書だけ)
- 日付: 2026-12-08
- 関連: ADR 0015(order 状態機械、`OrderActor`)、ADR 0020(assignee とロール)、ADR 0021(LLM 停止承認、`AI_APPROVER`)、ADR 0022(プロジェクトスコープ、`project_members` V51)、ADR 0023(チャット、`project_chat_actions`)、ADR 0024(order assign、V61)。マイグレーションは tracked 最新 V74(hierarchy の V73/V74 が main にマージ済み)。本 ADR の実装は連続性規則(MigrationExpandOnlyTest)に従い V75 以降を使う

## 背景

- 実行主体(「誰が」操作・作業を行ったか)の記録が、互いに無関係な ID 空間で併存している。assignee_id(ULID 26桁)、owner_key(Keycloak sub)、actor_ref(12桁 hash)、lease_owner(固定文字列 `orchestrator:1` / `selfdev-runner`)、claimed_by(agent の sub)、`agents.agent_id`。assignee と lease worker をつなぐ FK や写像はコード上に無い。
- `audit_events.actor` に種類の違う値(lease owner、`agent-manager:<id>`、接頭辞なし sub、`human:<sub>`、`auto-recovery` など)が混在し、接頭辞の規約が無い。
- AI/HUMAN の区別が停止要求にしか効いていない。pause・resume・承認などは `OrderActor.HUMAN` 固定で、チャット AI 由来の操作も人間名義で記録される。
- `worker` が3つの意味(lease 保持者 / `*Worker` 周期ジョブ / 一般名詞)で使われ、`agent` と `worker` も同じ概念を指している(`AgentManager` の引数は `workerId`)。
- 「捜査」に相当する専用機能はコード上に無い。`ops-investigation` は `ReaperTest` 内の `hold_reason` 値にすぎず、Hold を設定する運用経路(REST/UI)は未配線である。よって本 ADR は捜査を独立概念にせず、「操作一般の実行主体」の統一として設計する。Hold reason はデータのまま残し、実行主体だけを worker に寄せる。

## 決定

### 1. 用語の二層化

- **`worker`(新)**: 操作・作業を実行する主体。HUMAN / AI / AGENT / SYSTEM / LLM を含む。ユーザー依頼の「実行主体」に対応する。
- **`lease holder`(既存の改名)**: Run/attempt のリースを保持するプロセス。`lease_owner` と `claimed_by` が該当する。`lease worker` とは呼ばない(新 `worker` と衝突するため)。UI 文言の「worker が掴んでいます」は「Run が実行中です」に差し替える。

### 2. 未決定事項の裁定

1. **「捜査」の扱い**: 独立概念にしない。操作一般の統一でカバーする。`hold_reason` の値域は変えない。
2. **統一の深さ**: 内部ドメインは `worker` に寄せる。テーブル名・API の `assignee_id` は当面据え置き、`worker_id` を併記して2リリース維持する(破壊的変更なし)。
3. **PC/k8s agent**: 新 kind **`AGENT`** として worker に含める。SYSTEM(タイマー・安全ガード)とは区別する。`OrderActor` に `AGENT` を追加する。遷移権限は AI 主体と同等(停止要求のみ可。承認・再開・一時停止・却下は不可)。

追記(2026-12-09): AGENT の遷移権限を実装済み(`checkOrderTransition` の `STOP_NOT_APPROVED` で AI と AGENT を拒否。停止要求辺は `SYSTEM` 以外を許可するため AGENT も要求可)。`WorkerKind`(kivra-core)を新設し、`OrderStatesTest` に AGENT の辺と専用テストを追加した。
4. **`lease_owner`**: 文字列の値は変えない(文字列比較の fencing への影響を避ける)。紐付け用の `holder_worker_id` 列を足すだけにする。
5. **既存 AI ロール行の kind 導出**: 移行時に実データで確認する。既定の写像は AI→AI、`AI_APPROVER`→LLM、その他→HUMAN。`selfdev_assignees` のロール AI を持つ行が全て AI kind とは限らないため、バックフィル前に件数を数える。
6. **チャット AI の記録**: ADR 0023 との整合を優先し、当面は人間名義のまま + AI 由来タグ(`project_chat_actions.origin='AI'`)を残す。加法として `worker_id`(人間の worker)と `origin_kind` を併記し、将来 AI を独立主体として記録する余地を残す。
7. **`AI_APPROVER`(LLM)**: 独立 kind `LLM` のままにする(既存 `OrderActor.LLM` を維持)。AI の一種にまとめない。
8. **`audit_events.actor`**: 既存行は書き換えない(hash 連鎖のため)。新書き込みから接頭辞規約 `human:` / `ai:` / `agent:` / `system:` / `llm:` / `holder:` を適用し、`worker_id` 列を追加する。

### 3. データモデル(加法のみ)

- 新規 `workers(worker_id CHAR(26) ULID PK, kind, display_name, state, project_id NULLABLE, version, created_at)`。第一候補は既存 `selfdev_assignees.assignee_id` の流用(view で互換)。
- 新規 `worker_identities(worker_id, identity_kind, subject)`。`identity_kind` は `KEYCLOAK_SUB` / `TOKEN`(`kvt_`) / `AGENT_SUB`。`selfdev_assignee_members(owner_key)` と agent sub を吸収する。
- `KIVRA_SELFDEV_AI_PRINCIPAL` 環境変数は identity の seed に格下げする。
- `kind` はロールから分離して維持する。ロールは「何ができるか」、kind は「何者か」。
- system 系の固定文字列(`orchestrator:1`、`selfdev-runner`)は `kind=SYSTEM` の worker として登録し、対応付けテーブルで紐付ける。

### 4. 段階導入

1. **段階0(用語整理、コード変更なし)**: 本 ADR。`worker`=実行主体、`lease holder`=リース保持者。UI 文言の差し替え。
2. **段階1(記録の統一、加法のみ、V75〜)**: `workers` / `worker_identities` を追加し、assignee から view とバックフィルを作る。events と audit に `worker_id` / `kind` を追加し、チャット/MCP の AI 操作に AI を記録する。`audit_events.actor` の接頭辞規約を適用(新規行のみ)。

追記(2026-12-09): 別ブランチの試作(未マージ)で、`workers` + `worker_identities` + assignee/members/有効トークンからのバックフィルを実装し、`MigrationChainTest` の追加テストが通過した。試作時の番号(V68)は main で別のマイグレーションが使用済みのため、実装 PR では V75 以降に振り直す。
追記(2026-12-09): 同じ試作(未マージ)で、6表への worker 参照列: order_events.worker_id、stop_requests の requester/decider、tasks の created_by/approved_by、audit_events.worker_id、assignments の assigned_by、chat_actions.worker_id。いずれも NULL 可 FK、バックフィルなし)を実装済み。chain 11件・expand 3件が通過した。kind 列は見送った(kind は workers への JOIN で導出できるため列を増やさない。audit の接頭辞規約は stage 2 の書き手側で適用する)。
追記(2026-12-09): 書き手側の第1弾として `WorkerRepository`(owner key / token hash / ID の読み取り専用解決)を新設し、`SelfDevOrderRepository` に組み込んだ。停止要求の INSERT(requester_worker_id)、承認の UPDATE(decider_worker_id、HUMAN/LLM 両方)、全 order イベント(worker_id、actorKey から解決、未紐付けは NULL)が記録される。`WorkerRepositoryTest` 2件が通過した。assignee 書き込みの dual-write(新規 assignee への worker 行作成)は stage 2 の残件。
3. **段階2(参照の切り替え)**: API に `worker_id` を併記し、UI の表示を worker 基準にする。`PermissionGuard` の isAi を `worker.kind` から求める(shadow で比較)。`KIVRA_SELFDEV_AI_PRINCIPAL` を seed に降格。
4. **段階3(lease holder の紐付け)**: `orchestrator:1` / `selfdev-runner` / agent sub を worker として登録し、`holder_worker_id` を追加する。`lease_owner` の文字列は変えない。
5. **段階4(AI を担当可能に)**: ADR 0024 を改訂し、AI worker を order 担当に許可する。旧列と旧 API の廃止は別途判断する。

## 非決定事項(この ADR では決めない)

- 旧列(`assignee_id` 系、`*_by` 生値、`audit_events.actor` 文字列)と旧 API の廃止時期。併記を2リリース維持した後の別判断とする。
- `lease_owner` に worker_id を直接入れる変更(推奨は紐付け列のまま)。
- AI 担当解禁後の認可設計の詳細(ADR 0024 改訂時に扱う)。
- リーダー lease の generation とアプリ時計の不整合(`LeaderLeaseRepository`、スコープ外だが lease 統合時に再確認する)。

## 影響を受けるファイル(予定。実装 PR で確定する)

- 新規: `V75__workers.sql` 以降(3〜5本。番号は実装の時点で取り直す)、`workers` / `worker_identities` のリポジトリ、`WorkerKind` ドメイン(`kivra-core`)。
- 変更: `kivra-app` の `Permissions.kt`、`PermissionGuard.kt`、`RolesBootstrap.kt`、`ProjectMemberRepository.kt`、`AgentManager.kt`、`AgentApiRoutes.kt`、`AgentIdentity.kt`、`SelfDevConfig.kt`、`DevelopmentRunRepository.kt`、`ApprovalRepository.kt`、`DbAuditSink.kt`、order 系 routes/repository、MCP ツール、チャット実行系。`kivra-core` の `OrderStates.kt`(`OrderActor` に `AGENT` 追加)、`Lease.kt`。`kivra-compose-ui` の `PermissionRules.kt`、`AssigneeRules.kt`、モデル、文言。
- 文書: ADR 0020/0022/0023/0024 の追補、設計書 10/11 の用語調整。
- テスト: `RolesCoverageArchitectureTest`、`MigrationChainTest` への影響を実装前に確認する。

## 結果

- 「誰がやったか」が worker_id/kind で一本化され、AI・人・agent・system の区別が監査可能になる。
- 加法のみの段階導入により、既存データの互換と fencing の安全性を保つ。
- lease と実行主体の用語衝突が解消される。

## 既知の不整合メモ(実装時に直すか別 ADR にするか判断する)

- `ProjectMemberRow` の `assignable` 既定値(`role != "AI"`)と `list()` の実判定(プロジェクトロールが AI でなく **かつ** グローバルロールが `AI`/`AI_APPROVER` でない)のずれ。`list()` が正であり、既定値は表示用のフォールバックにすぎないが、紛らわしい。
- `Role` enum の `AI_APPROVER` が DB の CHECK 制約に無いずれ。UI 側のロール一覧の複製(`PermissionRules.kt`、`AssigneeRules.kt`)。
- `ApprovalRepository` が `audit_events.agent_id CHAR(26)` に agent sub を入れ、26文字超で黙って捨てる問題。

## 追記(2026-12-10): 重複していたモデルの解消

- `activity` / `message` / `modification` / `permission`(`kivra-app` にあった補助パッケージ)は、`kivra-core` の `core.hierarchy` と同じ設計を別の型で実装した二重実装だった。判定関数(`canManage` / `canSend` / `assignable` / `grant` / `approverFor` / `applyIfRevisionMatches`)とテストは `core.hierarchy` に移し、データ型は型付きモデルに統一した(PR #95)。
- したがって本 ADR の実装では、実行主体(worker)の型も `core.hierarchy` と同じ方針(型付き ID、`kivra-core` に置く)に合わせる。
