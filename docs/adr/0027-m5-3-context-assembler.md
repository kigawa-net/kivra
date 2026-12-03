# ADR 0027: M5-3 読み出しパイプライン（Context Assembler）

- ステータス: 採用 (Accepted)
- 日付: 2026-12-01
- 関連: ADR 0024、ADR 0026、設計書 06-memory-architecture §5.1・§5.3・§8.2

## 背景

M5-1 / M5-2（ADR 0026）で recl の結線と縮退経路は動くようになったが、読み出し結果の組立は
`ContextBundle.from` の最小実装だった。スコア選別、妥当性期間、セクション分け、予算による切詰め、
矛盾の明示が無く、設計 §5.1 の手順 3〜5 を満たしていなかった。

## 決定

`kivra-memory` に純粋な `ContextAssembler` を置き、読み出し結果から `ContextBundle` を組み立てる。

- **除外は fail-closed を先に行う**（重複排除より前）。順序は 権限 → ACTIVE → sensitivity 上限 →
  `valid_until` 超過 → `valid_from` 未到達。落とした件数は `omitted` に理由別で数える。
  権限の無い重複が、見てよい同一 ID の実体を隠せないようにするため。
- **重複排除は除外の後**。同じ Memory ID は新しい version を採り、relevance は最大値を使う。
- **スコア**は `w_rel*relevance + w_imp*importance + w_fresh*freshness + w_prov*provenance_weight`。
  既定の重みは 0.4 / 0.3 / 0.2 / 0.1、freshness は半減期 30 日の指数減衰、provenance は
  user_stated 1.0 > primary_source 0.9 > agent_observed 0.6 > agent_inferred 0.3。重みは設定値であり、
  上げても渡してよい範囲は広がらない。
- **セクション**は固定順 `preferences` → `knowledge` → `experience`（PREFERENCE / SEMANTIC+PROCEDURAL /
  EPISODIC）。各セクション内はスコア降順、同点は Memory ID 昇順で決定的にする。
- **予算**は `maxItems`（全体）と `maxItemsPerSection`。あふれた分は低スコアから落とし `omitted: BUDGET` に数える。
- **矛盾**は同じ kind・同じタイトルで summary が異なる組を検出し、両方を残して `CONFLICT_UNRESOLVED` を立てる
  （自動解決しない。設計 §6.3 / テスト T-CONF-2）。
- **検証フラグ** `verified` は provenance 由来（user_stated / primary_source を真）。agent_inferred が
  含まれる場合は `STALE_UNVERIFIED` を立てる。原資料との突合（設計 §5.1 手順 4）はまだ行わない。
- `MemoryService.recallHits` を追加し、provider の relevance を捨てずに組み立てへ渡す。既存の `recall` は
  従来どおりで、`guardedRead` を型引数化して timeout・circuit breaker・劣化の扱いを共通化した。
- `ReclContextSearch` は `recallHits` → `ContextAssembler` の経路に変更した。bundle の内容は従来どおり
  エージェントへ渡さず、セクション件数・omitted・warnings を debug ログに出すだけ。
- `ContextBundle.from` は互換のため残し、内部で `ContextAssembler` に委譲する（単一セクションではなくなる）。

## 範囲外

- pinned の実結線（`assemble` は pinned を受け取れるが、`ReclContextSearch` はまだ検索のみ）
- Working Memory の永続化・再構築、キャッシュ
- 原資料（GitHub / exkes）との突合検証、citation 追跡
- 書き込みパイプライン（M5-4 以降）

## 完了条件

1. 権限外・非 ACTIVE・期間外・sensitivity 超過が `omitted` に理由別で現れ、bundle に混ざらない。
2. セクション順・スコア順・重複排除・予算切詰めがテストで固定されている。
3. 矛盾と agent_inferred が警告として現れ、内容はエージェントへ渡らない。
4. 既存の `recall` / `ContextBundle.from` の呼び出し側のテストが通る。

## 追補 2026-12-01: pinned の結線

- `MemoryService.recallSet` を追加し、検索と pinned を **1 回の guardedRead** で読む。timeout と circuit breaker は
  まとめて 1 回分だけ効くので、admission 前の遅延は `KIVRA_RECL_READ_TIMEOUT_MS` を超えない。
- どちらかが失敗したら集合全体を劣化扱いにする（片方だけ返すと、要求した pinned 設定が黙って欠けるため）。
- `ReclContextSearch` は `recallSet` の結果を `ContextAssembler` に渡し、preferences セクションに pinned が載る。
  ログは hits / pinned / セクション件数 / omitted / warnings のみ。
- テスト: `recallSet` が pinned を含むこと、pinned 失敗で全体が劣化すること、preferences セクションに
  pinned が載ること、`:pinned` が 1 回だけ呼ばれること。

## 追補 2026-12-03: pinned の予算優先

- 読み取り失敗時は全体劣化で pinned の黙欠けを防いでいたが、予算切詰めでも同じことが起きうる:
  pinned は relevance 1.0 で入るが freshness / provenance で負けると `BUDGET` で落ちる。
- `assemble` はセクション内で pinned を先に取る（スコア順）。pinned も予算を消費する。
  pinned だけで枠を超えた分は通常どおり `BUDGET` に数える。
- テスト: 低スコアの pinned が高スコアの hit より残ること、pinned 同士はスコア順なこと。
