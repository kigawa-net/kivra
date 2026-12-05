# ADR 0033: 為替の失効をインシデントとして起票する（FX_EXPIRED）

- ステータス: 採用 (Accepted)
- 日付: 2026-12-04
- 関連: 設計書 13 B2、ADR 0013（為替の運用）、ADR 0030（インシデント起票）

## 背景

USD の費用は `KIVRA_FX_USD_JPY` と `KIVRA_FX_AS_OF` で JPY に換算する。基準日から 7 日を過ぎると換算は
fail-closed で拒否され、USD モデルの呼び出しは `UNKNOWN_COST` で止まる（設計 13 B2）。自己開発は USD の
モデルを使うため、為替が切れると**静かに止まる**。

2026-12-04、実際にこれが起きた。`KIVRA_FX_AS_OF` が 2026-11-26 のまま 7 日を超え、USD 呼び出しが止まった。
原因は `fx-refresh` ワークフロー（週 2 回）が `secrets.GIT_TOKEN` の欠落で失敗し続けたこと。`FxExpiryWatcher`
はすでに起動時と 1 日 1 回の WARN / ERROR をログに出すが、**ログは受動的**で、運用者は気づかなかった。
UI にも残日数の表示はあるが、見に行かないと分からない。

## 決定

- `IncidentCode.FX_EXPIRED` を追加する（V68 で CHECK 制約を広げる。expand-only）。
- `IncidentSource.fxExpired()` を追加し、`DbIncidentSource` は `FxConfig.expiry(clock).expired` を返す。
  USD が未設定（レートまたは基準日が無い）なら常に false（年齢で拒否される呼び出しは無い）。
- `IncidentIssueWatch.detect` は `FX_EXPIRED` を、ブレーカーと同じく値 1・理由 `NONE` で足す。
  同じ原因は既存の窓（24 時間）で 1 回だけ起票される（既存の claim と毎時上限をそのまま使う）。
- 起動時警告（`FxExpiryWatcher`）と UI 表示は残す。インシデントは**通知**の追加であって置き換えではない。
- `FxExpired` の設定は起動時警告と同じ `fxSettingsForWarning(env)` を使う。不正値は警告を出すだけで
  null になり、インシデントも出ない（USD を使わないデプロイを止めない）。

## 範囲外

- 為替の自動更新そのもの（`fx-refresh` ワークフローとマニフェストトークンの復旧）
- 金額の再計算・誤って記録した UNKNOWN_COST の遡及修正
- `fx-refresh` の失敗自体を GitHub Actions の通知で拾うこと（外部）

## 完了条件

1. 期限切れのとき `FX_EXPIRED` が 1 件起票され、同じ窓では増えない。
2. 失効の瞬間（基準日 + 最大日数ちょうど）は「まだ使える」で、起票されない。
3. USD が未設定なら起票されない。
4. 既存のインシデント（RUN_FAILED / RUN_UNKNOWN / BREAKER_OPEN / MAIN_CI_RED）の挙動は変わらない。
