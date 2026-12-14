# GDrive 副本同步（rclone tmpfs 缓存）

本机 `/home/ubuntu/gdrive` 是 `rclone mount gdrive:`，参数（见 `/proc/<pid>/cmdline`）：

```
--vfs-cache-mode full --vfs-cache-max-size 10G --vfs-cache-max-age 24h \
--vfs-read-chunk-size 32M --buffer-size 64M --allow-other --cache-dir=/dev/shm/rclone-cache
```

即 VFS 缓存目录在 **tmpfs**（`/dev/shm`，12G），写入先落内存、再异步上传到 GDrive。

## 为什么不能直接 `git fetch`

在 rclone FUSE 上直接 `git fetch origin`（2026-12-14 实测，22 文件 / 6.7MB 变更）：

| 步骤 | 耗时 |
|---|---|
| `git fetch origin` | **3m08.9s** |
| `git reset --hard origin/main` | 6.9s |

git 在 FUSE 上大量小文件（pack 临时文件、refs、index、fsync）非常慢，tmpfs 缓存对这些元数据操作帮助有限。

## 推荐做法：git bundle + 本地 fetch

1. 本地工作克隆打包成单个 bundle 文件（`git bundle create`，~0.6s）；
2. `cp` 到挂载点（写入 tmpfs 缓存即返回，实测 **0.016s**，上传在后台进行）；
3. 在挂载点仓库里 `git fetch ./.sync.bundle`（实测 **0.03s**）+ `git reset --hard FETCH_HEAD`；
4. 删除 bundle。

已封装为 `scripts/sync-gdrive-bundle.sh`（优先增量 bundle，GDrive 副本未知时回退全量）。

实测端到端：直接 fetch 路线 **3m16s** → bundle 路线 **~8–16s**（差异主要来自 reset 后首次
`git status`/工作树 stat 的冷热状态）。

## 附：rclone rc 预热（vfs/refresh）

给 systemd 用户单元加 `--rc --rc-no-auth --rc-addr=127.0.0.1:5572` 后，可在 `git fetch` 前预热
VFS 目录/属性缓存：

```bash
rclone rc vfs/refresh recursive=true dir=magic-js
time git fetch origin
```

（本文件将在后续提交中补充对比数据。）
