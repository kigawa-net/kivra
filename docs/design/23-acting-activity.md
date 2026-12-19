# 23. Acting Activity (本人操作の主体確認)

- 対応: 全体設計仕様「Kivra Plan / Project 設計仕様」(2026-12-15) §6 Planner・§7 参加・離脱・§11 Message Model・§20 未確定事項 (Planner の権限・Creator Activity・主体の一致)
- 前提: `docs/design/20-plan-project.md` (Plan / Planner / Project)
- 状態: 実装済み (REST / UI。ヘッダの「操作:」ドロップダウンで主体を切り替え、一致するときだけ本人操作を出す)
- 日付: 2026-12-19

## 1. 背景と位置づけ

Plan の操作のうち、**Planner と 1:1 に対応する操作** (招待の応答・離脱・Revision の提案・議論の送信) は
「誰の意思か」が重要である。現状の API は認可トークンの `READ` / `ORDER_MANAGE` だけで
判定しており、招待された Activity と操作主体の一致を見ていない (仕様 §20 の未確定事項)。

本ドキュメントは、**一致の検査**を追加する。権限モデルは変えない (§2)。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| 主体の伝え方 | ヘッダ `X-Acting-Activity: <activityId>`。本人操作の 5 経路で必須 |
| 必須な経路 | 承諾 (`accept`) / 辞退 (`decline`) / 離脱 (`leave`) / Revision の提案 (`POST .../revisions`) / 議論の送信 (`POST .../messages`) |
| 検査 | 対象 (招待の `activityId`、Planner の `activityId`) と一致必須。未指定 = 400 `ACTING_REQUIRED`、不一致 = 403 `ACTING_MISMATCH` |
| 権限 | **変えない**。引き続き `ORDER_MANAGE` (読み取り `READ`)。仕様 §20 の未確定事項 (Planner の権限範囲) に依存しないため |
| 対象外の経路 | 招待 (`invite`)・取消 (`revoke`)・参加解除 (`remove`)・レビュー・確定・適用・状態変更。運用者 (operator) の操作として扱う |
| セキュリティ位置づけ | **境界ではない**。呼び出し側は対象の Activity id を知り得るため、偽装は可能。誤操作の防止と監査 (誰の意思で動いたか) のための整合確認である。権限の境界は引き続き `ORDER_MANAGE` とサーバの状態遷移が担う |

UI はヘッダの「操作:」ドロップダウン (Identity Selector、`docs/design/21` §2.1) で主体を切り替える。
本人操作のボタンは `actingMatches(選択中, 対象の Activity)` が true のときだけ有効で、
false のときは対象の Activity に切り替えるよう案内する。ヘッダの値は対象の Activity
(招待先・対応する Planner) がそのまま入る。

## 3. 実装

### 3.1 サーバ

- `PlanRoutes.kt`: `checkActing(expected)` を本人操作 5 経路の先頭で呼ぶ。対象が見つからない場合は先に 404。
- `Refusal.ACTING_REQUIRED` (400) / `Refusal.ACTING_MISMATCH` (403)。
- 検査は対象の取得 (`plans.invitation` / `plans.planner`) から対象の `activityId` を取り、ヘッダと比較するだけ。
  ドメイン (`PlanManager`) は主体を知らないまま純粋な状態遷移と関係検査を担う (変更なし)。

### 3.2 クライアント

`ApiClient` の本人操作 5 API に `actingActivityId` を追加し、指定するとヘッダを送る。
画面は対象の Activity を渡す (`PlanDetailScreen` / `PlanInvitationScreen`)。

## 4. テスト

`PlanRoutesTest.personal operations need the acting activity header`:

- ヘッダなし → 400 `ACTING_REQUIRED`
- 別の Activity → 403 `ACTING_MISMATCH`
- 一致 → 200

## 5. 未確定のまま残すこと

- **Planner の権限範囲** (招待・改変・確定を Planner 単位でどこまで認めるか、仕様 §20)。
  本実装は operator の `ORDER_MANAGE` のまま。
- **主体の永続化**。選択はメモリのみで、再読み込みで Operator に戻る (2026-12-19 時点)。
- **監査記録** (§19 Audit)。ヘッダの値を audit log に残すかは別途。
