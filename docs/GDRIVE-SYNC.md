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

## 附：rclone rc 预热（vfs/refresh）实测——对 git fetch 无可测收益

给 systemd 用户单元（`~/.config/systemd/user/rclone-gdrive.service`）加

```
--rc --rc-no-auth --rc-addr=127.0.0.1:5572
```

后即可用 `rclone rc vfs/refresh recursive=true dir=magic-js` 预热 VFS 目录/属性缓存。

2026-12-14 实测（同一挂载，健康状态下）：

| 操作 | 耗时 |
|---|---|
| `rclone rc vfs/refresh recursive=true dir=magic-js` | **3.8–5.1s** |
| `git fetch`（已Up-to-date，无 refresh）x3 | 0.58 / 0.57 / 0.56s |
| `git fetch`（已Up-to-date，先 refresh）x3 | 0.59 / 0.54 / 0.57s |
| `git fetch` 新分支，6.7MB payload（无 refresh） | 4.04s |
| `git fetch` 新分支，6.7MB payload（先 refresh） | 1.43s（同量级噪声，见下） |

结论：**预刷新没有可测收益**（up-to-date fetch 完全一样；大 payload 的差异在随机数据分支间不可复现，
属网络噪声），而 refresh 自身要 3.8–5.1s，作为 fetch 前置步骤整体反而更慢。可留作诊断手段
（`rclone rc vfs/stats`、`core/version` 等），不建议放进同步脚本。

**真正解决 3m09s 慢 fetch 的是重启挂载**：`systemctl --user restart rclone-gdrive` 之后，
同样的 6.7MB payload 直连 fetch 只需 **4.0s**（原先 3m08.9s）。即之前是挂载长时间运行后的退化状态，
不是 VFS 缓存冷。同步脚本仍保留 bundle 路线作为退化状态下的兜底（bundle 路线实测 0.5–16s）。
