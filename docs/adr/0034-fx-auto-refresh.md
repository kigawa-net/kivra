# ADR 0034: 為替を自動で更新する（DB 保存＋環境変数は種と手動上書き）

- ステータス: 採用 (Accepted)
- 日付: 2026-12-04
- 関連: 設計書 13 B2、ADR 0013（為替の運用）、ADR 0033（為替の失効インシデント）

## 背景

ADR 0033 のとおり、為替（`KIVRA_FX_USD_JPY` / `KIVRA_FX_AS_OF`）が 7 日を過ぎると USD の呼び出しは
`UNKNOWN_COST` で止まり、自己開発が静かに止まる。従来の更新は `fx-refresh` ワークフローがマニフェストの
値を書き換える方式で、`secrets.GIT_TOKEN` の欠落や Actions の制約に依存していた。人の手を介さずに
アプリ自身が更新できる方が、この停止モードに強い。

## 決定

- `fx_rate`（V69）に取得した基準レートを 1 行ずつ保存する。`usd_jpy` はマージン前の値、`as_of` は情報源の基準日、
  `fetched_at` は保存時刻（UTC）、`source` は固定コード（`FRANKFURTER`）。
- `FxRateRefresher` は `KIVRA_FX_REFRESH_ENABLED=true` のときだけ動く（既定は無効）。起動時に最新の保存値を読み、
  その後は `KIVRA_FX_REFRESH_INTERVAL_HOURS`（既定 24、1..168）ごとに取得する。情報源は手動スクリプトと同じ
  Frankfurter（ECB 参考レート、キー不要）。
- **環境変数は種と手動上書き**。`FxRates.withStoredRate` は、保存値の as-of が env の as-of より**新しい**ときだけ
  レートと as-of を差し替える。マージンと最大日数は常に env の値を使う。同時刻は env を優先するので、
  運用者が env を書き換えれば次の取得までそれが効く。
- 取得値の検証は手動スクリプトと同じ: 1..1000 JPY、未来の基準日は拒否、5 日より古い基準日は拒否。
  失敗（通信・範囲外・保存）はログに残して**そのまま何もしない**。レートを古くしたり捏造したりしない。
- 消費側（`CostConverter`、`FxExpiryWatcher`、`DbIncidentSource` の `FX_EXPIRED`）は `FxRates.current()` を
  毎回読む。再起動なしで新しいレートに切り替わる。
- 自動更新を有効にしないデプロイの挙動は変えない（`KIVRA_FX_REFRESH_ENABLED` を読まない）。env だけを使う
  従来の経路はそのまま残る。

## 範囲外

- 複数の情報源の比較・合議（1 ソースのみ）
- 誤って記録した `UNKNOWN_COST` の遡及修正
- `fx-refresh` ワークフローの Forgejo 移行（別作業）

## 完了条件

1. `KIVRA_FX_REFRESH_ENABLED=true` で起動すると、保存済みの新しいレートが起動直後に使われる。
2. 取得に成功すると `fx_rate` に 1 行増え、USD の換算と失効判定が新しい as-of を使う。
3. 取得に失敗しても、その時点で有効なレートと失効判定は変わらない。
4. env の as-of が保存値より新しい間は env が優先される。
5. 無効（既定）のとき、従来の env のみの挙動とログが変わらない。
