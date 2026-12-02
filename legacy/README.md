# Legacy Backend Archive

此目录归档已退役的 Python / Node 后端服务与部署脚本，**线上已完全由 Rust 后端替代，请勿修改此目录中的代码用于线上功能开发**：

- 现役统一后端：`server/`（Rust，包含 Web 播放器、中继中枢、网易云网关、下载管理器、AI 网关）
- 现役管理台与播放器前端源码：`admin-web/`、`android/app/src/main/assets/remote/`（编译产物位于 `backend/admin_ui/dist/` 与 `android/app/src/main/assets/remote/app.js`）
- 现役部署脚本：`scripts/deploy_rust_server.sh`
- 安卓 OTA 发布脚本：`scripts/publish_android.py`
