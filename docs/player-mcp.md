# 听音室 MCP 接口说明（云端中心 & Android 局域网端）

## 1. 云端听音室 MCP（完整 Agent 运维与曲库管理能力）

云端听音室（`listening-room-server`）原生内置 **MCP Streamable HTTP (`JSON-RPC 2.0`)** 端点：`/mcp`，遵循「**先检查与预览，再按单个或批量执行，操作可审计、可按批次回滚、全程凭据脱敏**」的 Agent 管理范式。

### 接入地址与分级认证
可在管理后台 **「系统设置 → 🤖 MCP 智能体控制接口」** 切换复制 **管理员 Token（完整读写）** 或 **只读 Token（`ro_*`，仅允许查询、体检、预览与脱敏导出，写操作返回 `-32003`）**，并在下方 **「🧾 MCP 变更批次审计与一键回滚」** 面板直接查看每次 Agent 批量修改的变更清单与一键回滚。支持两种认证方式（任选其一，含 `GET`/`POST`/`DELETE /mcp` 全端点鉴权）：
1. **HTTP Header（推荐）**：`Authorization: Bearer <MCP_TOKEN>`
2. **URL Query（兼容不支持自定义 Header 的客户端）**：`https://<host>/mcp?token=<MCP_TOKEN>`

示例 `mcpServers` 配置（Cursor / Claude / Antigravity 等）：
```json
{
  "mcpServers": {
    "listening-room": {
      "type": "streamable-http",
      "url": "http://192.168.11.19:8880/mcp",
      "headers": {
        "Authorization": "Bearer <MCP_TOKEN>"
      }
    }
  }
}
```

### 只读 MCP Resources（`resources/list` & `resources/read`）

| Resource URI | 说明 |
|---|---|
| `listening-room://overview` | 服务器运维总览（版本、运行时间、曲库/古典馆统计、活跃播放端、存储分布，自动脱敏不含凭据） |
| `listening-room://playlists/health` | 全部云端歌单健康体检（保存条目数、可解析曲目数、失效引用数、健康状态） |
| `listening-room://genres` | 全库流派分布、原始标签变体与“未知”流派统计 |
| `listening-room://sources` | 存储源、共享 WebDAV 连接、扫描进度与定时扫描配置（已脱敏） |
| `listening-room://downloads` | 下载配置与进行中/失败任务摘要 |
| `listening-room://streaming` | TIDAL / Qobuz / 网易云登录状态与海外代理状态（已脱敏） |

### 云端暴露的 26 个 MCP 工具

#### 一、歌单体检、失效引用修复、管理与备份回滚（推荐工作流）
1. **体检**：`playlist_manage(action="health")` 查看全部歌单的 `storedCount`（保存条目数）、`resolvableCount`（当前可解析曲目数）、`missingCount`（失效引用数）与 `status`（`healthy` / `degraded` / `broken` / `empty`）；`playlist_manage(action="detail", name=..., offset=0, limit=100)` 分页查看单个歌单与 `missingItems`。
2. **备份**：操作前调用 `backup_rollback(action="export_playlists")` 导出完整歌单（包含失效引用、在线曲目、原顺序、描述与封面，不含任何凭据）。
3. **预览 → 执行**：
   - 失效引用修复：`playlist_links(action="preview", name=... | playlists=[...])` → 核对唯一匹配与歧义/未匹配原因 → `playlist_links(action="apply", confirm=true, ...)`（自动返回可回滚 `batchId`）。
   - 歌单增删改：`playlist_manage(action="create" | "update_meta" | "add_tracks" | "remove_tracks" | "reorder" | "batch", preview=true)` 预演 → 确认后取消 `preview` 执行（逐项返回结果，添加自动去重，保留原顺序和在线曲目，返回 `batchId`）。
   - 流派整理：`genre_manage(action="list")` → `preview_synonyms` / `preview_set` → `apply_synonyms(confirm=true)` / `set(confirm=true)`（绝不自动猜测未知流派，无法判断保持“未知”，返回 `batchId`）。
4. **按批次回滚**：`backup_rollback(action="batches_list")` → `batch_detail(batch_id=...)` → `rollback_preview(batch_id=...)` → `rollback(batch_id=..., confirm=true)`。

| 工具名称 | 功能说明 |
|---|---|
| `playlist_manage` | 歌单体检 (`health`/`list`/`detail` 分页)、单/多歌单失效引用修复 (`links_preview`/`links_apply`)、创建/改名/简介封面/增删曲目/排序/多操作批处理 (`batch`，逐项返回结果，自动去重，保留顺序与在线曲目)、导出/恢复、心情歌单生成 |
| `playlist_links` | 针对全部、单个 (`name`) 或多个 (`playlists`) 歌单预览与修复失效引用；仅修复唯一确认匹配，歧义与无法匹配保留原位并返回详细原因，执行后记录 `batchId` |
| `genre_manage` | 列出流派与曲目数/未知数 (`list`)、预览与执行确定性同义合并 (`preview_synonyms`/`apply_synonyms`)、按指定曲目或专辑预览与批量修改展示分类 (`preview_set`/`set`)，不自动猜测未知流派，写入后记录 `batchId` |
| `backup_rollback` | 导出/恢复完整歌单（含失效引用/在线曲目/顺序/描述/封面）、导出/恢复脱敏用户资产备份（自动剔除令牌/密码/Cookie/API Key）、查询变更批次清单 (`batches_list`/`batch_detail`)、预览与执行按批次回滚 (`rollback_preview`/`rollback`) |

#### 二、系统运维、曲库治理、古典馆、文件与用户管理

| 工具名称 | 功能说明 |
|---|---|
| `server_admin` | 服务器总览（脱敏）、存储分布、运行时指标、运维审计与服务日志（脱敏）、缓存清理与缓存锁定保护、异常 Webhook 告警、脱敏用户资产备份与恢复、AI 大模型配置 |
| `library_tracks` | 曲库统计、多条件分页检索曲目、单曲元数据编辑（支持 `expected` 乐观锁）、批量流派/地区、真无损频谱验真、专辑主版本管理、用户标签、收藏与确认删除 |
| `library_governance` | 全库健康体检扫描、安全去重删除、专辑治理审计、高清封面搜索/应用/批量补齐、歌手别名合并/撤销/AI建议、入库治理规则管理、AI 诊断与补全、后台批量歌词/标签补齐 |
| `classical_manage` | 古典馆索引问题审计、确定性修复草案、带乐观锁的原子批量索引修订、只读目录结构复核、授权本地古典源物理清单盘点 |
| `classical_guide_manage` | 在线维护古典导览作品介绍（按 `composerKey` + `code` 唯一匹配，不覆盖原有 `note`/聆听提示，也不改曲库音轨元数据）：`list`/`get` 分页查询、`preview` 预览（新增/修改/无变化/重复键/无匹配/版本冲突）、`apply` 原子批量写入（最多 200 条，`confirm=true`，支持 `expected_revision` 乐观锁与 `batchId`）、`rollback` 按批次或最近一次回滚；保存后网页与手机端刷新即时生效 |
| `library_zh_names` | 线上曲库名称中文化（全库与按 `artist_id` 单艺人隔离）：`preview`/`claim`/`submit`/`apply`/`pause`/`cancel`/`status`/`jobs`/`issues`/`resolve`/`display_mode`/`rollback` |
| `files_manage` | 存储源文件系统浏览、子目录列举、新建目录、重命名/移动（自动改写索引路径）及确认删除 |
| `users_manage` | 多用户账号列表/创建/改角色/启停/细粒度权限/待审核通过拒绝/删除、会话撤销、自助注册策略及邀请码管理 |
| `archive_manage` | 本地到网盘/远端存储源的错峰归档状态、计划配置、限速启动与取消 |

#### 三、播放控制、搜歌、歌词、下载、存储源、流媒体与多端设备

| 工具名称 | 功能说明 |
|---|---|
| `player_status` | 读取播放状态、队列概览、曲库统计、下载配置、存储源与流媒体登录状态 |
| `player_control` | 播放/暂停、上下首、进度跳转、音量、随机/循环/Auto-DJ、无损音质档位、队列移除/移动、清空队列 |
| `player_select_track` | 立即播放 (`play`)、插播下一首 (`next`) 或追加到队列 (`add`)（单曲或批量） |
| `music_search` | 跨 `all` 或单平台 (`local`/`tidal`/`qobuz`/`netease`) 检索单曲/专辑/歌单/艺人，支持中英互搜、拼音、歌词全文与宽泛兜底 |
| `music_album_tracks` | 读取专辑/歌单/艺人曲目或在线艺人专辑目录 (`ARTIST_ALBUMS`)，支持分页 |
| `classical_hall_browse` | 浏览 4D 古典音乐馆（作曲家、作品多版本对比、指挥/乐团、分乐章曲目、关联作品漫游 `related`、本地 PDF 小册子 `booklets`）、设置首选录音（`set_preferred`）及单录音私人笔记与星评（`set_note`） |
| `music_lyrics` | 读取歌词/AI 导聆、触发 AI 导聆生成与轮询、双语翻译、搜索候选歌词、保存 LRC、查询缺歌词曲目 |
| `music_download` | 将 TIDAL/Qobuz/网易云 单曲、专辑、多专辑批量或歌单加入后台无损下载队列，支持 `preview` 预演落盘目标与音质 |
| `download_tasks` | 按分组 (`active`/`complete`/`failed`) 查询下载任务、已下载标记、修改默认落盘目录与防封策略、重试/取消/移除/置顶/清理 |
| `storage_sources` | 管理 `local`/`webdav`/`smb` 存储源（增删改、启停、测试、扫描、精准刷新路径、`refresh_openlist`）、共享 WebDAV 连接与定时自动扫描配置 |
| `streaming_manage` | 管理 TIDAL/Qobuz/网易云 账号（登录/扫码/设备码/登出）与按模块分流的海外代理配置 |
| `central_relay_manage` | 接入或断开 `music.5ifly.art` 多端云控中枢 |
| `playback_devices` | 多端播放区（Zones 控制与转移）、局域网 DLNA 投射与控制、私密分享链、听歌统计与历史、新专追踪雷达 |

---

## 2. Android 手机端局域网 MCP
Android 播放器在「设置 → 局域网遥控」启用后，在设备局域网地址追加 `/mcp` 提供轻量级播放控制工具（`player_status`、`music_search`、`music_album_tracks`、`player_control`、`player_select_track`），详见 `PlayerMcp.java`。
