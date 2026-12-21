# 线上曲库名称中文化：实现说明

需求见 `docs/requirements/online-library-chinese-display-names.md`。代码在 `server/src/zh_names.rs`，管理页入口在「曲库治理与元数据中心」的「🈶 名称中文化」卡片（`admin-web/src/components/ZhNamesPanel.vue`）。

## 改什么、不改什么

- 只改 `source_tracks.meta_json` 里的 `title`、`artist`、`albumArtist`、`album` 四个字段，然后按现有流程 `sync_mirror_from_db()` 同步曲库镜像。
- 不打开音频文件，不改文件名、目录、文件内容或内嵌标签，不改 `rel_path`、`file_name`、文件大小、曲目 ID、`tags_enriched`，不触发存储源扫描。
- 只读数据库，不访问任何云盘挂载点。

## 字段分类（`classify`）

| 分类 | 判定 | 处理 |
|---|---|---|
| empty / noLetters | 空、只有数字或标点 | 跳过 |
| chinese | 只有汉字，没有其他字母 | 跳过（包括人工已改成中文的值） |
| foreign | 拉丁、日文假名、韩文、西里尔等字母，且不是纯汉字 | 送 AI 翻译 |
| mixed | 汉字与外文字母混排，例如「七里香 (Live)」 | 送 AI，只译外文部分；原有汉字必须原样保留，否则进待复核 |
| garbled | 疑似乱码：UTF-8 被当成 Latin-1（如 `BjÃ¶rk`）、C1 控制字符、`�`、`???`、大量重音字母组成的 GBK 乱码 | 不送 AI，直接进待复核 |

已知限制：只含汉字的日文名（如「久石譲」「坂本龍一」）和繁体中文无法与中文区分，按「已是中文」跳过。

## 译名规则

送给 AI 的提示词见 `SYSTEM_PROMPT`，要点如下：

1. 有正式或公认中文名的，用正式名。
2. 没有的，曲名和专辑名意译，艺人名稳定音译。日文、韩文同样转成简体中文。
3. 作品编号与型号（Op.、BWV、K.、No. 等）和阿拉伯数字原样保留。
4. 版本信息要中文化并保留：Live→现场版，Remastered→重制版，Deluxe Edition→豪华版，Acoustic→不插电版，Instrumental→伴奏版，Demo→小样，Remix→混音版，Bonus Track→附赠曲。
5. 原文里的中文部分一字不改。
6. U2、AC/DC 这类名称可以保留原文，记为 `keep`。
7. AI 拿不准时返回 `sure:false`，记为待复核。

AI 的回复写入前还要经过以下校验（`reject_reason`），任何一条不通过都记为待复核，不会写进曲库：

- 译名不能为空，也不能含换行或过长；
- 必须包含汉字，且不能残留假名或韩文；
- 原文里的每一串数字都要保留；
- 版本词要保留：括号里或破折号后面的 Live、Acoustic 等，以及 Remaster、Deluxe，都要有对应的中文；
- 混排值里原有的汉字要原样保留。

### 一致性

译名按「类别 + 原文」存进 `zh_name_dict`。类别分三种：曲名、艺人（艺人与专辑艺人共用）、专辑。同一个原文在全库只有一个译名，所以同一专辑不会分裂成几个名字。

处理顺序是：先单个艺人，再组合署名，再专辑，最后曲名。后面的请求会附带已经定下的艺人译名（`glossary`），要求沿用。

## 任务流程

```
快照 snapshot → 翻译 translate → 写回 apply → 完成 done
```

- **快照**：启动时把四个字段里有 foreign、mixed 或 garbled 值的曲目 ID 存进 `zh_name_job_tracks`。范围是启动时的全部线上曲目，不分页。
- **翻译**：收集快照曲目还没有结论的名称，每批 30 个，串行调用，单并发，每次请求后间隔 1.2 秒。
  - 一批失败只把这一批记为 failed，任务继续；同一任务内最多重试 3 轮。
  - 连续 5 次请求失败（服务挂了、额度用完）时，任务自动暂停，可以从断点继续。
- **写回**：每 200 首一个事务。
  - 写之前重新读取曲目的当前值，只改仍需处理且词典有 `ok` 译名的字段，同时把原值写进 `zh_name_changes`。
  - 每 1000 首同步一次镜像，结束时再同步一次。
  - 存储源正在扫描时先等扫描结束。
- **幂等**：已经改成中文的字段下次就归为 chinese 并跳过；词典里已有结论的名称不会再调用 AI，所以重复执行不会改出不同的译名。
- **暂停与继续**：「暂停」在当前批次结束后停止，再点「继续任务」从断点接着跑。服务重启时，运行中的任务会被标成 `paused`，等管理员手动继续。

## 任务状态与统计

接口是 `POST /admin/api/action`，用 `action` 区分操作，都需要管理员身份。

| action | 作用 |
|---|---|
| `zh-names-preview` | 只读预览，内容包括：<br>• 线上曲目数、需处理曲目数、各字段分类计数；<br>• 待翻译名称数；<br>• 服务、出站数据范围、请求数、tokens、时长和费用估算；<br>• 各类代表样例。<br>传 `translate:true` 时会把样例名称（最多 60 个）发给 AI 试译，只返回结果，不写入任何数据。 |
| `zh-names-start` | 必须带 `confirm:true`。有暂停的任务就继续它；带 `fresh:true` 则新建任务，旧的暂停任务会被取消。 |
| `zh-names-pause` / `zh-names-cancel` | 暂停 / 终止暂停中的任务（已写入的改动保留，需要撤销用回滚）。 |
| `zh-names-status` / `zh-names-jobs` | 当前任务状态 / 最近 20 个任务。 |
| `zh-names-issues` | 待复核或失败清单，`status` 取 `review`、`failed` 或 `all`。 |
| `zh-names-resolve` | 人工确认一个名称的译名（`value`），或 `keep:true` 保留原文。下次执行任务时写入曲库。 |
| `zh-names-rollback` | 必须带 `jobId` 和 `confirm:true`，回滚该任务的改动。 |

任务的 `stats` 字段：

- `total`：快照曲目数；
- `processed`：已处理曲目数；
- `succeeded`、`skipped`、`review`、`failed`：按曲目统计的结果。只要有一个字段失败，该曲目就算 failed；否则只要有一个字段待复核，就算 review；否则有改动就算 succeeded，没有改动算 skipped；
- `fieldsChanged`：改动的字段总数；
- `aiRequests`、`aiErrors`：AI 请求数和失败数；
- `namesTranslated`、`namesKept`、`namesReview`、`namesFailed`：本任务新得到的名称结论数，依次为已翻译、保留原文、待复核、失败；
- `namesPending`：还没翻译的名称数；
- `lastError`：最近一次错误。

日志只写任务 ID、计数和错误原因，不写访问令牌或密钥。

## 待复核 / 失败清单格式

`zh-names-issues` 返回的每一项：

```json
{"kind": "artist", "original": "Mystery", "status": "review", "reason": "AI 不确定译名",
 "value": "AI 建议的译名（可能为空）", "attempts": 1, "tracks": 3, "trackIds": [ ... 最多 20 个 ]}
```

疑似乱码单独放在 `garbled` 数组里，每一项带 `field` 和 `trackIds`。乱码请在曲目编辑抽屉里手工修正；修正成中文后，任务会自动跳过这些字段。

## 回滚

`zh_name_changes` 记录了每个被改字段的原值、新值、任务 ID 和写入时间。

回滚某个任务时，对它改过的每个字段：

- 如果当前值仍是任务写入的译名，就恢复原值；
- 如果之后被人工改过，就不动它，计入 `conflicts`。

回滚只碰这四个名称字段。改动记录会标上 `rolled_back_at`，可以审计；最后同步一次镜像。

## 防止被重新读标签覆盖

重新读取文件标签会把名称恢复成文件里的原文，涉及两条路径：存储源扫描时文件有变化，以及 `apply_probe`（例如 DSF 标签补读、按需补读标签）。

为此，`Store` 在这两处会套用 `zh_name_changes` 里还没回滚的记录：

- 字段的值与记录的原值相同时，换回中文名；
- 字段是别的值（文件标签改了，或人工改过）时，不动。

`tag_seed_cache` 里保存的始终是文件标签的原始值。

## 搜索：中文名和原名都能搜到

曲库只显示中文名，但搜索时原名照样有效：

- 同步曲库镜像时，`zh_name_changes` 里还没回滚、且字段仍是译名的原名会作为曲目的搜索词（`origNames`）。它只进搜索索引，不写进 `meta_json`，也不会返回给前端。
- 网页和 App 的曲库搜索、古典作品和专辑搜索，以及艺人筛选列表都覆盖原名。比如艺人「酷玩乐队」可以用「Coldplay」搜到。
- 管理后台曲库列表的搜索也覆盖原名。
- 回滚之后原名恢复显示，中文译名就不再作为搜索词。

## 外部翻译（本地 Codex 经 MCP）

使用 MCP 工具 `library_zh_names` 时，线上服务器不调用任何 AI。流程如下：

1. `preview`：查看统计。
2. `claim`：领取一批待翻译名称，返回 `items`、`remaining` 和译名规则 `rules`。每项包括类别 `kind`、原文 `original`、分类 `class`、参考信息 `context`，以及已定的艺人译名 `glossary`。
3. 按 `rules` 翻译。
4. `submit`：交回 `items: [{kind, original, zh, sure}]`。
   - 服务器用和 AI 回复相同的规则校验：
     - 通过的进词典；
     - 不合格的或 `sure=false` 的进待复核清单；
     - 不需要翻译的原文和非法的 `kind` 直接拒收；
   - 拒收和待复核的项都在 `rejected` 里返回原因。
   - 每个领取到的名称都要交回，否则它会一直留在清单里。
5. 重复第 2 到 4 步，直到 `remaining` 为 0。
6. `apply`（`confirm=true`）：启动 `external` 模式的写回任务。它只按词典写回，没有译名的名称记为失败；以后补交译名，再执行一次 `apply` 即可。
7. `status`、`issues`、`cancel`、`rollback`（`job_id`、`confirm=true`）：与管理接口相同。

所有操作在日志里记为 `MCP`。

## 按艺人范围隔离的曲名中文化（`artist_id`）

当只需要为特定艺人（如合并了 `Leehom Wang` 别名的「王力宏」）添加中文显示曲名时，可为 `library_zh_names` 传入可选参数 `artist_id`（支持规范艺人 ID、合并后艺人名、合并前别名或曲库艺人组 ID）：

- **严格艺人范围**：按 `artist_merges` + `artist` 字段拆分后的规范艺人 ID 筛选，不按曲名、专辑名、专辑艺人或全文子串匹配归属（例如仅在曲名中出现 `feat. 王力宏` 但艺人字段为其他艺人的曲目不纳入）。
- **只处理曲名（`title`）**：不翻译艺人名、专辑艺人名或专辑名。
- **按艺人隔离词典**：译名写入独立的 `zh_name_artist_dict(artist_id, kind, original)`，不污染全库 `zh_name_dict`，其他艺人的同名曲目显示名绝不受影响。
- **仅覆盖展示名**：写回时在 `zh_name_changes` 记录 `overlay_only = 1`，不修改 `source_tracks.meta_json` 里的源曲目名，也不改文件、文件名或内嵌标签；中文模式下显示中文名，原始模式显示原名，双语搜索均可命中，重扫或镜像同步后覆盖继续保留。
- **范围锁定与校验**：`claim` 返回并锁定 `job_id` 与规范艺人范围；`submit` 拒绝非 `title` 或范围外的曲名；`apply`、`status`、`issues`、`cancel`、`rollback` 均返回并校验规范艺人名称与 ID。不传 `artist_id` 时原有全库流程保持不变。
