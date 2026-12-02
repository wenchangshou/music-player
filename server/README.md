# 听音室 · Rust 统一后端 (`listening-room`)

一个进程取代原来的五个后端进程（Python 网页播放器、Python 中继、TIDAL 登录、网易云网关、Node 网易云上游）：

| 原 Python 模块 | Rust 模块 |
| --- | --- |
| `web_player_server.py`（stream.5ifly.art 网页播放器） | `server.rs` 路由 + `engine/`（会话、`/api/control`、管理后台） |
| `server.py` + `relay_hub.py`（多端中继，music.5ifly.art 已退役） | `relay.rs`（设备长轮询、回执、封面、Android OTA） |
| `accounts.py` + `WebAuthManager` | `auth.rs`（scrypt、会话、admin/user 权限） |
| `library_mirror.py` + `classical_catalogue.py` + `album_labels.py` | `mirror/`、`catalogue.rs`、`labels.rs` |
| `network_sources.py` + `audio_probe.py` | `sources/`（WebDAV/OpenList、SMB、本地）、`probe.rs` |
| `streaming_services.py` | `streaming.rs`（TIDAL、Qobuz 号池、网易云） |
| `AudioStreamCache` + 流式处理 | `audio.rs`（预读缓存、206 Range、ffmpeg 转码、在线流） |
| `download_manager.py` | `downloads.rs` |
| `library_health.py` / `archive_manager.py` | `health.rs` / `archive.rs` |
| `lyrics_ai.py` / `peq_service.py` / `ai_gateway.py` | `services.rs` / `ai.rs` |
| `web_mcp.py` / `central_bridge.py` | `mcp.rs` / `central.rs` |
| `tidal_auth.py` / `tidal_browser.py` / `netease_gateway.py` | `legacy.rs`（并入同一进程：`/auth/tidal/*`、`/netease/*`、`/health`） |
| `netease_upstream.cjs`（Node 边车，`tidal-netease.service`） | `netease.rs`（weapi / eapi / xeapi 加密、游客会话、扫码登录） |

数据目录与 SQLite 表结构保持不变（`web_player.sqlite3`、`library_mirror.sqlite3`、`web_accounts.sqlite3`、`relay_mirror.db`），可直接替换 Python 服务。

## 运行

```sh
cargo build --release
./target/release/listening-room --port 8880 --data-dir /path/to/web-player-data \
  --assets ../android/app/src/main/assets/remote --admin-assets ../backend/admin_ui \
  [--config /etc/tidal-relay/config.json]
```

参数与环境变量和 `web_player_server.py` 相同（`WEB_PLAYER_PORT`、`WEB_PLAYER_DATA_DIR`、`TIDAL_REMOTE_ASSETS`、`DEFAULT_WEBDAV_*`…）。
可选的中继配置文件启用 TIDAL 设备登录代理（`tidal_device`/`tidal_hires`/`tidal_browser`）与服务端托管 AI（`ai`）。`netease_api_url` 不再需要（网易云协议已在进程内实现）。

外部依赖：`ffmpeg`/`ffprobe`（转码、频谱验真）；SMB 音源需要系统 `libsmbclient`（运行时加载，缺失时仅 SMB 不可用）。
网易云协议移植自 `@neteasecloudmusicapienhanced/api` 4.41.1，仅实现网关开放的接口；网易云更换协议时需对照该库更新 `netease.rs`。

不再保留的旧中继功能：配置文件中按 token 定义的设备与 `admin_token` 访问、六位配对码（均已被账号 SSO 会话取代）。

## 验证

- `cargo test`：单元测试。
- 与 Python 对拍（同一份数据副本）：曲库/古典馆 47 个查询逐字节一致；存储层、统计、队列控制、管理后台、MCP、中继设备长轮询流程结果一致。
- 部署：`scripts/deploy_rust_server.sh <ssh-target>`（失败自动回滚到 `listening-room-web`）。
