<template>
  <div>
    <div class="page-header">
      <div>
        <h2>音源与文件管理</h2>
        <p>统一管理 WebDAV 服务器连接，再按需引用连接挂载多个子目录到「本地曲库」或「古典音乐馆」（同时支持 SMB 共享与本地目录）。</p>
      </div>
      <n-space>
        <n-button secondary @click="scanSource('')">
          <template #icon><n-icon><RefreshOutline /></n-icon></template>
          扫描全部音源
        </n-button>
        <n-button secondary type="info" @click="openConnEditor(null, false)">
          <template #icon><n-icon><CloudOutline /></n-icon></template>
          新建 WebDAV 连接
        </n-button>
        <n-button type="primary" @click="openEditor(null)">
          <template #icon><n-icon><AddOutline /></n-icon></template>
          挂载音乐目录
        </n-button>
      </n-space>
    </div>

    <n-tabs v-model:value="activeTab" type="line" size="large" animated class="sources-tabs">
      <!-- Tab 1: File Explorer -->
      <n-tab-pane name="files" display-directive="show">
        <template #tab>
          <n-space align="center" :size="6">
            <n-icon :size="16"><FolderOpenOutline /></n-icon>
            <span>文件管理</span>
          </n-space>
        </template>

        <FileManagerPanel
          ref="fileManagerRef"
          :initial-root="selectedExplorerRoot"
          @scan-source="scanSource"
        />
      </n-tab-pane>

      <!-- Tab 2: Music Directories (Sources) -->
      <n-tab-pane name="sources" display-directive="show">
        <template #tab>
          <n-space align="center" :size="6">
            <n-icon :size="16"><ServerOutline /></n-icon>
            <span>音乐目录</span>
            <n-tag size="tiny" round :bordered="false">
              <template v-if="enabledCount < sources.length">
                {{ enabledCount }}/{{ sources.length }}
              </template>
              <template v-else>{{ sources.length }}</template>
            </n-tag>
          </n-space>
        </template>

        <!-- Scheduled Incremental Scan & OpenList Cache Refresh -->
        <n-card size="small" style="margin-bottom: 14px">
          <template #header>
            <n-space align="center" :size="8" wrap>
              <span>目录变化监测与定时巡检</span>
              <n-tag size="tiny" round :type="autoScan.enabled ? 'success' : 'default'" :bordered="false">
                {{ autoScan.enabled ? `每 ${autoScan.intervalMinutes} 分钟自动巡检` : "未启用定时巡检" }}
              </n-tag>
            </n-space>
          </template>
          <template #header-extra>
            <n-space :size="8">
              <n-button size="tiny" secondary :loading="autoScanRunning" @click="runAutoScanNow">
                🔄 立即巡检一次
              </n-button>
              <n-button size="tiny" type="primary" :loading="autoScanSaving" @click="saveAutoScan">
                保存计划
              </n-button>
            </n-space>
          </template>
          <div class="watch-panel">
            <n-space align="center" :size="10" wrap>
              <n-switch v-model:value="autoScan.watchEnabled" aria-label="监测目录变化" />
              <strong>监测目录变化</strong>
              <n-tag size="small" :type="watch.errors ? 'warning' : watchActive ? 'success' : 'default'" :bordered="false">
                {{ watchActive !== autoScan.watchEnabled ? '待保存' : watchActive ? (watch.errors ? '部分目录异常' : '已启用') : '已关闭' }}
              </n-tag>
            </n-space>
            <p>适用于 CloudDrive2 同步。约每分钟检查一轮，网盘分批轮询。文件稳定至少 45 秒后更新曲库，删除至少等待 3 分钟。监测与定时巡检共用下方的目标音源。</p>
            <div v-if="watchActive" aria-live="polite">
              <template v-if="watch.at">
                上轮 {{ fmtTimeAgo(watch.at) }} · 检查 {{ watch.checked }} 个目录 · 等待稳定 {{ watch.pending }} · 更新 {{ watch.changes }}
                <span v-if="watch.paused"> · 暂缓 {{ watch.paused }} 个音源</span>
                <span v-if="watch.lastChange"> · 最近入库变化 {{ fmtTimeAgo(watch.lastChange) }}</span>
                <p v-if="watch.errors">部分目录不可用或变化异常，已保留原索引。请检查挂载和系统日志。</p>
              </template>
              <template v-else>等待首次检查。播放、下载或手动扫描期间可能延后。</template>
            </div>
          </div>
          <n-space align="center" :size="14" wrap>
            <n-space align="center" :size="6">
              <n-switch v-model:value="autoScan.enabled" />
              <span style="font-size: 13px">启用定时巡检</span>
            </n-space>
            <n-select
              v-model:value="autoScan.intervalMinutes"
              size="small"
              :options="intervalOptions"
              style="width: 145px"
            />
            <n-space align="center" :size="6">
              <n-switch v-model:value="autoScan.refreshOpenlist" />
              <span style="font-size: 13px">扫描前刷新 OpenList 缓存</span>
            </n-space>
            <n-select
              v-model:value="autoScan.sourceIds"
              size="small"
              multiple
              clearable
              placeholder="目标音源（留空=全部已启用）"
              :options="autoScanSourceOptions"
              style="min-width: 240px; max-width: 360px"
            />
          </n-space>
          <div v-if="autoScan.lastRunAt || autoScan.lastSummary" style="font-size: 12px; opacity: 0.72; margin-top: 8px">
            <span v-if="autoScan.lastRunAt">上次巡检：{{ fmtTimeAgo(autoScan.lastRunAt) }}</span>
            <span v-if="autoScan.lastSummary"> · {{ autoScan.lastSummary }}</span>
          </div>
        </n-card>

        <n-card size="small">
          <template #header>已挂载音乐目录</template>
          <template #header-extra>
            <n-space align="center" :size="8">
              <n-tag size="small" round :bordered="false">
                <template v-if="enabledCount < sources.length">
                  已启用 {{ enabledCount }} / 共 {{ sources.length }} 个目录
                </template>
                <template v-else>{{ sources.length }} 个目录</template>
              </n-tag>
              <n-button size="tiny" type="primary" @click="openEditor(null)">+ 挂载目录</n-button>
            </n-space>
          </template>

          <n-empty v-if="!sources.length" description="尚未挂载任何音乐目录，点击右上角添加" style="padding: 36px 0" />

          <div v-else class="source-list">
            <div v-for="s in sources" :key="s.id" class="source-row" :class="{ disabled: !s.enabled }">
              <div class="source-info">
                <n-space align="center" :size="6" wrap>
                  <strong style="font-size: 14.5px">{{ s.name }}</strong>
                  <n-tag v-if="!s.enabled" size="tiny" type="default" :bordered="false">⏸ 已禁用</n-tag>
                  <n-tag size="tiny" type="info" :bordered="false">{{ s.kind.toUpperCase() }}</n-tag>
                  <n-tag
                    v-if="s.kind === 'webdav' && s.config.connectionName"
                    size="tiny"
                    type="primary"
                    :bordered="false"
                    style="cursor: pointer"
                    @click="jumpEditConn(s.config.connectionId || '')"
                  >
                    🔗 {{ s.config.connectionName }}
                  </n-tag>
                  <n-tag size="tiny" :type="s.libraryType === 'classical' ? 'warning' : 'default'" :bordered="false">
                    {{ s.libraryType === "classical" ? "🎻 古典音乐馆" : "🎵 本地曲库" }}
                  </n-tag>
                  <n-tag v-if="s.kind === 'webdav' && s.config.direct302 !== false" size="tiny" type="success" :bordered="false">
                    ⚡ 302 直连
                  </n-tag>
                  <n-tag v-if="s.rateLimited" size="tiny" type="warning" :bordered="false">🛡️ 防风控</n-tag>
                  <n-tag
                    v-if="s.enabled && s.health?.status === 'rate_limited'"
                    size="tiny"
                    type="error"
                    :bordered="false"
                  >
                    🟠 限流冷却中{{ s.health.cooldownRemaining > 0 ? ` (${s.health.cooldownRemaining}s)` : "" }}
                  </n-tag>
                  <n-tag
                    v-else-if="s.enabled && s.health?.status === 'error'"
                    size="tiny"
                    type="error"
                    :bordered="false"
                  >
                    🔴 拉流异常 ({{ s.health.consecutiveFailures }})
                  </n-tag>
                  <n-tag
                    v-else-if="s.enabled && s.health?.lastOkAt"
                    size="tiny"
                    type="success"
                    :bordered="false"
                  >
                    🟢 拉流正常
                  </n-tag>
                </n-space>
                <div class="source-path mono">
                  {{ formatSourceLocation(s) }} · {{ s.trackCount.toLocaleString() }} 首曲目
                  <span v-if="s.lastScanAt"> · 上次扫描 {{ fmtTimeAgo(s.lastScanAt) }}</span>
                </div>
                <div v-if="s.lastError" style="color: #ef4444; font-size: 12px; margin-top: 3px">
                  扫描错误：{{ s.lastError }}
                </div>
                <div
                  v-if="s.health && s.health.status !== 'ok' && s.health.lastError"
                  style="color: #f59e0b; font-size: 12px; margin-top: 3px"
                >
                  拉流告警：{{ s.health.lastError }}
                  <span v-if="s.health.lastErrorAt">（{{ fmtTimeAgo(s.health.lastErrorAt) }}）</span>
                </div>
              </div>

              <n-space :size="6" align="center">
                <n-button
                  size="small"
                  secondary
                  :type="s.enabled ? 'warning' : 'success'"
                  :loading="togglingId === s.id"
                  @click="toggleSourceEnabled(s)"
                >
                  {{ s.enabled ? "禁用" : "启用" }}
                </n-button>
                <n-button size="small" secondary :disabled="!s.enabled" @click="scanSource(s.id)">扫描</n-button>
                <n-button
                  v-if="s.kind === 'webdav'"
                  size="small"
                  secondary
                  type="primary"
                  :disabled="!s.enabled"
                  :loading="refreshingOpenlistId === s.id"
                  @click="refreshOpenlistAndScan(s)"
                >
                  刷缓存扫描
                </n-button>
                <n-button size="small" secondary type="info" :disabled="!s.enabled" @click="openInFileManager(s.id)">
                  管理文件
                </n-button>
                <n-button size="small" secondary @click="openEditor(s)">编辑</n-button>
                <n-button size="small" secondary type="error" @click="confirmDelete(s)">删除</n-button>
              </n-space>
            </div>
          </div>
        </n-card>
      </n-tab-pane>

      <!-- Tab 3: Shared WebDAV Connection Pool -->
      <n-tab-pane name="webdav" display-directive="show">
        <template #tab>
          <n-space align="center" :size="6">
            <n-icon :size="16"><CloudOutline /></n-icon>
            <span>WebDAV 连接管理</span>
            <n-tag size="tiny" round :bordered="false">{{ webdavConnections.length }}</n-tag>
          </n-space>
        </template>

        <!-- Scheduled Incremental Scan & OpenList Cache Refresh -->
        <n-card size="small">
          <template #header>WebDAV 服务器连接池</template>
          <template #header-extra>
            <n-button size="tiny" type="primary" @click="openConnEditor(null, false)">+ 新建 WebDAV 连接</n-button>
          </template>

          <n-alert type="info" :bordered="false" style="margin-bottom: 12px">
            在这里统一维护 OpenList / AList / CloudDrive2 / NAS 的 WebDAV 地址与凭据；修改连接密码或地址后，所有引用该连接的音乐目录自动同步生效。
          </n-alert>

          <n-empty
            v-if="!webdavConnections.length"
            description="暂无 WebDAV 连接，点击右上角新建后即可挂载多个子目录"
            style="padding: 36px 0"
          />

          <div v-else class="source-list">
            <div v-for="c in webdavConnections" :key="c.id" class="source-row">
              <div class="source-info">
                <n-space align="center" :size="6" wrap>
                  <strong style="font-size: 14.5px">{{ c.name }}</strong>
                  <n-tag size="tiny" type="info" :bordered="false">WEBDAV</n-tag>
                  <n-tag v-if="c.direct302" size="tiny" type="success" :bordered="false">⚡ 302 直连</n-tag>
                  <n-tag v-if="c.rateLimited" size="tiny" type="warning" :bordered="false">🛡️ 默认防风控</n-tag>
                  <n-tag size="tiny" :type="c.refCount > 0 ? 'primary' : 'default'" :bordered="false">
                    已挂载 {{ c.refCount }} 个目录
                  </n-tag>
                </n-space>
                <div class="source-path mono">
                  {{ c.url }}
                  <span v-if="c.username"> · 用户：{{ c.username }}</span>
                  <span v-if="c.hasPassword"> · 已保存密码</span>
                </div>
                <div v-if="c.notes" style="font-size: 12px; opacity: 0.72; margin-top: 3px">{{ c.notes }}</div>
                <div v-if="c.refSources?.length" style="margin-top: 6px; display: flex; flex-wrap: wrap; gap: 6px">
                  <n-tag
                    v-for="refSrc in c.refSources"
                    :key="refSrc.id"
                    size="small"
                    :bordered="true"
                    :type="refSrc.enabled ? (refSrc.libraryType === 'classical' ? 'warning' : 'default') : 'default'"
                    style="cursor: pointer"
                    @click="openSourceById(refSrc.id)"
                  >
                    {{ refSrc.libraryType === "classical" ? "🎻" : "🎵" }} {{ refSrc.name }}
                    <span class="mono" style="opacity: 0.75; margin-left: 4px">{{ refSrc.subpath || "/" }}</span>
                  </n-tag>
                </div>
              </div>

              <n-space :size="6" align="center">
                <n-button size="small" type="primary" secondary @click="mountFromConnection(c)">
                  + 挂载目录
                </n-button>
                <n-button size="small" secondary :loading="testingConnId === c.id" @click="quickTestConn(c)">
                  测试
                </n-button>
                <n-button size="small" secondary @click="openConnEditor(c, false)">编辑</n-button>
                <n-button
                  size="small"
                  secondary
                  type="error"
                  :disabled="c.refCount > 0"
                  :title="c.refCount > 0 ? '请先移除引用此连接的音乐目录' : '删除连接'"
                  @click="confirmDeleteConn(c)"
                >
                  删除
                </n-button>
              </n-space>
            </div>
          </div>
        </n-card>
      </n-tab-pane>
    </n-tabs>

    <!-- Drawer 1: Mount / Edit Music Directory -->
    <n-drawer v-model:show="editorOpen" :width="540" placement="right">
      <n-drawer-content :title="form.id ? `编辑音乐目录：${form.name}` : '挂载音乐目录'" closable>
        <n-form label-placement="top" size="small">
          <n-grid :cols="2" :x-gap="12">
            <n-form-item-gi label="存储协议">
              <n-select
                v-model:value="form.kind"
                :options="[
                  { label: 'WebDAV (引用共享连接)', value: 'webdav' },
                  { label: 'Samba / SMB 局域网共享', value: 'smb' },
                  { label: '服务器本地目录', value: 'local' },
                ]"
              />
            </n-form-item-gi>
            <n-form-item-gi label="归属音乐馆（严格隔离）">
              <n-select
                v-model:value="form.libraryType"
                :options="[
                  { label: '🎵 本地曲库（标准音乐源）', value: 'standard' },
                  { label: '🎻 古典音乐馆（作品/乐章/版本）', value: 'classical' },
                ]"
              />
            </n-form-item-gi>
            <n-form-item-gi :span="2" label="目录显示名称">
              <n-input v-model:value="form.name" placeholder="例如：115 音乐下载 / 115 古典音乐馆（留空则按子目录名自动命名）" />
            </n-form-item-gi>
          </n-grid>

          <!-- WebDAV Fields (Reference Shared Connection) -->
          <template v-if="form.kind === 'webdav'">
            <n-form-item label="引用 WebDAV 连接">
              <div style="display: flex; gap: 8px; width: 100%">
                <n-select
                  v-model:value="form.davConnId"
                  :options="webdavConnOptions"
                  placeholder="请选择已配置的 WebDAV 连接"
                  style="flex: 1"
                  @update:value="onSelectWebdavConn"
                />
                <n-button secondary type="info" @click="openConnEditor(null, true)">+ 新建连接</n-button>
              </div>
            </n-form-item>

            <n-card v-if="selectedConn" size="small" style="margin-bottom: 12px">
              <div style="font-size: 12px; display: flex; flex-direction: column; gap: 3px">
                <div>
                  <strong>{{ selectedConn.name }}</strong>
                  <n-tag v-if="selectedConn.direct302" size="tiny" type="success" :bordered="false" style="margin-left: 6px">
                    ⚡ 302 直连
                  </n-tag>
                </div>
                <div class="mono" style="opacity: 0.72">
                  {{ selectedConn.url }}<span v-if="selectedConn.username"> · 用户：{{ selectedConn.username }}</span>
                </div>
              </div>
            </n-card>

            <n-form-item label="挂载子目录路径（可下方直接点选，留空为根目录）">
              <div style="display: flex; gap: 8px; width: 100%">
                <n-input v-model:value="form.davSubpath" placeholder="/115/音乐下载" style="flex: 1" />
                <n-button secondary type="primary" :loading="browseLoading" :disabled="!form.davConnId && !form.davUrl.trim()" @click="browseTo(form.davSubpath.trim() || '/')">
                  🔄 刷新目录树
                </n-button>
              </div>
            </n-form-item>

            <!-- Inline Clickable Remote Directory Browser -->
            <n-card
              v-if="!form.davUseCustom && form.davConnId"
              size="small"
              style="margin-bottom: 12px"
            >
              <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 8px; flex-wrap: wrap">
                <div class="mono" style="font-size: 12px; color: var(--n-text-color); word-break: break-all">
                  📂 {{ browsePath }}
                  <span v-if="browseAudioCount > 0" style="opacity: 0.7">（含 {{ browseAudioCount }} 首音频）</span>
                </div>
                <n-space :size="6">
                  <n-button size="tiny" secondary :disabled="!browseParent || browseLoading" @click="browseTo(browseParent || '/')">
                    ↑ 上一级
                  </n-button>
                  <n-button size="tiny" type="primary" @click="applyBrowsePath(browsePath)">
                    ✓ 选定当前路径
                  </n-button>
                </n-space>
              </div>
              <n-alert v-if="browseError" type="error" :bordered="false" style="margin-bottom: 8px">{{ browseError }}</n-alert>
              <div class="browse-list" style="max-height: 200px">
                <div v-if="browseLoading" style="font-size: 12px; opacity: 0.65; padding: 10px 4px">正在读取远程目录…</div>
                <div v-else-if="!browseDirs.length" style="font-size: 12px; opacity: 0.65; padding: 8px 4px">
                  此目录下无子文件夹，可点击上方「选定当前路径」。
                </div>
                <div v-for="d in browseDirs" :key="d.path" class="browse-item" @click="browseTo(d.path)">
                  <span style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap">📁 {{ d.name }}</span>
                  <n-space :size="6" align="center" style="flex-shrink: 0">
                    <n-button size="tiny" type="primary" quaternary @click.stop="applyBrowsePath(d.path)">选择</n-button>
                    <span style="font-size: 11.5px; opacity: 0.6">进入 ›</span>
                  </n-space>
                </div>
              </div>
            </n-card>

            <div style="margin-bottom: 10px">
              <n-checkbox v-model:checked="form.davUseCustom">
                <span style="font-size: 12px; opacity: 0.78">高级：不使用连接池，单独填写此目录的 WebDAV 地址与账号</span>
              </n-checkbox>
            </div>

            <template v-if="form.davUseCustom">
              <n-form-item label="独立 WebDAV 地址 (URL)">
                <n-input v-model:value="form.davUrl" placeholder="http://127.0.0.1:5244/dav" />
              </n-form-item>
              <n-grid :cols="2" :x-gap="12">
                <n-form-item-gi label="用户名">
                  <n-input v-model:value="form.davUser" autocomplete="off" />
                </n-form-item-gi>
                <n-form-item-gi label="密码（编辑留空则保留原密码）">
                  <n-input v-model:value="form.davPass" type="password" show-password-on="click" autocomplete="new-password" />
                </n-form-item-gi>
              </n-grid>
              <n-checkbox v-model:checked="form.davDirect302" style="margin-bottom: 12px">
                ⚡ 开启 302 网盘直连分流
              </n-checkbox>
            </template>
          </template>

          <!-- SMB Fields -->
          <template v-else-if="form.kind === 'smb'">
            <n-grid :cols="2" :x-gap="12">
              <n-form-item-gi label="NAS / 主机地址">
                <n-input v-model:value="form.smbHost" placeholder="192.168.11.10" />
              </n-form-item-gi>
              <n-form-item-gi label="端口">
                <n-input-number v-model:value="form.smbPort" :min="1" :max="65535" style="width: 100%" />
              </n-form-item-gi>
              <n-form-item-gi label="共享名 (Share)">
                <n-input v-model:value="form.smbShare" placeholder="music" />
              </n-form-item-gi>
              <n-form-item-gi label="子目录路径（可选）">
                <n-input v-model:value="form.smbSubpath" placeholder="FLAC" />
              </n-form-item-gi>
              <n-form-item-gi label="用户名">
                <n-input v-model:value="form.smbUser" autocomplete="off" />
              </n-form-item-gi>
              <n-form-item-gi label="密码">
                <n-input v-model:value="form.smbPass" type="password" show-password-on="click" autocomplete="new-password" />
              </n-form-item-gi>
            </n-grid>
          </template>

          <!-- Local Fields -->
          <template v-else>
            <n-form-item label="服务器本地绝对路径">
              <n-input v-model:value="form.localPath" placeholder="/hdd-data/music" />
            </n-form-item>
          </template>

          <n-card size="small" style="margin-bottom: 12px">
            <n-checkbox v-model:checked="form.enabled">
              <strong>启用此音乐目录</strong>
            </n-checkbox>
            <div style="font-size: 12px; opacity: 0.68; margin-top: 4px; padding-left: 24px">
              禁用后不会删除配置与已索引记录，但会暂时从曲库展示、全部扫描与下载目标列表中隐藏；随时可一键恢复启用。
            </div>
          </n-card>

          <n-card size="small" style="margin-bottom: 12px">
            <n-checkbox v-model:checked="form.rateLimited">
              <strong>🛡️ 网盘防风控模式（115 / 百度网盘 / 云盘挂载推荐）</strong>
            </n-checkbox>
            <div style="font-size: 12px; opacity: 0.68; margin-top: 4px; padding-left: 24px">
              首次仅通过目录列表秒级建库，避免批量拉文件触发风控；播放或浏览专辑时按需补齐内嵌标签。
            </div>
          </n-card>

          <n-alert v-if="testResult" :type="testResult.ok ? 'success' : 'error'" :bordered="false" style="margin-top: 6px">
            {{ testResult.msg }}
          </n-alert>
        </n-form>

        <template #footer>
          <n-space justify="space-between" style="width: 100%">
            <n-button secondary :loading="testing" @click="testConnection">测试目录连接</n-button>
            <n-space>
              <n-button @click="editorOpen = false">取消</n-button>
              <n-button type="primary" :loading="saving" @click="saveSource">保存并扫描</n-button>
            </n-space>
          </n-space>
        </template>
      </n-drawer-content>
    </n-drawer>

    <!-- Drawer 2: Add / Edit Shared WebDAV Connection -->
    <n-drawer v-model:show="connEditorOpen" :width="480" placement="right">
      <n-drawer-content :title="connForm.id ? `编辑 WebDAV 连接：${connForm.name}` : '新建 WebDAV 连接'" closable>
        <n-form label-placement="top" size="small">
          <n-form-item label="连接名称">
            <n-input v-model:value="connForm.name" placeholder="例如：115 · OpenList / 群晖 NAS WebDAV" />
          </n-form-item>
          <n-form-item label="WebDAV 服务地址 (URL)">
            <n-input v-model:value="connForm.url" placeholder="http://127.0.0.1:5244/dav" />
          </n-form-item>
          <n-grid :cols="2" :x-gap="12">
            <n-form-item-gi label="用户名">
              <n-input v-model:value="connForm.username" autocomplete="off" />
            </n-form-item-gi>
            <n-form-item-gi label="密码（编辑留空则保留原密码）">
              <n-input
                v-model:value="connForm.password"
                type="password"
                show-password-on="click"
                autocomplete="new-password"
                :placeholder="connForm.hasPassword ? '已保存密码（留空保持不变）' : '可选'"
              />
            </n-form-item-gi>
          </n-grid>
          <n-card size="small" style="margin-bottom: 12px">
            <n-checkbox v-model:checked="connForm.direct302">
              <strong>⚡ 开启 OpenList / WebDAV 302 网盘直连分流（推荐）</strong>
            </n-checkbox>
            <div style="font-size: 12px; opacity: 0.68; margin-top: 4px; padding-left: 24px">
              所有引用此连接的音乐目录都会共享 302 直连设置，播放时直连网盘 CDN 节省服务器带宽。
            </div>
          </n-card>
          <n-card size="small" style="margin-bottom: 12px">
            <n-checkbox v-model:checked="connForm.rateLimited">
              <strong>🛡️ 新挂载目录默认开启防风控模式</strong>
            </n-checkbox>
            <div style="font-size: 12px; opacity: 0.68; margin-top: 4px; padding-left: 24px">
              115 / 百度网盘等云盘建议勾选；局域网 NAS 可取消以加速全量读取内嵌标签。
            </div>
          </n-card>
          <n-form-item label="备注（可选）">
            <n-input v-model:value="connForm.notes" placeholder="例如：家里的 OpenList 115 开放平台驱动" />
          </n-form-item>
          <n-alert v-if="connTestResult" :type="connTestResult.ok ? 'success' : 'error'" :bordered="false">
            {{ connTestResult.msg }}
          </n-alert>
        </n-form>
        <template #footer>
          <n-space justify="space-between" style="width: 100%">
            <n-button secondary :loading="connTesting" @click="testConnForm">测试连接</n-button>
            <n-space>
              <n-button @click="connEditorOpen = false">取消</n-button>
              <n-button type="primary" :loading="connSaving" @click="saveConnForm">保存连接</n-button>
            </n-space>
          </n-space>
        </template>
      </n-drawer-content>
    </n-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from "vue";
import { useRoute } from "vue-router";
import {
  NAlert,
  NButton,
  NCard,
  NCheckbox,
  NDrawer,
  NDrawerContent,
  NEmpty,
  NForm,
  NFormItem,
  NFormItemGi,
  NGrid,
  NIcon,
  NInput,
  NInputNumber,
  NSelect,
  NSpace,
  NSwitch,
  NTabPane,
  NTabs,
  NTag,
  useDialog,
  useMessage,
} from "naive-ui";
import { AddOutline, CloudOutline, FolderOpenOutline, RefreshOutline, ServerOutline } from "@vicons/ionicons5";
import { callAdmin, callControl } from "../api/client";
import FileManagerPanel from "../components/FileManagerPanel.vue";
import { useAdminStore } from "../stores/admin";
import type { ScanStatus, SourceItem, WebDavConnectionItem } from "../types/api";
import { fmtTimeAgo } from "../utils/format";

const route = useRoute();
const store = useAdminStore();
const message = useMessage();
const dialog = useDialog();

const initialTab = route.query.tab === "sources" ? "sources" : route.query.tab === "webdav" ? "webdav" : "files";
const activeTab = ref<"files" | "sources" | "webdav">(initialTab);
const selectedExplorerRoot = ref("");
const fileManagerRef = ref<InstanceType<typeof FileManagerPanel> | null>(null);

const sources = computed(() => store.overview?.sources ?? []);
const webdavConnections = computed<WebDavConnectionItem[]>(() => store.overview?.webdavConnections ?? []);
const enabledCount = computed(() => sources.value.filter((s) => s.enabled).length);
const togglingId = ref("");
const refreshingOpenlistId = ref("");
const autoScanSaving = ref(false);
const autoScanRunning = ref(false);
type WatchStatus = { at?:number; checked?:number; changes?:number; paused?:number; errors?:number; pending?:number; lastChange?:number };
const watch = ref<WatchStatus>({});
const watchActive = ref(false);
const autoScan = reactive({
  watchEnabled: false,
  enabled: false,
  intervalMinutes: 60,
  refreshOpenlist: true,
  sourceIds: [] as string[],
  lastRunAt: 0,
  lastSummary: "",
});
const intervalOptions = [
  { label: "每 15 分钟", value: 15 },
  { label: "每 30 分钟", value: 30 },
  { label: "每 1 小时", value: 60 },
  { label: "每 3 小时", value: 180 },
  { label: "每 6 小时", value: 360 },
  { label: "每 12 小时", value: 720 },
  { label: "每天 (24 小时)", value: 1440 },
];
const autoScanSourceOptions = computed(() =>
  sources.value.filter((s) => s.enabled).map((s) => ({ label: s.name, value: s.id })),
);

const webdavConnOptions = computed(() =>
  webdavConnections.value.map((c) => ({
    label: `${c.name} (${c.url})`,
    value: c.id,
  })),
);

// Directory Editor state
const editorOpen = ref(false);
const testing = ref(false);
const saving = ref(false);
const testResult = ref<{ ok: boolean; msg: string } | null>(null);

const form = reactive({
  id: "",
  name: "",
  kind: "webdav" as "webdav" | "smb" | "local",
  libraryType: "standard" as "standard" | "classical",
  enabled: true,
  rateLimited: true,
  davConnId: "" as string,
  davUseCustom: false,
  davUrl: "",
  davSubpath: "",
  davUser: "",
  davPass: "",
  davDirect302: true,
  smbHost: "",
  smbPort: 445,
  smbShare: "",
  smbSubpath: "",
  smbUser: "",
  smbPass: "",
  localPath: "",
});

const selectedConn = computed(() => webdavConnections.value.find((c) => c.id === form.davConnId) || null);

// WebDAV Connection Editor state
const connEditorOpen = ref(false);
const connFromDirEditor = ref(false);
const connTesting = ref(false);
const connSaving = ref(false);
const testingConnId = ref("");
const connTestResult = ref<{ ok: boolean; msg: string } | null>(null);
const connForm = reactive({
  id: "",
  name: "",
  url: "",
  username: "",
  password: "",
  hasPassword: false,
  direct302: true,
  rateLimited: true,
  notes: "",
});

// Remote Directory Browser state
const browseLoading = ref(false);
const browsePath = ref("/");
const browseParent = ref<string | null>(null);
const browseDirs = ref<Array<{ name: string; path: string }>>([]);
const browseAudioCount = ref(0);
const browseError = ref("");

function formatSourceLocation(s: SourceItem): string {
  const c = s.config || {};
  if (s.kind === "webdav") {
    if (c.connectionName) return `${c.subpath || "/"}  (${c.url || ""})`;
    return `${c.url || ""}${c.subpath || ""}`;
  }
  if (s.kind === "smb") return `smb://${c.host || ""}:${c.port || 445}/${c.share || ""}${c.subpath ? "/" + c.subpath : ""}`;
  return c.path || "";
}

function openInFileManager(sourceId: string) {
  selectedExplorerRoot.value = sourceId;
  activeTab.value = "files";
  fileManagerRef.value?.openSource(sourceId, "");
}

function openSourceById(sourceId: string) {
  const hit = sources.value.find((s) => s.id === sourceId);
  if (hit) openEditor(hit);
}

function jumpEditConn(connId: string) {
  const hit = webdavConnections.value.find((c) => c.id === connId);
  if (hit) openConnEditor(hit, false);
}

function onSelectWebdavConn(cid: string) {
  form.davUseCustom = false;
  const hit = webdavConnections.value.find((c) => c.id === cid);
  if (hit && !form.id) {
    form.rateLimited = Boolean(hit.rateLimited);
  }
  if (cid) {
    void browseTo(form.davSubpath.trim() || "/");
  }
}

function applyBrowsePath(path: string) {
  form.davSubpath = path === "/" ? "" : path;
  if (!form.name.trim() && path !== "/") {
    const seg = path.split("/").filter(Boolean).pop();
    if (seg) form.name = seg;
  }
  message.success(`已选定目录：${path}`);
}

function openEditor(src: SourceItem | null, presetConnId?: string) {
  testResult.value = null;
  form.id = src?.id || "";
  form.name = src?.name || "";
  form.kind = src?.kind || "webdav";
  form.libraryType = src?.libraryType || "standard";
  form.enabled = src ? Boolean(src.enabled) : true;
  form.rateLimited = src ? Boolean(src.rateLimited) : true;
  const c = src?.config || {};
  const defaultConnId = presetConnId || c.connectionId || (!src && webdavConnections.value.length ? webdavConnections.value[0].id : "");
  form.davConnId = defaultConnId;
  form.davUseCustom = Boolean(src && src.kind === "webdav" && !c.connectionId);
  form.davUrl = c.url || "";
  form.davSubpath = c.subpath || "";
  form.davUser = c.username || "";
  form.davPass = "";
  form.davDirect302 = c.direct302 !== false;
  if (!src && defaultConnId) {
    const conn = webdavConnections.value.find((x) => x.id === defaultConnId);
    if (conn) form.rateLimited = Boolean(conn.rateLimited);
  }
  form.smbHost = c.host || "";
  form.smbPort = c.port || 445;
  form.smbShare = c.share || "";
  form.smbSubpath = c.subpath || "";
  form.smbUser = c.username || "";
  form.smbPass = "";
  form.localPath = c.path || "";
  editorOpen.value = true;
  if (form.kind === "webdav" && !form.davUseCustom && form.davConnId) {
    void browseTo(form.davSubpath.trim() || "/");
  }
}

function mountFromConnection(conn: WebDavConnectionItem) {
  openEditor(null, conn.id);
}

function openConnEditor(conn: WebDavConnectionItem | null, fromDirEditor: boolean) {
  connTestResult.value = null;
  connFromDirEditor.value = fromDirEditor;
  connForm.id = conn?.id || "";
  connForm.name = conn?.name || "";
  connForm.url = conn?.url || "http://127.0.0.1:5244/dav";
  connForm.username = conn?.username || "";
  connForm.password = "";
  connForm.hasPassword = Boolean(conn?.hasPassword);
  connForm.direct302 = conn ? Boolean(conn.direct302) : true;
  connForm.rateLimited = conn ? Boolean(conn.rateLimited) : true;
  connForm.notes = conn?.notes || "";
  connEditorOpen.value = true;
}

function buildPayload() {
  let config: Record<string, unknown> = {};
  if (form.kind === "webdav") {
    if (!form.davUseCustom && form.davConnId) {
      config = {
        connectionId: form.davConnId,
        subpath: form.davSubpath.trim(),
      };
    } else {
      config = {
        url: form.davUrl.trim(),
        subpath: form.davSubpath.trim(),
        username: form.davUser.trim(),
        password: form.davPass,
        direct302: form.davDirect302,
      };
    }
  } else if (form.kind === "smb") {
    config = {
      host: form.smbHost.trim(),
      port: form.smbPort || 445,
      share: form.smbShare.trim(),
      subpath: form.smbSubpath.trim(),
      username: form.smbUser.trim(),
      password: form.smbPass,
    };
  } else {
    config = { path: form.localPath.trim() };
  }
  return {
    id: form.id,
    name: form.name.trim(),
    kind: form.kind,
    libraryType: form.libraryType,
    enabled: form.enabled,
    rateLimited: form.rateLimited,
    keepPassword: true,
    config,
  };
}

async function testConnection() {
  testing.value = true;
  testResult.value = null;
  try {
    const p = buildPayload();
    const res = await callControl<{ directories?: number; audioFiles?: number }>("sources", {
      action: "test",
      id: p.id,
      kind: p.kind,
      config: p.config,
    });
    testResult.value = {
      ok: true,
      msg: `连接成功！此目录下发现 ${res.directories || 0} 个子目录、${res.audioFiles || 0} 个音频文件。`,
    };
  } catch (err) {
    testResult.value = {
      ok: false,
      msg: `连接失败：${err instanceof Error ? err.message : "未知错误"}`,
    };
  } finally {
    testing.value = false;
  }
}

async function saveSource() {
  if (form.kind === "webdav" && !form.davUseCustom && !form.davConnId) {
    testResult.value = { ok: false, msg: "请先选择一个 WebDAV 连接，或点击「+ 新建连接」" };
    return;
  }
  saving.value = true;
  try {
    const p = buildPayload();
    const res = await callControl<{ scan?: ScanStatus }>("sources", { action: "save", ...p, scanNow: true });
    editorOpen.value = false;
    message.success("音乐目录已保存并开始后台扫描");
    store.watchScan(res.scan);
    await store.refreshOverview();
    await fileManagerRef.value?.reloadRoots();
  } catch (err) {
    testResult.value = {
      ok: false,
      msg: `保存失败：${err instanceof Error ? err.message : "未知错误"}`,
    };
  } finally {
    saving.value = false;
  }
}

async function testConnForm() {
  connTesting.value = true;
  connTestResult.value = null;
  try {
    const res = await callControl<{ directories?: number; audioFiles?: number }>("sources", {
      action: "webdav-test",
      id: connForm.id,
      url: connForm.url.trim(),
      username: connForm.username.trim(),
      password: connForm.password,
      direct302: connForm.direct302,
      keepPassword: true,
    });
    connTestResult.value = {
      ok: true,
      msg: `WebDAV 连接正常！根目录下共 ${res.directories || 0} 个目录、${res.audioFiles || 0} 个音频文件。`,
    };
  } catch (err) {
    connTestResult.value = {
      ok: false,
      msg: `连接失败：${err instanceof Error ? err.message : "未知错误"}`,
    };
  } finally {
    connTesting.value = false;
  }
}

async function quickTestConn(c: WebDavConnectionItem) {
  testingConnId.value = c.id;
  try {
    const res = await callControl<{ directories?: number; audioFiles?: number }>("sources", {
      action: "webdav-test",
      id: c.id,
    });
    message.success(`「${c.name}」连接正常（根目录 ${res.directories || 0} 个文件夹）`);
  } catch (err) {
    message.error(`「${c.name}」连接失败：${err instanceof Error ? err.message : "未知错误"}`);
  } finally {
    testingConnId.value = "";
  }
}

async function saveConnForm() {
  connSaving.value = true;
  connTestResult.value = null;
  try {
    const res = await callControl<{ id?: string }>("sources", {
      action: "webdav-save",
      id: connForm.id,
      name: connForm.name.trim(),
      url: connForm.url.trim(),
      username: connForm.username.trim(),
      password: connForm.password,
      direct302: connForm.direct302,
      rateLimited: connForm.rateLimited,
      notes: connForm.notes.trim(),
      keepPassword: true,
    });
    connEditorOpen.value = false;
    message.success("WebDAV 连接已保存");
    await store.refreshOverview();
    if (connFromDirEditor.value && res.id) {
      form.davConnId = res.id;
      form.davUseCustom = false;
      form.rateLimited = connForm.rateLimited;
      void browseTo("/");
    }
  } catch (err) {
    connTestResult.value = {
      ok: false,
      msg: `保存失败：${err instanceof Error ? err.message : "未知错误"}`,
    };
  } finally {
    connSaving.value = false;
  }
}

function confirmDeleteConn(c: WebDavConnectionItem) {
  dialog.warning({
    title: `删除 WebDAV 连接「${c.name}」`,
    content: "确认删除此 WebDAV 服务器连接配置吗？",
    positiveText: "确认删除",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        await callControl("sources", { action: "webdav-delete", id: c.id });
        message.success(`已删除连接「${c.name}」`);
        await store.refreshOverview();
      } catch (err) {
        message.error(err instanceof Error ? err.message : "删除失败");
      }
    },
  });
}

async function browseTo(path: string) {
  browseLoading.value = true;
  browseError.value = "";
  try {
    const payload: Record<string, unknown> = { action: "webdav-browse", path };
    if (!form.davUseCustom && form.davConnId) {
      payload.id = form.davConnId;
    } else {
      payload.url = form.davUrl.trim();
      payload.username = form.davUser.trim();
      payload.password = form.davPass;
    }
    const res = await callControl<{
      path: string;
      parent: string | null;
      dirs: Array<{ name: string; path: string }>;
      audioCount: number;
    }>("sources", payload);
    browsePath.value = res.path || "/";
    browseParent.value = res.parent ?? null;
    browseDirs.value = res.dirs || [];
    browseAudioCount.value = res.audioCount || 0;
  } catch (err) {
    browseError.value = err instanceof Error ? err.message : "读取目录失败";
    if (path !== "/") {
      browsePath.value = "/";
      browseParent.value = null;
    }
  } finally {
    browseLoading.value = false;
  }
}

async function toggleSourceEnabled(s: SourceItem) {
  const nextEnabled = !s.enabled;
  togglingId.value = s.id;
  try {
    await callControl("sources", { action: "set-enabled", id: s.id, enabled: nextEnabled });
    message.success(nextEnabled ? `已启用目录「${s.name}」` : `已禁用目录「${s.name}」（配置与索引已保留）`);
    await store.refreshOverview();
    await fileManagerRef.value?.reloadRoots();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "切换状态失败");
  } finally {
    togglingId.value = "";
  }
}

async function scanSource(id: string) {
  try {
    const res = await callControl<{ scan?: ScanStatus } & ScanStatus>("sources", { action: "scan", id });
    store.watchScan(res.scan || res);
    message.success(id ? "已开始扫描指定音乐目录" : "已开始扫描全部音源");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "启动扫描失败");
  }
}

function confirmDelete(s: SourceItem) {
  dialog.warning({
    title: `删除音乐目录「${s.name}」`,
    content: "这会从曲库索引中移除该目录下的曲目记录，但不会删除网盘或磁盘上的原始文件（所引用的 WebDAV 连接会保留）。",
    positiveText: "确认删除",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        await callControl("sources", { action: "delete", id: s.id });
        message.success(`已删除目录「${s.name}」`);
        await store.refreshOverview();
        await fileManagerRef.value?.reloadRoots();
      } catch (err) {
        message.error(err instanceof Error ? err.message : "删除失败");
      }
    },
  });
}

async function loadAutoScan(statusOnly = false) {
  try {
    const res = await callAdmin<{
      enabled: boolean;
      intervalMinutes: number;
      refreshOpenlist: boolean;
      sourceIds: string[];
      lastRunAt: number;
      lastSummary: string;
      watchEnabled?: boolean;
      watchStatus?: WatchStatus;
    }>("auto-scan-get");
    watch.value = res.watchStatus || {};
    watchActive.value = !!res.watchEnabled;
    if (statusOnly) return;
    autoScan.watchEnabled = watchActive.value;
    autoScan.enabled = !!res.enabled;
    autoScan.intervalMinutes = res.intervalMinutes || 60;
    autoScan.refreshOpenlist = res.refreshOpenlist !== false;
    autoScan.sourceIds = Array.isArray(res.sourceIds) ? res.sourceIds : [];
    autoScan.lastRunAt = res.lastRunAt || 0;
    autoScan.lastSummary = res.lastSummary || "";
  } catch (_) {}
}

async function saveAutoScan() {
  autoScanSaving.value = true;
  try {
    await callAdmin("auto-scan-save", {
      enabled: autoScan.enabled,
      watchEnabled: autoScan.watchEnabled,
      intervalMinutes: autoScan.intervalMinutes,
      refreshOpenlist: autoScan.refreshOpenlist,
      sourceIds: autoScan.sourceIds,
    });
    message.success("已保存监测与巡检设置");
    await loadAutoScan();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存定时扫描配置失败");
  } finally {
    autoScanSaving.value = false;
  }
}

async function runAutoScanNow() {
  autoScanRunning.value = true;
  try {
    const res = await callAdmin<{ message?: string }>("auto-scan-run-now", {
      refreshOpenlist: autoScan.refreshOpenlist,
      sourceIds: autoScan.sourceIds,
    });
    message.success(res.message || "已启动自动巡检任务");
    setTimeout(() => loadAutoScan(), 3000);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "触发自动巡检失败");
  } finally {
    autoScanRunning.value = false;
  }
}

async function refreshOpenlistAndScan(s: SourceItem) {
  refreshingOpenlistId.value = s.id;
  try {
    const res = await callAdmin<{ message?: string }>("source-refresh-openlist", { sourceId: s.id });
    message.success(res.message || `已开始刷新「${s.name}」OpenList 缓存并增量扫描`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "刷新缓存扫描失败");
  } finally {
    refreshingOpenlistId.value = "";
  }
}

let watchTimer: number;
onMounted(async () => {
  watchTimer = window.setInterval(() => {
    if (!document.hidden && watchActive.value) void loadAutoScan(true);
  }, 15000);
  await Promise.all([store.refreshOverview(), loadAutoScan()]);
});
onUnmounted(() => window.clearInterval(watchTimer));
</script>

<style scoped>
.watch-panel { padding: 12px 14px; margin-bottom: 14px; background: rgba(46, 164, 139, .07); border-radius: 10px; }
.watch-panel p { margin: 8px 0; opacity: .78; font-size: 13px; line-height: 1.65; }
.watch-panel div { font-size: 13px; }
.sources-tabs :deep(.n-tabs-nav) {
  margin-bottom: 14px;
}
.source-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.source-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 14px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
  transition: opacity 0.15s ease;
}
.source-row.disabled {
  opacity: 0.62;
  border-style: dashed;
}
.source-info {
  min-width: 240px;
  flex: 1;
}
.source-path {
  font-size: 12px;
  opacity: 0.68;
  margin-top: 5px;
  word-break: break-all;
}
.browse-list {
  max-height: 320px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.browse-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.08);
  cursor: pointer;
  font-size: 13px;
}
.browse-item:hover {
  background: rgba(212, 163, 89, 0.18);
}
</style>
