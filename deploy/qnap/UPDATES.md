# Home 后台升级

## 在 QNAP 上使用

第一次需要导入带升级程序的基础镜像。TS-551 使用 amd64。保留 Container Station 中原有的端口、挂载和配置，使用镜像默认入口，保持 `/data` 可写。升级程序和验签公钥随镜像提供，无需 Docker 管理权限、特权模式、额外容器或公网入站端口。

1. 启动后约 5 秒首次检查。以后每 6 小时检查一次，网络或校验出错后约 15 分钟再试。默认通过 HTTPS 访问 `https://stream.5ifly.art`，浏览器关闭也会检查。只请求本机架构的公开版本清单和安装包，升级检查无需账号和曲库数据。
2. 在管理后台打开「系统升级 · AI · 日志」。可主动点「立即检查」。尚未提供更新清单时显示「等待发布」。新版验证完成后首页出现提示。
3. 暂停播放，等待缓存、下载、扫描、备份和恢复等任务结束。确认版本及说明，点「升级到 …」。只有管理员可以发起安装。服务短暂中断，后台会重连。若备份耗时较长，先看 Container Station 日志，避免强制重启。
4. 核对版本、网页和原账号，按提示刷新管理后台。只有服务、版本、播放器脚本、后台及升级接口检查通过才记录新版。更新应用不会更改 Container Station 中的镜像标签，当前应用版本以管理后台为准。

### 备份和恢复

- 安装前会再次验签、校验文件摘要，再停止旧服务并备份四个 SQLite 数据库。若曾从完整备份恢复，会依据 `.lr-current` 找到当前数据目录。请为应用包、新旧数据库副本和容器临时解压预留空间。
- `/data/.lr-updates/` 保存签名清单、当前版本、上一版本和待安装包。重建容器后会重新验证已安装的版本。保留此目录和所有隐藏文件。不要同时启动两个使用同一数据目录的容器。
- `/data/.lr-updates/backup.json` 记录最近一次成功备份的目录、原版本和原数据位置。副本在同一磁盘，只包含四个数据库。重要升级前仍应另存一份完整备份到其他设备。
- 备份或启动检查失败时会尝试重新启动原应用，保留现有数据库，避免自动覆盖个人数据。回退提示会保留到检查到其他版本或管理员主动重新检查。确认问题已解决，再手动重试。若需恢复旧数据，先停机并另存当前目录，优先用整份停机备份和匹配的旧应用恢复。回到旧副本可能丢失此后新增的记录。
- FFmpeg、系统依赖、签名公钥及升级程序本身发生变更，或更新需要不兼容的数据结构时，需另行导入基础镜像。后台会提示运行环境不兼容。

## 维护更新源

基础镜像内置 32 字节 Ed25519 公钥 `deploy/qnap/update.pub`。发布机的对应私钥单独存放，需离线加密备份。勿提交到仓库、打入镜像或复制到更新服务器。已有正式密钥时不要重新初始化。新建独立测试通道时可用 `scripts/publish_qnap.py init-key` 生成测试密钥对。

1. 在与目标基础镜像兼容的 Linux 环境中编译并验证新程序，确认 `/health` 的 `X-Server-Version` 与发布版本匹配。公开版本必须严格递增。运行环境 1 只发布可兼容旧版数据库、原有动态库和控制接口的应用。需要更新基础镜像时提高 `--min-runtime`。
2. 为每个架构准备干净的应用目录。根目录下包含可执行文件 `server`、播放器 `assets/`、管理后台 `admin/dist/`。只放应用文件。例如可以从本地已验证的候选镜像提取，以下命令在仓库根目录运行，变量由发布人员指定。

   ```sh
   set -eu
   : "${IMAGE:?}" "${ARCH:?}" "${VERSION:?}" "${RELEASE_DIR:?}"
   work=$(mktemp -d)
   cid=$(docker create --pull=never --network none "$IMAGE")
   trap 'docker rm "$cid" >/dev/null' EXIT
   mkdir -p "$work/app/admin"
   docker cp "$cid:/usr/local/bin/listening-room" "$work/app/server"
   docker cp "$cid:/app/assets" "$work/app/assets"
   docker cp "$cid:/app/admin/dist" "$work/app/admin/dist"
   docker cp "$cid:/etc/listening-room/update.pub" "$work/update.pub"
   docker cp "$cid:/etc/listening-room/builtin.version" "$work/version"
   cmp deploy/qnap/update.pub "$work/update.pub"
   test "$(cat "$work/version")" = "$VERSION"
   key="$HOME/.listening-room-release/qnap-ed25519.pem"
   openssl pkey -in "$key" -pubout -outform DER | tail -c 32 | cmp - "$work/update.pub"
   python3 -B scripts/publish_qnap.py build --root "$work/app" \
     --private-key "$key" --arch "$ARCH" --version "$VERSION" \
     --min-runtime 1 --output "$RELEASE_DIR" --notes "${NOTES:-}"
   ```

3. `RELEASE_DIR` 应保留上一版清单与软件包，供工具校验版本和签名。生成过程仅写入本地文件。发布前先核对独立签名，确认架构、版本、容量和 SHA-256。启用更新源时，服务端需包含 `/updates/qnap/` 分发路由，并允许反向代理转发该路径。先放置摘要命名的包，再原子替换清单。服务使用与 Android 分发相同的 releases 根目录，通常为 `<data-dir>/releases`，仅需新增以下两类文件。

   ```text
   qnap/<arch>/<sha256>.tar.gz
   qnap/<arch>/latest.json
   ```

4. 清单的 `payload` 是以 Base64 编码的 JSON 原始字节，`signature` 是针对这些字节的 Ed25519 签名。只提供 HTTPS 同源下载，不重定向。可配置 `LR_QNAP_UPDATE_ORIGIN` 为 HTTPS 站点根地址。明文 HTTP 只允许回环 IP 的本机测试。检查设备实际访问的 `/updates/qnap/<arch>/latest.json`、对应压缩包和管理后台的就绪状态。

## 本地回归

```sh
cargo test --locked --manifest-path deploy/qnap/updater/Cargo.toml
cargo test --locked --manifest-path server/Cargo.toml --test regression qnap_update
python3 -B -m unittest scripts.test_publish_qnap
python3 -B deploy/qnap/test_updates.py --image listening-room:0.8.6-ota1-amd64 \
  --root "$work/app" --next-server "$TEST_SERVER_087"
```

最后一项使用临时数据、临时密钥和本机回环地址。测试程序应为同架构、同运行环境的 0.8.7 模拟版本。模拟版本不参与正式发布。
