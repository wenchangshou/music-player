# 听音室 MCP 接口说明（Web 独立端 & Android 局域网端）

## 1. Web 独立无损中心 MCP（完整管理能力）

Web 听音室（`web_player_server.py`）原生内置 **MCP Streamable HTTP (`JSON-RPC 2.0`)** 端点：`/mcp`。

### 接入地址与认证
可在网页端左侧 **「流媒体与代理」→「🤖 MCP 智能体控制接口」** 一键复制连接配置。支持两种认证方式（任选其一）：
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

### Web 端暴露的 11 个 MCP 工具

| 工具名称 | 功能说明 |
|---|---|
| `player_status` | 读取当前播放状态、正在播放曲目规格、队列概览、曲库统计、下载与流媒体登录状态 |
| `player_control` | 播放/暂停、上下首、进度跳转 (`seek`)、音量调节 (`volume`)、随机/循环、无损音质档位切换 (`quality`)、清空队列 |
| `player_select_track` | 立即播放 (`play`)、插播下一首 (`next`) 或追加到队列 (`add`)（支持本地/WebDAV/SMB 与 TIDAL/Qobuz/网易云曲目及批量曲目数组） |
| `music_search` | 在 `all`（跨全平台并发联合检索）或单个平台 (`local` / `tidal` / `qobuz` / `netease`) 搜索单曲、专辑、歌单或艺人 |
| `music_album_tracks` | 读取任意平台专辑、歌单或艺人的完整曲目列表 |
| `classical_hall_browse` | 检索与浏览 4D 古典音乐馆（作曲家、作品多版本对比、指挥/乐团、分乐章曲目） |
| `music_lyrics` | 获取任意本地或在线曲目的 LRC 同步歌词或 AI 导聆指南 |
| `music_download` | 将 `tidal` / `qobuz` / `netease` 的单曲、整张专辑或整个歌单以最高可用无损音质（Hi-Res FLAC）加入下载队列，自动内嵌 `1000×1000` 封面与歌词，直写指定本地文件夹、WebDAV（如 `/115/音乐下载`）或 Samba 并秒级增量入库 |
| `download_tasks` | 查看下载进度 (`list`)、修改默认落盘存储源与并发数 (`set_target`)、重试失败任务 (`retry`)、取消 (`cancel`)、置顶 (`prioritize`) 或清理记录 (`clear`) |
| `storage_sources` | 查看、新增/编辑、测试连接、增量扫描或移除 `local`（文件夹）、`webdav`（OpenList / 115 / 百度网盘 / NAS）、`smb`（Samba）存储源 |
| `streaming_manage` | 查看 TIDAL / Qobuz / 网易云登录状态，修改或实测海外代理连通性 (`set_proxy` / `test_proxy`)，更新平台凭证 |

---

## 2. Android 手机端局域网 MCP
Android 播放器在「设置 → 局域网遥控」启用后，在设备局域网地址追加 `/mcp` 提供轻量级播放控制工具（`player_status`、`music_search`、`music_album_tracks`、`player_control`、`player_select_track`），详见 `PlayerMcp.java`。
