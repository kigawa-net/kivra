# 22. Plan Discussion (計画の議論)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §8 Discussion・§11 Message Model・§18 永続化構造案の `plan_messages`
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Project) の実装
- 状態: 実装済み (core / V85 / REST / UI)
- 日付: 2026-12-19

## 1. 決定事項

| 項目 | 決定 | 根拠 |
|---|---|---|
| 通信主体 | **Planner**。Activity / Order / Task には送れない | 仕様 §11 (Planner → 同一 Plan 内の Planner、案) |
| 通信範囲 | 同一 Plan 内の Planner のみ。Plan への参加は Activity 間の通信境界を変えない | 仕様 §11 §12 |
| 宛先 | 特定の Planner、または null = その Plan の全 Planner への共有。議論は基本全員に見える | Discussion の性質 |
| hierarchy Message との関係 | **別物**。hierarchy の受信先は Activity / Order / Task であり、`plan_messages` を新設 | 仕様 §18 に `plan_messages` がある |
| 書き込みできる状態 (Plan) | INVITING / PLANNING / REVIEWING / SUSPENDED。**確定後は読み取りのみ** (履歴) | 議論は計画中のもの (§8) |
| 書き込みできる状態 (Planner) | ACTIVE / THINKING / WAITING / SUSPENDED。離脱・参加解除は履歴のみ | docs/design/21 §2.3 (SUSPENDED も発言はできる) |
| 提案との関係 | 送信は **Revision を作らない**。正式な計画変更は [PlanRevision] だけ | 仕様 §8 (Message の提案をそのまま計画変更にしない) |
| 編集・削除 | なし。履歴を保持する | 仕様 §7.2 |
| 権限 | 読み取り READ、送信 ORDER_MANAGE (Task API の操作権限と同じ) | 計画の確定・適用と同じ Control Plane |
| 順序 | (createdAt, id) 昇順で確定 | hierarchy Message と同じ流儀 |

未確定のまま残した点:

- **合意形成との関係**: 議論が確定に効くルールは無い (議論は履歴に残すだけ)。確定が見るのは Planner の判断の集計と
  Plan ごとの合意形成ルール (`docs/design/29-agreement-rule.md`、既定は記録のみ)。
- **誰の記憶に残るか**: Planner の Memory (仕様 §6.2) は未実装。`plan_messages` は保存先として使えるが、渡し方は別途決める。
- **Activity の管理下に置くか**: Plan の参加で Activity 間の管理権限は変わらない (§12) ので、このメッセージは Activity の Message 一覧には出さない。

## 2. 実装

### 2.1 コア

`kivra-core/src/main/kotlin/net/kigawa/kivra/core/plan/`

| 型 | 内容 |
|---|---|
| `PlanMessageId` / `PlanMessage` | planId / senderPlannerId / recipientPlannerId? / content / createdAt。content は 1〜4000 文字 |
| `canSpeakInDiscussion` | ACTIVE / THINKING / WAITING / SUSPENDED |
| `canDiscuss` | INVITING / PLANNING / REVIEWING / SUSPENDED |
| `PlanMessageStore` | `ofPlan` / `put`。インメモリ実装はテスト用 |
| `PlanManager.sendMessage` | 送信。送信者・宛先が同じ Plan の Planner で、書き込める状態であること。`PlanMessageResult` で結果を返す |
| `PlanManager.messagesOf` | 議論の読み出し (確定後も読める) |

`PlanManager.invite` は成功時に作った招待 (PlanInvitation) を返すようになった
(`PlanInvitationResult`)。一覧の「最後」に頼らず、ID を呼び出し側が確定できるため。

### 2.2 永続化 (V85)

`V85__plan_messages.sql`: `plan_messages` (plan_id CASCADE、sender/recipient は planners に
RESTRICT)。`recipient_planner_id` が NULL は全 Planner 共有。編集・削除は無し (§7.2)。
`(plan_id, created_at)` と `(recipient_planner_id)` のインデックス。

### 2.3 REST

| メソッド / パス | 権限 | 内容 |
|---|---|---|
| `GET /api/plans/{id}/messages` | READ | 議論の読み出し (確定後も可) |
| `POST /api/plans/{id}/messages` | ORDER_MANAGE | 送信 (`senderPlannerId`, `recipientPlannerId?`, `content`)。201 |

拒否は §19 同様にそのまま: 404 (無い計画)、409 (確定後・遷移不可)、
`NOT_PLANNER` (送信者/宛先がこの Plan の Planner でない、離脱済み)、
`INVALID_MODIFICATION` (空・長すぎる本文)。

### 2.4 UI

Plan ワークスペースの **Discussion タブ** (`PlanDetailScreen.kt`):

- 議論の一覧 (送信者 → 宛先、本文、日時)。
- 送信フォーム (送信者 Picker = 書き込める状態の Planner、宛先 Picker = 全 Planner / 個別、本文)。
  確定済み・書き込み権限なし・Planner なしのときは案内文を出し、フォームを出さない。

## 3. テスト

- `PlanMessageTest` (core): 全員共有・個別宛・同一 Plan のみ (他の計画の Planner は不可)・
  離脱後の発言拒否・SUSPENDED は発言可・提案不可・終端の宛先拒否・空/長すぎ拒否・
  確定後は拒否 (読み取りは可)。
- `PlanDbTest.discussion messages round trip through V85` (DB): round trip、宛先の NULL、順序は (createdAt, id)。
- `PlanRulesTest.discussionGatesMatchTheServer` (UI): 状態の出し分けがサーバと対。
