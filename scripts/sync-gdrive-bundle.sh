#!/usr/bin/env bash
# 用 git bundle 把本地工作克隆同步到 rclone GDrive 挂载上的仓库副本。
#
# 背景：rclone mount (--vfs-cache-mode full --cache-dir=/dev/shm/...) 上直接 `git fetch` 实测 3m9s
# （git 在 FUSE 上大量小文件 rename/ref 更新都很慢）；改成"本地打包成单文件 bundle -> cp 到挂载点
# （写 tmpfs 缓存，异步上传）-> 挂载点本地 fetch"后，整个同步 ~8s（增量 bundle 更小）。
#
# 用法: scripts/sync-gdrive-bundle.sh [本地工作克隆] [GDrive 仓库副本] [分支]
set -euo pipefail

WORK=${1:-/tmp/mj-work}
GDRIVE=${2:-/home/ubuntu/gdrive/magic-js}
BRANCH=${3:-main}

cd "$WORK"
TARGET=$(git rev-parse "$BRANCH")
LAST=""
if [ -d "$GDRIVE/.git" ]; then
  LAST=$(git -C "$GDRIVE" rev-parse --verify -q "refs/remotes/origin/$BRANCH" || true)
fi
BUNDLE=$(mktemp /tmp/magicjs-sync-XXXX.bundle)

if [ -n "$LAST" ] && git cat-file -e "$LAST^{commit}" 2>/dev/null && git merge-base --is-ancestor "$LAST" "$TARGET"; then
  echo "incremental bundle: $(git rev-parse --short "$LAST")..$(git rev-parse --short "$TARGET")"
  git bundle create "$BUNDLE" "$LAST..$BRANCH" >/dev/null
else
  echo "full bundle: $BRANCH ($(git rev-parse --short "$TARGET"))"
  git bundle create "$BUNDLE" "$BRANCH" >/dev/null
fi

cp "$BUNDLE" "$GDRIVE/.sync.bundle"
rm -f "$BUNDLE"

cd "$GDRIVE"
git fetch ./.sync.bundle "$BRANCH" >/dev/null 2>&1
git reset --hard FETCH_HEAD >/dev/null
git update-ref "refs/remotes/origin/$BRANCH" "$(git rev-parse FETCH_HEAD)"
rm -f .sync.bundle

echo "gdrive synced: $(git rev-parse --short HEAD) ($BRANCH), dirty=$(git status --porcelain | wc -l)"
