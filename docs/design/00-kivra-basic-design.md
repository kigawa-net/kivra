# **Kivra 基本設計仕様**

Kivraは、人間・AI・システムが協調して活動を管理し、要求の分解、作業の実行、組織構造の改変を自律的に行う活動管理基盤とする。

階層的な管理構造、Messageによるコミュニケーション、権限の割り当てと実行の分離を中核とする。

## **1. 基本ドメインモデル**

| エンティティ        | 責務               | 再帰構造 |
| ------------- | ---------------- | ---- |
| **Activity**  | 活動・組織・意思決定の管理    | あり   |
| **Operation** | Activityの振る舞いの定義 | —    |
| **Order**     | 要求・指示・作業方針の管理    | あり   |
| **Task**      | 具体的な作業の実行        | あり   |
| Run           | Taskの個別実行        | なし   |
| Artifact      | 成果物・実行結果         | なし   |
| Message       | エンティティ間の通信       | —    |
| Perm          | 権限の定義・割り当て       | —    |

GoalおよびProjectは独立したエンティティとして設けない。Projectと従来の運用活動をActivityに統合する。

Operationは独立した階層ではなく、Activityの振る舞いを定義する構成要素とする。

## **2. 全体階層構造**

**Root Activity**

Root Operation

開発管理

User Activity

Kivra開発

AI Activity

認証基盤の構築

Order

OIDC対応

Order

認証APIの実装

Task

トークン検証

Task

OpenCode

Run

テスト

Task

権限管理

Order

コードレビュー

Order

CI監視

System Activity

インフラ管理

AI Activity

死活監視

System Activity

予算管理

System Activity

Activity

Order

Task

Run

Activity、Order、Taskはそれぞれ独立した再帰的な階層構造を持つ。階層の深さは固定しない。

最上位はRoot Operationを持つActivityとする。

## **3. Activity**

Activityは活動の管理単位であり、子ActivityやOrderを管理する。

### **3.1 Activityの種類**

| 種類              | 管理・意思決定主体 |
| --------------- | --------- |
| User Activity   | 人間        |
| AI Activity     | AI        |
| System Activity | プログラム・ルール |

Activityの種類によって親子関係を制限しない。User・AI・Systemが混在したActivity Treeを構築できる。

### **3.2 Operation**

OperationはActivityの振る舞いを定義する。

```
interface Operation {
    suspend fun execute(context: ActivityContext)

    suspend fun onMessage(
        context: ActivityContext,
        message: Message
    )
}
```

Activity Typeが「誰が判断するか」を表し、Operationが「どのように活動するか」を表す。

### **3.3 Root Operation**

Root Operationは最上位ActivityのOperationである。

- 親Activityを持たない。
- Activity Tree全体の起点となる。
- 自己改変に親の承認を必要としない。
- 他のActivityと同じ基本データモデルを使用する。
- Control Planeによる安全制御には従う。

### **3.4 Activityの管理能力**

| 操作              | 可否      |
| --------------- | ------- |
| 子Activityの作成    | 可       |
| 子Activityの改変    | 可       |
| 子Activityの削除    | 可       |
| 自身のOrderの作成     | 可       |
| 自身のOrderの改変     | 可       |
| 自身のOrderの削除     | 可       |
| 自己改変            | 親の承認が必要 |
| 親Activityの直接改変  | 不可      |
| 兄弟Activityの直接改変 | 不可      |

Root Operationを持つActivityのみ、自己改変時の親の承認を免除する。

### **3.5 データモデル**

```
enum class ActivityType {
    USER,
    AI,
    SYSTEM
}

data class Activity(
    val id: ActivityId,
    val parentId: ActivityId?,
    val type: ActivityType,
    val name: String,
    val description: String,
    val operation: OperationDefinition,
    val domainBindPerms: Set<DomainBindPerm>,
    val scopedBindPerms: Set<ScopedBindPerm>,
    val revision: Long,
    val status: ActivityStatus
)
```

## **4. Order**

Orderは要求・指示を管理するエンティティである。

単なる静的な指示データではなく、子Orderの管理、他のOrderとの協調、自己改変申請を行う能力を持つ。

### **4.1 Orderの階層構造**

```
Activity
 ├── Order A
 │    ├── Order A-1
 │    │    ├── Order A-1-1
 │    │    └── Task
 │    └── Order A-2
 └── Order B
```

すべてのOrderは単一のActivityに所属する。子Orderも親Orderと同じActivityに所属する。

### **4.2 Orderの管理能力**

| 操作                 | 可否      |
| ------------------ | ------- |
| 子Orderの作成          | 可       |
| 子Orderの改変          | 可       |
| 子Orderの削除          | 可       |
| 自己改変               | 親の承認が必要 |
| 親Orderの直接改変        | 不可      |
| 兄弟Orderの直接改変       | 不可      |
| 他ActivityのOrderの改変 | 不可      |

Activityは自身に所属するOrderを改変できる。

### **4.3 自己改変の承認者**

| Orderの位置   | 承認者        |
| ---------- | ---------- |
| Activity直下 | 所属Activity |
| Order直下    | 親Order     |

すべてのOrderに自己改変の承認を必要とし、例外は設けない。

### **4.4 データモデル**

```
data class Order(
    val id: OrderId,
    val activityId: ActivityId,
    val parentId: OrderId?,
    val title: String,
    val description: String,
    val acceptanceCriteria: List<String>,
    val domainBindPerms: Set<DomainBindPerm>,
    val scopedBindPerms: Set<ScopedBindPerm>,
    val revision: Long,
    val status: OrderStatus
)
```

## **5. Task**

Taskは具体的な実行作業を担当するエンティティである。

ActivityとOrderが活動や要求を管理するのに対し、Taskは外部リソースに対する実際の操作を担当する。

### **5.1 Taskの階層構造**

```
Order
 └── Task A
      ├── Task B
      │    ├── Task D
      │    └── Task E
      └── Task C
           └── Run
```

Taskは再帰的に分割できる。親子関係と実行順序を表す依存関係は分離する。

### **5.2 Taskの責務**

| 責務 | 内容                   |
| -- | -------------------- |
| 調査 | 外部リソースからの情報取得        |
| 実装 | コード・設定・ドキュメントの変更     |
| 実行 | コマンド・API・MCP Toolの実行 |
| 検証 | テスト・動作確認             |
| 報告 | 親への作業結果の伝達           |

### **5.3 データモデル**

```
data class Task(
    val id: TaskId,
    val orderId: OrderId,
    val parentId: TaskId?,
    val title: String,
    val description: String,
    val execPerms: Set<ExecPerm>,
    val status: TaskStatus
)
```

Task自身の改変権限、子Taskの改変権限、Bind Permの保持については未定義とする。

## **6. Message**

MessageはActivity・Order・Task間のコミュニケーションを担う。

管理権限と通信権限は独立しており、Messageを送信できることは相手を改変できることを意味しない。

### **6.1 通信範囲**

**Activity Network**

他のActivityと自由に通信できる。自身のOrderにも送信できる。

**Order Network**

所属Activityおよび同じActivity内のOrderと通信できる。

**Task Network**

直接の親子間に限定した通信。兄弟や別系統のTaskとは直接通信できない。

### **6.2 Message送信権限**

| 送信元      | Activity宛  | Order宛           | Task宛      |
| -------- | ---------- | ---------------- | ---------- |
| Activity | 他のActivity | 自身のOrder         | 不可         |
| Order    | 所属Activity | 同一ActivityのOrder | 直接の子Task※  |
| Task     | 不可         | 直接の親Order        | 直接の親・子Task |

※Orderから直接の子Taskへの送信は、親子間の双方向通信を成立させるための設計案。

### **6.3 Messageの仕様**

Messageは非同期で送受信し、永続化する。受信側が停止している場合も保持する。

```
sealed interface EntityRef {
    data class Activity(val id: ActivityId) : EntityRef
    data class Order(val id: OrderId) : EntityRef
    data class Task(val id: TaskId) : EntityRef
}

data class Message(
    val id: MessageId,
    val sender: EntityRef,
    val recipient: EntityRef,
    val type: MessageType,
    val content: String,
    val conversationId: ConversationId,
    val replyToId: MessageId?,
    val createdAt: Instant
)
```

Messageの用途には、情報共有、質問、応答、作業依頼、提案、報告、通知を含む。

Messageそのものには改変権限や承認権限を持たせない。

## **7. Permission Model**

Kivraでは、権限を実行する能力と、権限を割り当てる能力を完全に分離する。

### **7.1 権限の分類**

| 権限                   | 責務                     |
| -------------------- | ---------------------- |
| **Exec Perm**        | リソースに対する実際の操作権限        |
| **Bind Perm**        | 権限を他のエンティティに割り当てる権限    |
| **Domain Bind Perm** | 自身の管理領域で使用できるBind Perm |
| **Scoped Bind Perm** | 子エンティティに引き継げるBind Perm |

### **7.2 エンティティごとの権限**

| エンティティ          | Domain Bind | Scoped Bind | Exec     |
| --------------- | ----------- | ----------- | -------- |
| Root Activity   | 可           | 可           | 不可       |
| User Activity   | 可           | 可           | 不可       |
| AI Activity     | 可           | 可           | 不可       |
| System Activity | 可           | 可           | 不可       |
| Order           | 可           | 可           | 不可       |
| Task            | 未定義         | 未定義         | 可        |
| Run             | 不可          | 不可          | Taskから適用 |

ActivityとOrderは外部リソースを直接操作できない。実際の操作はTaskに委譲する。

ただし、Message送信や子エンティティの管理など、Kivra内部の操作はExec Permとは別の認可機構で管理する。

### **7.3 権限の割り当てルール**

| 割り当て元    | 割り当て先                 | 使用する権限      |
| -------- | --------------------- | ----------- |
| Activity | 子ActivityのDomain Bind | Scoped Bind |
| Activity | 子ActivityのScoped Bind | Scoped Bind |
| Activity | 自身のOrderのDomain Bind  | Domain Bind |
| Activity | 自身のOrderのScoped Bind  | Scoped Bind |
| Order    | 子OrderのDomain Bind    | Scoped Bind |
| Order    | 子OrderのScoped Bind    | Scoped Bind |
| Order    | 自身のTaskのExec          | Domain Bind |

### **7.4 権限の割り当て例**

## **Activity A**

Domain Bind Perm

`read, write, delete`

Scoped Bind Perm

`read, write`

**子Activity B**

Domain Bind

read, write

Scoped Bind

read

**Order A**

Domain Bind

read, write, delete

Scoped Bind

read, write

**Task A**

Exec Perm

read, write, delete

Activity Aはdeleteを自身の管理領域で扱えるが、子Activityにはdeleteに関するBind Permを引き継げない。

### **7.5 データモデル**

```
sealed interface Perm

data class ExecPerm(
    val resource: ResourceRef,
    val actions: Set<Action>,
    val constraints: Set<Constraint>
) : Perm

sealed interface BindPerm : Perm

data class DomainBindPerm(
    val permissions: Set<ExecPerm>
) : BindPerm

data class ScopedBindPerm(
    val permissions: Set<ExecPerm>
) : BindPerm
```

```
interface BindPermHolder {
    val domainBindPerms: Set<DomainBindPerm>
    val scopedBindPerms: Set<ScopedBindPerm>
}

interface ExecPermHolder {
    val execPerms: Set<ExecPerm>
}
```

### **7.6 権限の不変条件**

- Bind PermはExec Permとして使用できない。
- Domain Bind PermからScoped Bind Permを生成できない。
- 保持する権限の範囲を超えた権限は割り当てられない。
- Messageによって権限を取得することはできない。
- 自己改変によって権限を不正に拡張できない。
- 権限の割り当て元を記録する。
- 上位の権限が失効した場合、派生した権限も失効させる。

## **8. Modification Model**

ActivityとOrderの改変および自己改変を共通の仕組みで管理する。

### **8.1 改変権限**

| 操作          | Activity       | Order | Task |
| ----------- | -------------- | ----- | ---- |
| 同種の子の改変     | 可              | 可     | 未定義  |
| 自身のOrderの改変 | 可              | —     | —    |
| 自己改変        | 親の承認           | 親の承認  | 未定義  |
| 親の改変        | 不可             | 不可    | 不可   |
| 兄弟の改変       | 不可             | 不可    | 未定義  |
| 自己改変の例外     | Root Operation | なし    | 未定義  |

### **8.2 自己改変フロー**

Activity / Order

Modification Request生成

親による改変内容の評価

APPROVED

権限・Revision検証

改変適用

履歴保存

REJECTED

拒否理由の保存

既存構成の維持

### **8.3 データモデル**

```
data class ModificationRequest(
    val id: ModificationRequestId,
    val target: EntityRef,
    val requester: EntityRef,
    val approver: EntityRef,
    val expectedRevision: Long,
    val modification: Modification,
    val reason: String,
    val status: ModificationStatus
)
```

承認者はControl Planeが親子関係から決定する。

永続的な設定変更と、通常の活動による状態更新は区別する。承認は変更内容とRevisionに紐付け、承認後の変更内容の差し替えを防止する。

## **9. 実行アーキテクチャ**

ActivityとOrderが意思決定を行い、Taskが実行を担当する。

## **Interface Layer**

Web UI

REST API

MCP

## **Kivra Control Plane**

Activity Manager

Operation Controller

Order Manager

Task Manager

Message Service

Permission Manager

Modification Manager

Scheduler

Run Manager

Budget Manager

Audit Manager

## **Infrastructure Layer**

Database

Event Bus

Model Gateway

## **Execution Plane — exkes**

OpenCode

Claude Code

Codex

System Executor

隔離されたWorkspace・認証情報・リソース制御

### **9.1 コンポーネント**

| コンポーネント              | 責務                      |
| -------------------- | ----------------------- |
| Activity Manager     | Activity階層の管理           |
| Operation Controller | Activityの振る舞いの実行        |
| Order Manager        | Order階層・要求の管理           |
| Task Manager         | Task階層・作業状態の管理          |
| Message Service      | 通信範囲の検証・配送              |
| Permission Manager   | Bind・Unbind・Exec Perm検証 |
| Modification Manager | 改変・承認処理                 |
| Scheduler            | 活動・作業の実行制御              |
| Run Manager          | exkesとの連携               |
| Budget Manager       | 予算・リソース管理               |
| Audit Manager        | 操作・権限・承認履歴の管理           |

## **10. 動作例**

AI Activityがリポジトリの問題を発見し、修正する場合。

1

Activity

リポジトリの調査が必要と判断

2

Activity

調査Orderを作成しBind Permを割り当てる

3

Order

調査Taskを作成しExec Permを割り当てる

4

Task

exkesを利用してリポジトリを調査

5

Task

調査結果を親へMessageで報告

6

Order

問題を分析しActivityへ報告

7

Activity

修正Orderを作成

8

Order

設計・実装・検証Taskを作成

9

Task

付与されたExec Permの範囲で実装

10

Order

成果を検証して完了

ActivityとOrderはGitHub APIやコマンドを直接実行せず、Taskを通じて情報取得や変更を行う。

## **11. 永続化設計案**

| テーブル                     | 用途            |
| ------------------------ | ------------- |
| `activities`             | Activity・親子関係 |
| `operations`             | Operation定義   |
| `orders`                 | Order・親子関係    |
| `tasks`                  | Task・親子関係     |
| `order_dependencies`     | Order間の依存関係   |
| `task_dependencies`      | Task間の依存関係    |
| `messages`               | Message本体     |
| `message_deliveries`     | 配送・処理状態       |
| `permissions`            | 権限定義          |
| `permission_bindings`    | 権限の割り当て・継承元   |
| `modification_requests`  | 改変申請          |
| `modification_revisions` | 改変履歴          |
| `runs`                   | 実行履歴          |
| `artifacts`              | 成果物           |
| `budgets`                | 予算管理          |
| `audit_logs`             | 監査履歴          |

階層構造は初期実装では親IDによるAdjacency List方式で管理する。

## **12. 技術スタック案**

| レイヤー               | 技術                             |
| ------------------ | ------------------------------ |
| Backend            | Kotlin / Spring Boot           |
| Frontend           | TypeScript / React             |
| Database           | MariaDB                        |
| Migration          | Flyway                         |
| Event Bus          | NATS JetStream                 |
| Execution Runtime  | exkes                          |
| Orchestration      | Kubernetes                     |
| Authentication     | OIDC                           |
| Secret Management  | OpenBao / Qorynth              |
| LLM Scheduling     | ai-scheduler                   |
| Coding Agent       | OpenCode / Claude Code / Codex |
| Artifact Storage   | S3互換ストレージ                      |
| Observability      | OpenTelemetry / Prometheus     |
| External Interface | REST / MCP / Webhook           |

## **13. 未確定事項**

今後、詳細設計が必要となる項目。

**Taskの改変権限**

子Taskの改変、自己改変、承認の仕組み

**TaskのBind Perm**

子TaskへのExec Permの割り当てを許可するか

**Orderの実行主体**

OrderをAI・人間・システムのどれが管理するか

**Operationの種類**

Root Operation以外のOperationの定義

**Activityの実行方式**

常駐型・イベント駆動型・定期実行型

**権限の具体的な表現**

Resource、Action、Constraint、失効方式

**DomainとScopedの境界**

ActivityからOrderへの割り当て規則、包含関係の有無

**状態管理**

Activity・Order・Taskのライフサイクル

**コンテキスト管理**

記憶、成果物、情報の参照範囲

**リソース管理**

予算、トークン、実行時間、同時実行数

技術スタック、永続化構造、具体的なBindルール、Taskへの実行権限の適用方法などは、現時点では設計案であり、実装との照合は行っていない。

## **14. Kivraの設計原則**

**Recursive Hierarchy**

Activity・Order・Taskはそれぞれ再帰的な階層を持つ。

**Self Organization**

ActivityとOrderは子を改変し、組織構造を変化させられる。

**Parent Approval**

Root Operationを除くActivityとOrderの自己改変には親の承認を必要とする。

**Controlled Communication**

階層ごとに異なるMessageの通信境界を持つ。

**Permission Separation**

権限の割り当てと実行をBind Perm・Exec Permで分離する。

**Scoped Delegation**

自身の管理領域の権限と子への継承権限を分離する。

**Execution Isolation**

外部リソースの操作はTaskに委譲し、隔離された実行環境で行う。

Kivraの本質は、**階層的な管理権限、制御されたコミュニケーション、権限の分離によって、人間・AI・システムが協調する自己組織化型の自律活動基盤**を実現することにある。

ソフトウェア開発を主な用途としながらも、インフラ運用、情報収集、プロジェクト管理、定型業務の自動化などにも適用可能な汎用アーキテクチャとする。
