#!/usr/bin/env bash
# マニフェストリポジトリ（Forgejo の kigawa-net/kigawa-net-k8s）へ、イメージタグ更新の PR を作って
# 自動で squash マージする。GitHub 専用の peter-evans/create-pull-request と `gh pr merge` は使わず、
# git push と Forgejo API だけで完結させる（Forgejo を正本とする運用。GitHub はミラー）。
#
# 使い方:
#   manifest-pr.sh stage <dir> <branch>
#       manifest リポジトリを <dir> で開き、前回の open な PR の head があれば再利用して <branch> を作る。
#   manifest-pr.sh publish <dir> <branch> <base> <title> <body-file>
#       未コミットの変更を commit して push し、PR を create/update して squash マージする。
#       差分が無ければ何もせず終了コード 3 を返す（ワークフロー側で成功として扱う）。
#
# 環境変数:
#   GIT_TOKEN            マニフェストリポジトリへ書き込めるトークン（値はログに出さない）
#   MANIFEST_REPOSITORY  owner/repo
#   MANIFEST_API         例: https://git.kigawa.net/api/v1
#   SOURCE_REPOSITORY    (任意) owner/repo。指定すると、デプロイ元が最新の main か確認する
#   SOURCE_SHA           (任意) このワークフローがビルドしたコミット
#   SOURCE_API           (任意) 既定 https://git.kigawa.net/api/v1
#   SOURCE_BRANCH        (任意) 既定 main
#
# 注意: `git push` は actions/checkout が設定した資格情報（<token>@ を含む remote）を使う。
set -euo pipefail

usage() {
    echo "usage: $0 stage <dir> <branch>" >&2
    echo "       $0 publish <dir> <branch> <base> <title> <body-file>" >&2
    exit 2
}

cmd=${1:-}
dir=${2:-}
branch=${3:-}
if [ -z "$cmd" ] || [ -z "$dir" ] || [ -z "$branch" ]; then
    usage
fi

: "${GIT_TOKEN:?GIT_TOKEN is required}"
: "${MANIFEST_REPOSITORY:?MANIFEST_REPOSITORY is required}"
: "${MANIFEST_API:?MANIFEST_API is required}"

json_string() {
    python3 -c 'import json,sys; print(json.dumps(sys.argv[1]))' "$1"
}

cd "$dir"
git config user.name "kivra-cd"
git config user.email "kivra-cd@kigawa.net"

if [ "$cmd" = "stage" ]; then
    if git ls-remote --exit-code --heads origin "$branch" >/dev/null 2>&1; then
        # 前回マージに失敗して open な PR が残っている。その head を更新して使い回す。
        git fetch --depth=1 origin "$branch"
        git checkout -B "$branch" FETCH_HEAD
    else
        git checkout -B "$branch"
    fi
    exit 0
fi

if [ "$cmd" != "publish" ]; then
    usage
fi
base=${4:-}
title=${5:-}
body_file=${6:-}
if [ -z "$base" ] || [ -z "$title" ] || [ -z "$body_file" ] || [ ! -f "$body_file" ]; then
    usage
fi

# 古い main のデプロイが後から走ってイメージを巻き戻すのを防ぐ。キューが詰まったときに、
# 既に追い越されたコミットのデプロイが復旧後に実行されることがある。
# SOURCE_SHA が今の main の先頭でなければ、より新しい main があるので何もしない（成功扱い）。
if [ -n "${SOURCE_REPOSITORY:-}" ] && [ -n "${SOURCE_SHA:-}" ]; then
    source_url="${SOURCE_API:-https://git.kigawa.net/api/v1}/repos/${SOURCE_REPOSITORY}/branches/${SOURCE_BRANCH:-main}"
    latest=$(curl -fsS -H "Authorization: token ${GIT_TOKEN}" "$source_url" 2>/dev/null \
        | python3 -c 'import json,sys; print(json.load(sys.stdin)["commit"]["id"])' 2>/dev/null \
        || true)
    if [ -z "$latest" ]; then
        # トークンでは読めない（別リポジトリ向けなど）ことがあるので、公開読み取りで再試行する。
        latest=$(curl -fsS "$source_url" \
            | python3 -c 'import json,sys; print(json.load(sys.stdin)["commit"]["id"])')
    fi
    if [ "$latest" != "$SOURCE_SHA" ]; then
        echo "source ${SOURCE_SHA} is not the head of ${SOURCE_BRANCH:-main} (now ${latest}); skip this deploy"
        exit 3
    fi
fi

if git diff --quiet && git diff --cached --quiet; then
    echo "no manifest change"
    exit 3
fi

git add -A
git commit -m "${COMMIT_MESSAGE:-$title}"

# 前回の open な PR のブランチを使い回したとき、その間に base が進んでいると PR がコンフリクトして
# merge できない（405 "Please try again later"）。base を取り込んでから push する。
if git fetch --depth=1 origin "$base" >/dev/null 2>&1; then
    if ! git merge-base --is-ancestor FETCH_HEAD HEAD; then
        # clone もブランチも shallow のため、共通の履歴が無ければ merge は "unrelated histories" で拒否される。
        # そのまま進むと後の commit が「nothing to commit」で無言に落ちるので、先に履歴を深くする。
        git fetch --unshallow origin >/dev/null 2>&1 || true
        if ! git merge --no-edit FETCH_HEAD >/dev/null 2>&1; then
            # イメージ行の衝突は、今回デプロイする値（このブランチ側）を採る。
            git checkout --ours -- . >/dev/null 2>&1 || true
            git add -A
            git commit -m "merge $base into $branch" >/dev/null || { echo "merge of $base failed" >&2; exit 1; }
        fi
    fi
fi

git push --force origin "$branch"

api="${MANIFEST_API}/repos/${MANIFEST_REPOSITORY}"
body=$(python3 -c 'import json,sys; print(json.dumps(open(sys.argv[1], encoding="utf-8").read()))' "$body_file")

# 同じ head の open な PR があれば番号を使い回す。
number=$(curl -sf -H "Authorization: token ${GIT_TOKEN}" \
    "${api}/pulls?state=open&limit=100" \
    | python3 -c 'import json,sys; b=sys.argv[1]; print(next((str(p["number"]) for p in json.load(sys.stdin) if p["head"]["ref"] == b), ""))' "$branch")

if [ -n "$number" ]; then
    curl -sf -X PATCH -H "Authorization: token ${GIT_TOKEN}" -H "Content-Type: application/json" \
        -d "{\"title\": $(json_string "$title"), \"body\": $body}" \
        "${api}/pulls/${number}" >/dev/null
    echo "updated pull request #${number}"
else
    number=$(curl -sf -X POST -H "Authorization: token ${GIT_TOKEN}" -H "Content-Type: application/json" \
        -d "{\"head\": $(json_string "$branch"), \"base\": $(json_string "$base"), \"title\": $(json_string "$title"), \"body\": $body}" \
        "${api}/pulls" \
        | python3 -c 'import json,sys; print(json.load(sys.stdin)["number"])')
    echo "opened pull request #${number}"
fi

# dev 限定なので人の承認を待たずに squash マージする（ArgoCD が反映する）。ブランチも消す。
# push 直後は Forgejo の mergeable 判定がまだで 422 になることがあるし、その隙に base が進むこともある。
# mergeable になるまで待ってから最大 3 回試す（base が進んでいたら取り込み直して push し直す）。
merged=""
for i in 1 2 3 4 5 6; do
    sleep 10
    mergeable=$(curl -sf -H "Authorization: token ${GIT_TOKEN}" "${api}/pulls/${number}" \
        | python3 -c 'import json,sys; print(json.load(sys.stdin).get("mergeable", False))' 2>/dev/null || true)
    if [ "$mergeable" = "True" ]; then
        if curl -sf -X POST -H "Authorization: token ${GIT_TOKEN}" -H "Content-Type: application/json" \
            -d '{"Do":"squash","delete_branch_after_merge":true}' \
            "${api}/pulls/${number}/merge" >/dev/null 2>&1; then
            merged="yes"
            break
        fi
    fi
    git fetch --depth=1 origin "$base" >/dev/null 2>&1 || true
    git merge --no-edit FETCH_HEAD >/dev/null 2>&1 || { git checkout --ours -- . >/dev/null 2>&1 || true; git add -A; git commit -m "merge $base into $branch" >/dev/null || true; }
    git push --force origin "$branch" >/dev/null 2>&1 || true
done
if [ -z "$merged" ]; then
    echo "merge of pull request #${number} failed after retries" >&2
    exit 1
fi
echo "merged pull request #${number}"
