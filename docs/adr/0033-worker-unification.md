# ADR 0033: 実行主体を worker に統一する

- ステータス: 提案(Proposed)。運用者の承認待ち。承認まで実装は始めない(この PR は文書だけ)
- 日付: 2026-12-08
- 関連: ADR 0015(order 状態機械、`OrderActor`)、ADR 0020(assignee とロール)、ADR 0021(LLM 停止承認、`AI_APPROVER`)、ADR 0022(プロジェクトスコープ、`project_members` V51)、ADR 0023(チャット、`project_chat_actions`)、ADR 0024(order assign、V61)。マイグレーションは tracked 最新 V67。主チェックアウトに未コミットの hierarchy 作業(V68/V69 名乗り)があるが、どのブランチにもコミットされていないため、本ブランチは連続性規則(MigrationExpandOnlyTest)に従い V68 から使う。hierarchy 側が先にマージされた場合は本ブランチ側で付け替える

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
2. **段階1(記録の統一、加法のみ、V68〜)**: `workers` / `worker_identities` を追加し、assignee から view とバックフィルを作る。events と audit に `worker_id` / `kind` を追加し、チャット/MCP の AI 操作に AI を記録する。`audit_events.actor` の接頭辞規約を適用(新規行のみ)。

追記(2026-12-09): V68(`workers` + `worker_identities` + assignee/members/有効トークンからのバックフィル)を実装済み。`MigrationChainTest` に V68 テストを追加し、全10件が通過した。なお当初 V70 で作成したが、連続性規則により V68 に付け替えた。
追記(2026-12-09): V69(6表への worker 参照列: order_events.worker_id、stop_requests の requester/decider、tasks の created_by/approved_by、audit_events.worker_id、assignments の assigned_by、chat_actions.worker_id。いずれも NULL 可 FK、バックフィルなし)を実装済み。chain 11件・expand 3件が通過した。kind 列は見送った(kind は workers への JOIN で導出できるため列を増やさない。audit の接頭辞規約は stage 2 の書き手側で適用する)。
追記(2026-12-09): 書き手側の第1弾として `WorkerRepository`(owner key / token hash / ID の読み取り専用解決)を新設し、`SelfDevOrderRepository` に組み込んだ。停止要求の INSERT(requester_worker_id)、承認の UPDATE(decider_worker_id、HUMAN/LLM 両方)、全 order イベント(worker_id、actorKey から解決、未紐付けは NULL)が記録される。`WorkerRepositoryTest` 2件が通過した。
追記(2026-12-09): 書き手側の第2弾として assignee/token 書き込みの dual-write を実装した。新規作成・seed・復旧→workers 行、ロール/状態変更→kind/state 同期、メンバー結合/解除→KEYCLOAK_SUB identity 追加/削除(合成キーは対象外)、トークン発行/失効/無効化時の取り消し→TOKEN identity 追加/削除。`RolesBootstrap` はリポジトリ経由のため自動で対象になる。`WorkerDualWriteTest` 3件が通過し、既存の assignee/token/auth スイートにも回帰なし。
追記(2026-12-09): 書き手側の第3弾として残りの主体列を埋めた。task 作成(submit/計画/周開始)の `created_by_worker_id`、task 承認の `approved_by_worker_id`(以上 owner key から解決)、assignments の `assigned_by_worker_id`(actor_ref から逆算できないためルートが principal から解決して渡す。`assign`/`reassign` に任意引数を追加)、チャット AI 提案の `worker_id`(AI principal の worker。未設定時は NULL。`Application` で配線)。`WorkerDualWriteTest` に3件追加し、6/6 が通過した。周開始・MCP・チャット・task API の既存スイートにも回帰なし。
追記(2026-12-09): 監査の接頭辞規約(裁定8)を適用した。`AuditEntry.workerId` を新設し `audit.append` の choke point で書き込む(verifyChain のハッシュ対象には含めない。旧行の検証を保つため。理由はコードに記録)。管理系 Run パス(hold/解除/取消要求/無所有取消/3種の解放)は owner key を worker に解決し、種別接頭辞(`human:`/`ai:`/...)を付ける。未紐付けキーは原文のまま(再ラベルしない)。`coding-runtime` は `system:coding-runtime` に統一(既存の `system:pr-review` 等と整合)。`AgentManager` の `agent-manager:`、`selfdev-runner`、`gateway`、汎用 `transition()` の lease 系 actor は stage 3(lease holder 紐付け)の残件。`WorkerRepositoryTest` に1件追加し、3/3 が通過。管理系ルート・監査・lease・coding 系の既存スイートにも回帰なし。
追記(2026-12-09): 段階2の第1弾として `isAi` の worker-kind シャドウ比較を実装した。`GuardAccess.workerKind` を新設し、`PermissionGuard` に任意の worker 解決関数を追加。SHADOW/ENFORCE で照合し、不一致は固定フィールドのみで警告ログ(判定自体はロール従来通りで不変)。OFF では読みに行かない。`Application` の共有 guard に配線した。`PermissionGuardTest` に2件追加し、13/13 が通過。ガード依存スイートにも回帰なし。
追記(2026-12-09): 段階2の第2弾として API の `worker_id` 併記を実装した。`MeResponse` に `workerId`/`kind`(未紐付け時は null)、`AssigneeResponse` と `ProjectMemberResponse` に `workerId`(現状は assigneeId と 1:1、同値を入れる。UI モデル側も任意併記)。`/me` のプライバシー検査(他者の id・表示名・owner key の非漏洩)は維持し、自分の worker のみ返す形に更新した。`SelfDevAssigneeRoutesTest` に1件追加し、24/24 が通過。UI 353件、project/メンバー系にも回帰なし。残件: UI 表示の worker 基準化、`KIVRA_SELFDEV_AI_PRINCIPAL` の seed 格下げ、stage 3 以降。
追記(2026-12-09): 段階2の第3弾として `KIVRA_SELFDEV_AI_PRINCIPAL` を seed に格下げした。`assigneeAccess`(SHADOW/ENFORCE) は env キーを参照せず、ストアが役割を決める。未紐付けは従来の既定、ストア停止・不在時は一律 FAILED(従来の AI 例外を廃止しフェイルクローズ)。legacy(今日のルール: OFF と SHADOW の acting)は不変。AI 拒否の veto(humanOnly、assignee 管理の legacy veto、MCP の isAi 振り分け)は残し、env キーは「与えないが拒否は維持する」方向にした。テストは RolesBootstrap の seed を模して AI キーをバインドする形に更新した。auth/ガード/MCP/チャット/task 系 330 件超に回帰なし。
追記(2026-12-09): UI の worker 基準化(第1弾・互換のみ)として、照合の基準を `workerRef`(workerId ?: assigneeId)に寄せた(`ApiAssignee`/`ApiProjectMember` に追加、`memberCandidates`、担当選択、一覧の表示名解決)。表示自体は不変(現状 workerId == assigneeId のため)。旧ペイロード(workerId なし)も読める。`ProjectMembersRulesTest` に2件追加し、UI 355/355 が通過、wasm コンパイルも確認済み。視覚的な切り替え(種別バッジ等)は workerId が assigneeId と乖離する stage 3 以降に判断する。残件: stage 3 以降(lease holder 紐付け、AI の担当可)。
3. **段階2(参照の切り替え)**: API に `worker_id` を併記し、UI の表示を worker 基準にする。`PermissionGuard` の isAi を `worker.kind` から求める(shadow で比較)。`KIVRA_SELFDEV_AI_PRINCIPAL` を seed に降格。
追記(2026-12-09): 段階3の第1弾として lease holder の紐付けを実装した。V70(`holder_worker_id` を `development_runs` / `coding_attempts` に追加、いずれも NULL 可 FK、履歴は NULL。固定IDの SYSTEM seed 2行(`0000...0001`=orchestrator、`0000...0002`=selfdev-runner)。`WorkerRepository.findIdByIdentity` を新設し、`findHolderWorkerId` が holder 文字列を解決する(system 2件は固定対応、他は AGENT_SUB identity 経由。未紐付けは NULL)。`SqlLeaseStore.acquire` が holder を記録し、`release`/`releaseAll`/管理系の無所有取消がリンクをクリアする(`lease_owner` の文字列は不変)。`CodingAttemptRepository.claim` が `claimed_by` の worker を記録する(AGENT_SUB は未登録のため当面 NULL)。解決不能は NULL に倒すが、DB 異常はそのまま投げる(fail-open するのは解決のみ)。`Application`/`SelfDevWiring`/routes の実配線に worker 解決を渡した。`MigrationChainTest` に V70 テストを追加し、12/12 が通過。`LeaseStoreTest` と `WorkerRepositoryTest` に各1件追加し、13/13・4/4 が通過。lease/coding/admin/routes/wiring 系にも回帰なし。既知の債務: `ProjectBackfillTest`・`ProjectScopeReadTest`・`ProjectRoutesTest`(backfill 1件)の12件は本ブランチ上で失敗する(原因は stage 3 ではなく stage-1/2 の writer が V68/V69 スキーマを要求するため。pre-V52 の部分履歴では workers 表・worker 列が無く INSERT/JOIN が投げる。マージ時に判断する: 対象テストの見直し、または writer 側の旧スキーマ対応)。
残件: `holder:` 接頭辞の適用、agent linkage(AGENT_SUB 登録)、AI の担当可(ADR 0024 改訂)。
追記(2026-12-10): 既知債務12件を解消した(全2948件が通過)。原因は stage-1/2 の writer が新スキーマを要求し、部分履歴テスト(≤V51)が通らなくなっていたこと。方針: worker 連結は「不明時は NULL」がデータモデル自体の意味なので、新コードが旧スキーマでも動くよう狭い耐性を入れた(fail-open するのは連結の解決のみ。検証・認可の fail-closed は不変)。実装: `isMissingWorkerArtifact`(worker 成果物 + 不在表現の narrow sniff)、読み取りの fail-open、dual-write の skip、INSERT/UPDATE の新旧フォールバック(`legacyWorkerFallback`、フォールバックは worker 列を除いた worker 化前と同一文)、監査 append の読み取り明示列化 + 書き込みフォールバック。lease/取消/claim の holder UPDATE も同様。AGENT_SUB を持たない旧スキーマでは claim が登録不能のため NULL になる。2つの落とし穴と対策(コードに記録): (1) ネストした `transaction()` から逃げた例外は catch しても外側トランザクションを道連れにする。try/catch は必ず内側(文の周囲)に置く。(2) silent-skip した helper の後に「例外なし = 成功」と見なさない。`ensureAgentWorker` は再読込で作成を検証する。どちらも専用テストと12件の回帰で担保する。
追記(2026-12-09): 段階3の第2弾として `holder:` 接頭辞と agent 連結を実装した。`DevelopmentRunRepository.auditSubject` に holder 分岐を追加(owner-key 形でなければ holder 解決を試み、解決すれば `holder:<原文>` + worker_id。`agent-manager:<holder>` は内側を解決する。未解決は原文のまま)。`WorkerRepository.ensureAgentWorker` を新設し、`CodingAttemptRepository.claim` が同一トランザクションで AGENT worker + AGENT_SUB identity を登録(競合は identity キーで潰し、敗者は勝者の行を読み直す)して `holder_worker_id` に書く。claim 以外の attempt 遷移は holder を引き継ぐため変更なし。coding 監査は `auditIn` を choke point 化し、解決可能な actor を `holder:` 化 + 連結する(未解決・workers 未配線は従来通り)。`WorkerRepositoryTest` に2件、`CodingAttemptRepositoryTest` に1件追加し、6/6・12/12 が通過。db 全体 + routes/selfdev 系 588件中、新規失敗は0(既知の11件のみ。前回記録の通り stage-1/2 由来で holder 無関係を確認)。残件: `auto-recovery`/`gateway` 等の固定 actor は worker 行が無く原文のまま。AI の担当可(ADR 0024 改訂)は stage 4。
追記(2026-12-09): 段階4として AI を担当に解禁した(ADR 0024 に追補)。`SelfDevOrderAssignmentRepository.validate` の AI 除外を外し、グローバル AI・プロジェクト AI ロールのメンバーに assign できる。`ProjectMemberRepository.list`/`ProjectMemberRow` の `assignable` も AI を含める。UI と MCP はサーバー値と共有検証に従うため変更不要。AI_APPROVER(LLM)は除外のまま(判定者であり作業者ではない)。割り当ては情報であり認可を変えない: `ORDER_ASSIGN` 権限も actor 拒否も不変。`SelfDevOrderAssignmentRepositoryTest`・`ChatToolExecutorTest` を更新し、AI 受理と LLM 拒否を検証。検証: 全2407件中、新規失敗は0(12件の既知債務のみ)。ついでに stage-2 の積み残し(`TaskRequestRoutesTest` の AI 未バインド)を同パターン(AI assignee にバインド)で修正し、15/15 が通過。
残件: 旧列・旧 API の廃止時期(別判断)。
追記(2026-12-09): マージ準備として main 追随とリナンバーを行った。hierarchy が V68〜V74 で先に着陸したため、自ブランチの V68/V69/V70 を V75/V76/V77 に付け替えた(ファイル名・chain テスト・コード内コメント。ADR 本文の履歴記述は当時のまま残す)。`wt/worker-step0` を origin/main(#92/#93 まで) にリベースし、衝突は `MigrationChainTest` の1件のみ(main 側 V68〜V74 を保持し自件を V75〜V77 で追加、期待版を 31..77 に)。リベース後の全スイート: kivra-app 2576件中、新規失敗0(既知12件のみ。メッセージを確認し holder/AI 解禁無関係・従来と同一であることを検証)。UI 371/371、wasm コンパイル通過。マージは既知12件(部分履歴×stage-1/2 writer。`migrateBeforeContract` 系: Backfill 5、ScopeRead 6、ProjectRoutes backfill 1)が残るため未実行。対応案: (a) writer の旧スキーマ耐性(本番挙動を変えるため別判断が必要)、(b) 赤のままマージして後続対応(明示的指示が必要)、(c) 当該テストの隔離。いずれも本追記では決めない。
4. **段階3(lease holder の紐付け)**: `orchestrator:1` / `selfdev-runner` / agent sub を worker として登録し、`holder_worker_id` を追加する。`lease_owner` の文字列は変えない。
5. **段階4(AI を担当可能に)**: ADR 0024 を改訂し、AI worker を order 担当に許可する。旧列と旧 API の廃止は別途判断する。

## 非決定事項(この ADR では決めない)

- 旧列(`assignee_id` 系、`*_by` 生値、`audit_events.actor` 文字列)と旧 API の廃止時期。併記を2リリース維持した後の別判断とする。
- `lease_owner` に worker_id を直接入れる変更(推奨は紐付け列のまま)。
- AI 担当解禁後の認可設計の詳細(ADR 0024 改訂時に扱う)。
- リーダー lease の generation とアプリ時計の不整合(`LeaderLeaseRepository`、スコープ外だが lease 統合時に再確認する)。

## 影響を受けるファイル(予定。実装 PR で確定する)

- 新規: `V68__workers.sql` 以降(3〜5本。未コミットの hierarchy 作業と番号が衝突した場合はマージ時に付け替える)、`workers` / `worker_identities` のリポジトリ、`WorkerKind` ドメイン(`kivra-core`)。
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
