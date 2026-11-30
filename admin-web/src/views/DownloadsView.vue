<template>
  <div>
    <div class="page-header">
      <div>
        <h2>下载任务中心</h2>
        <p>管理无损音频落盘策略与下载队列，支持实时查看下载百分比、速率与进度，并可按专辑分组或检索入库。</p>
      </div>
      <n-space>
        <n-button
          size="small"
          :type="isPaused ? 'success' : 'warning'"
          :secondary="!isPaused"
          :loading="togglingPause"
          @click="togglePause"
        >
          {{ isPaused ? "▶ 继续下载" : "⏸ 暂停下载" }}
        </n-button>
        <n-switch v-model:value="autoRefresh">
          <template #checked>自动刷新</template>
          <template #unchecked>手动刷新</template>
        </n-switch>
        <n-button v-if="counts.failed > 0" size="small" type="error" secondary @click="retryAllFailed">
          重试全部失败 ({{ counts.failed }})
        </n-button>
        <n-button size="small" secondary @click="clearDone">清理已结束</n-button>
        <n-button size="small" quaternary :loading="manualLoading" @click="loadDownloads(false)">立即刷新</n-button>
      </n-space>
    </div>

    <!-- Storage Routing Settings -->
    <n-card title="落盘目录与防封策略" size="small" style="margin-bottom: 16px">
      <template #header-extra>
        <n-tag
          :type="isPaused ? 'warning' : runningJobs.length > 0 ? 'info' : counts.active > 0 ? 'warning' : 'default'"
          size="small"
          round
          :bordered="false"
        >
          <template v-if="isPaused">
            ⏸ 队列已暂停（剩余 {{ counts.active }} 项）
          </template>
          <template v-else-if="runningJobs.length > 0">
            正在下载 {{ runningJobs.length }} 首{{ totalSpeedBps > 0 ? ` · ${fmtSpeed(totalSpeedBps)}` : "" }}（待完成 {{ counts.active }}）
          </template>
          <template v-else-if="counts.active > 0">
            排队中 {{ counts.active }} 项{{ qobuzCooldownSec > 0 ? ` · ${qobuzCooldownSec}s 后拉取` : "" }}
          </template>
          <template v-else>队列空闲</template>
        </n-tag>
      </template>
      <n-grid :cols="4" :x-gap="12" :y-gap="12" responsive="screen" item-responsive>
        <n-gi span="4 m:2 l:1">
          <div class="field-lbl">默认下载存储源</div>
          <n-select
            v-model:value="dlSettings.targetSourceId"
            :options="targetSourceOptions"
            size="small"
            placeholder="选择存储源"
            @update:value="saveSettings"
          />
        </n-gi>
        <n-gi span="4 m:2 l:1">
          <div class="field-lbl">Qobuz 防封护航策略</div>
          <n-select
            v-model:value="dlSettings.qobuzSafeMode"
            size="small"
            :options="[
              { label: '🛡️ 均衡保号 (90首/h)', value: 'balanced' },
              { label: '🔒 严格保号 (45首/h)', value: 'strict' },
              { label: '⚡ 极速模式 (小批量)', value: 'fast' },
            ]"
            @update:value="saveSettings"
          />
        </n-gi>
        <n-gi span="4 m:2 l:1">
          <div class="field-lbl">最大并发数</div>
          <n-select
            v-model:value="parallel"
            size="small"
            :options="[
              { label: '1 并发', value: 1 },
              { label: '2 并发', value: 2 },
              { label: '3 并发', value: 3 },
              { label: '4 并发', value: 4 },
            ]"
            @update:value="updateParallel"
          />
        </n-gi>
        <n-gi span="4 m:2 l:1" style="display: flex; align-items: flex-end; padding-bottom: 4px">
          <n-checkbox v-model:checked="dlSettings.autoRouteClassical" @update:checked="saveSettings">
            古典专辑自动分流至古典馆
          </n-checkbox>
        </n-gi>
      </n-grid>
    </n-card>

    <!-- Cloud Search & Quick Enqueue -->
    <n-card title="快速检索云端无损唱片并入库" size="small" style="margin-bottom: 16px">
      <n-space wrap align="center">
        <n-select
          v-model:value="searchPlat"
          size="small"
          style="width: 120px"
          :options="[
            { label: 'Qobuz', value: 'qobuz' },
            { label: 'TIDAL', value: 'tidal' },
            { label: '网易云', value: 'netease' },
          ]"
        />
        <n-select
          v-model:value="searchKind"
          size="small"
          style="width: 100px"
          :options="[
            { label: '专辑', value: 'ALBUM' },
            { label: '单曲', value: 'TRACK' },
            { label: '歌单', value: 'PLAYLIST' },
          ]"
        />
        <n-input
          v-model:value="searchQuery"
          size="small"
          clearable
          placeholder="输入专辑、艺人或曲目名称…"
          style="width: 280px"
          @keyup.enter="runCloudSearch"
        />
        <n-button size="small" type="primary" :loading="searching" @click="runCloudSearch">检索</n-button>
        <n-button v-if="searchResults.length" size="small" quaternary @click="searchResults = []">收起结果</n-button>
      </n-space>

      <div v-if="searchResults.length" class="search-grid">
        <div v-for="item in searchResults" :key="String(item.id)" class="search-item">
          <div style="min-width: 0; flex: 1">
            <div style="font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
              {{ item.title || item.name }}
            </div>
            <div style="font-size: 12px; opacity: 0.65; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
              {{ item.artist || "" }}{{ item.album && searchKind === "TRACK" ? " · " + item.album : "" }}
              {{ item.tracks ? ` · ${item.tracks} 首` : "" }}
            </div>
          </div>
          <n-space :size="6">
            <n-button v-if="searchKind !== 'TRACK'" size="tiny" secondary @click="inspectCollection(item)">
              曲目
            </n-button>
            <n-button size="tiny" type="primary" @click="enqueueItem(item)">
              {{ searchKind === "TRACK" ? "下载" : "整张下载" }}
            </n-button>
          </n-space>
        </div>
      </div>
    </n-card>

    <!-- New Release Radar -->
    <n-card title="📡 新碟雷达（常听艺人 / 关注厂牌最新 Hi-Res）" size="small" style="margin-bottom: 16px">
      <template #header-extra>
        <n-space align="center" :size="8">
          <span v-if="radar.scannedAt" style="font-size: 12px; opacity: 0.65">
            上次扫描：{{ fmtTimeAgo(radar.scannedAt) }}
          </span>
          <n-select
            v-model:value="radar.autoScanHours"
            size="tiny"
            style="width: 118px"
            :options="[
              { label: '每日自动扫描', value: 24 },
              { label: '每 3 天扫描', value: 72 },
              { label: '关闭定时', value: 0 },
            ]"
            @update:value="saveRadarWatchlist"
          />
          <n-button size="tiny" type="primary" :loading="radar.scanning" @click="scanRadarNow">
            立即扫描新碟
          </n-button>
        </n-space>
      </template>

      <n-space align="center" wrap :size="6" style="margin-bottom: 10px">
        <span style="font-size: 12px; opacity: 0.7">自定义关注：</span>
        <n-tag
          v-for="name in radar.watchlist"
          :key="name"
          size="small"
          type="info"
          closable
          :bordered="false"
          @close="removeRadarArtist(name)"
        >
          {{ name }}
        </n-tag>
        <n-input
          v-model:value="radarInput"
          size="tiny"
          placeholder="添加艺人/作曲家/厂牌…"
          style="width: 180px"
          @keyup.enter="addRadarArtist"
        />
        <n-button size="tiny" secondary @click="addRadarArtist">添加</n-button>
        <span v-if="radar.autoArtists.length" style="font-size: 11.5px; opacity: 0.58; margin-left: 6px">
          自动追踪常听：{{ radar.autoArtists.slice(0, 5).join("、") }}
        </span>
      </n-space>

      <div v-if="radar.items.length" class="search-grid">
        <div v-for="alb in radar.items.slice(0, radarShowAll ? 60 : 8)" :key="`${alb.source}:${alb.id}`" class="search-item">
          <div style="min-width: 0; flex: 1">
            <div style="font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
              {{ alb.title }}
            </div>
            <div style="font-size: 12px; opacity: 0.68; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
              <n-tag size="tiny" :bordered="false" :type="alb.source === 'qobuz' ? 'info' : 'warning'" style="margin-right: 4px">
                {{ alb.source.toUpperCase() }}
              </n-tag>
              {{ alb.artist }}{{ alb.year ? ` · ${alb.year}` : "" }}{{ alb.tracks ? ` · ${alb.tracks} 首` : "" }}
            </div>
          </div>
          <n-space :size="6">
            <n-button size="tiny" secondary @click="inspectRadarAlbum(alb)">曲目</n-button>
            <n-button size="tiny" type="primary" @click="enqueueRadarAlbum(alb)">整张下载</n-button>
          </n-space>
        </div>
      </div>
      <div v-if="radar.items.length > 8" style="margin-top: 8px; text-align: center">
        <n-button text size="tiny" type="primary" @click="radarShowAll = !radarShowAll">
          {{ radarShowAll ? "收起新碟列表" : `展开全部 ${radar.items.length} 张发现的新碟 →` }}
        </n-button>
      </div>
      <div v-else-if="!radar.items.length" style="font-size: 12.5px; opacity: 0.62; padding: 6px 0">
        {{ radar.scanning ? "正在向 Qobuz / TIDAL 检索库外最新发行专辑…" : "暂未发现库外新碟，可添加关注艺人或点击「立即扫描新碟」。" }}
      </div>
    </n-card>

    <!-- Local Cache → Cloud Drive Archive & Off-Peak Scheduler (#1) -->
    <n-card title="📦 本地缓存一键归档 → 网盘（无感迁移索引 · 夜间错峰上传）" size="small" style="margin-bottom: 14px">
      <template #header-extra>
        <n-space size="small" align="center">
          <n-tag v-if="archiveJob.running" size="small" type="info" round :bordered="false">
            上传归档中 {{ archiveJob.completedTracks }}/{{ archiveJob.totalTracks }}
            {{ archiveJob.speedBps > 0 ? ` · ${fmtSpeed(archiveJob.speedBps)}` : "" }}
          </n-tag>
          <n-tag v-else-if="archiveCfg.enabled" size="small" type="success" round :bordered="false">
            夜间自动归档 {{ archiveCfg.startHour }}:00–{{ archiveCfg.endHour }}:00
          </n-tag>
          <n-button size="tiny" secondary :loading="archiveLoading" @click="loadArchiveStatus()">刷新待归档</n-button>
        </n-space>
      </template>

      <n-grid :cols="4" :x-gap="12" :y-gap="10" responsive="screen" item-responsive style="margin-bottom: 12px">
        <n-gi span="4 m:1">
          <div class="field-lbl">来源本地缓存源</div>
          <n-select
            v-model:value="archiveSourceId"
            size="small"
            :options="archiveLocalOptions"
            placeholder="选择本地目录源"
            @update:value="(v: string) => loadArchiveStatus(v)"
          />
        </n-gi>
        <n-gi span="4 m:1">
          <div class="field-lbl">目标网盘 / CloudDrive 源</div>
          <n-select
            v-model:value="archiveTargetId"
            size="small"
            :options="archiveTargetOptions"
            placeholder="选择目标网盘源"
          />
        </n-gi>
        <n-gi span="2 m:1">
          <div class="field-lbl">上传限速 (MB/s · 0=不限)</div>
          <n-input-number v-model:value="archiveMaxMbps" size="small" :min="0" :max="200" :step="1" style="width: 100%" />
        </n-gi>
        <n-gi span="2 m:1">
          <div class="field-lbl">校验成功后自动清理本地副本</div>
          <n-space align="center" style="height: 28px">
            <n-switch v-model:value="archiveDeleteLocal" size="small" />
            <span style="font-size: 12px; opacity: 0.72">{{ archiveDeleteLocal ? "校验无误后删除本地" : "保留本地副本" }}</span>
          </n-space>
        </n-gi>
      </n-grid>

      <!-- Active Archive Transfer Progress -->
      <div v-if="archiveJob.running" class="active-monitor" style="margin-bottom: 12px">
        <div class="active-monitor-head">
          <n-space align="center" :size="8">
            <span class="pulse-dot" />
            <strong>正在归档：{{ archiveJob.currentFile || "准备中…" }}</strong>
            <span style="font-size: 12px; opacity: 0.7">
              {{ archiveJob.completedTracks }}/{{ archiveJob.totalTracks }} 首
              {{ archiveJob.failedTracks ? ` · 失败 ${archiveJob.failedTracks}` : "" }}
            </span>
          </n-space>
          <n-space align="center" :size="8">
            <n-tag v-if="archiveJob.speedBps > 0" size="small" type="info" round :bordered="false">
              {{ fmtSpeed(archiveJob.speedBps) }}
            </n-tag>
            <span class="mono" style="font-size: 12px">
              {{ fmtBytes(archiveJob.sentBytes) }} / {{ fmtBytes(archiveJob.totalBytes) }}
            </span>
            <n-button size="tiny" type="error" secondary @click="cancelArchiveNow">取消归档</n-button>
          </n-space>
        </div>
        <n-progress
          type="line"
          :percentage="archiveJob.totalBytes > 0 ? Math.min(100, Math.round((archiveJob.sentBytes / archiveJob.totalBytes) * 100)) : 0"
          :processing="true"
          status="info"
        />
      </div>

      <!-- Pending Local Albums -->
      <div v-if="archiveAlbums.length">
        <n-space justify="space-between" align="center" style="margin-bottom: 8px" wrap>
          <n-space align="center" :size="8">
            <n-checkbox
              :checked="archiveSelectedFolders.length === archiveAlbums.length && archiveAlbums.length > 0"
              :indeterminate="archiveSelectedFolders.length > 0 && archiveSelectedFolders.length < archiveAlbums.length"
              @update:checked="toggleSelectAllArchiveAlbums"
            >
              全选待归档专辑 ({{ archiveAlbums.length }} 张)
            </n-checkbox>
            <span v-if="archiveSelectedFolders.length" style="font-size: 12px; opacity: 0.7">
              已选 {{ archiveSelectedFolders.length }} 张 · {{ fmtBytes(archiveSelectedBytes) }}
            </span>
          </n-space>
          <n-space :size="8">
            <n-button
              size="small"
              type="primary"
              :disabled="archiveJob.running || !archiveSourceId || !archiveTargetId || archiveSelectedFolders.length === 0"
              @click="startArchiveSelected"
            >
              一键归档选中专辑 ({{ archiveSelectedFolders.length }})
            </n-button>
          </n-space>
        </n-space>

        <div class="archive-album-list">
          <div v-for="alb in archiveAlbums.slice(0, archiveShowAll ? 120 : 6)" :key="alb.key" class="archive-album-row">
            <n-checkbox
              :checked="archiveSelectedFolders.includes(alb.key)"
              @update:checked="(v: boolean) => toggleArchiveAlbum(alb.key, v)"
            />
            <div style="min-width: 0; flex: 1">
              <div style="font-weight: 600; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                {{ alb.album }}
              </div>
              <div style="font-size: 11.5px; opacity: 0.65; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                {{ alb.artist || "本地目录" }} · {{ alb.trackCount }} 首 · {{ fmtBytes(alb.totalBytes) }} · <span class="mono">{{ alb.folder }}</span>
              </div>
            </div>
            <n-button
              size="tiny"
              secondary
              :disabled="archiveJob.running || !archiveTargetId"
              @click="startArchiveSingle(alb.key, alb.album)"
            >
              单独归档
            </n-button>
          </div>
        </div>
        <div v-if="archiveAlbums.length > 6" style="margin-top: 6px; text-align: center">
          <n-button text size="tiny" type="primary" @click="archiveShowAll = !archiveShowAll">
            {{ archiveShowAll ? "收起待归档列表" : `展开全部 ${archiveAlbums.length} 张本地专辑 →` }}
          </n-button>
        </div>
      </div>
      <div v-else style="font-size: 12.5px; opacity: 0.62; padding: 4px 0 8px">
        当前所选本地缓存源暂无待归档专辑（把下载落到本地目录源后即可在此一键归档至网盘，保留收藏与播放记录）。
      </div>

      <!-- Off-peak schedule footer -->
      <div class="archive-sched-bar">
        <n-space align="center" wrap :size="10">
          <n-switch v-model:value="archiveCfg.enabled" size="small" />
          <span style="font-size: 12.5px; font-weight: 500">夜间错峰自动归档</span>
          <span style="font-size: 12px; opacity: 0.7">时段</span>
          <n-input-number v-model:value="archiveCfg.startHour" size="tiny" :min="0" :max="23" style="width: 78px" />
          <span style="font-size: 12px; opacity: 0.7">时 至</span>
          <n-input-number v-model:value="archiveCfg.endHour" size="tiny" :min="0" :max="23" style="width: 78px" />
          <span style="font-size: 12px; opacity: 0.7">时</span>
          <n-button size="tiny" type="primary" secondary @click="saveArchiveSchedule">保存错峰策略</n-button>
        </n-space>
      </div>
    </n-card>

    <!-- Queue Dashboard -->
    <n-card size="small">
      <div class="queue-toolbar">
        <n-radio-group v-model:value="filter" size="small">
          <n-radio-button value="all">全部 ({{ counts.all }})</n-radio-button>
          <n-radio-button value="active">进行中 ({{ counts.active }})</n-radio-button>
          <n-radio-button value="failed">失败 ({{ counts.failed }})</n-radio-button>
          <n-radio-button value="complete">已完成 ({{ counts.complete }})</n-radio-button>
        </n-radio-group>

        <n-space align="center">
          <n-radio-group v-model:value="viewMode" size="small">
            <n-radio-button value="grouped">按专辑分组</n-radio-button>
            <n-radio-button value="flat">平铺表格</n-radio-button>
          </n-radio-group>
        </n-space>
      </div>

      <div style="margin: 12px 0">
        <n-progress
          type="line"
          :percentage="overallPercent"
          :indicator-placement="'inside'"
          :processing="counts.active > 0"
          color="#e5b869"
        >
          {{ counts.complete }} / {{ counts.all }} 完成 ({{ overallPercent }}%)
          {{ totalSpeedBps > 0 ? ` · ${fmtSpeed(totalSpeedBps)}` : "" }}
        </n-progress>
      </div>

      <!-- Paused Queue Banner -->
      <div v-if="isPaused" class="paused-banner">
        <n-space align="center" justify="space-between" style="width: 100%">
          <span>
            ⏸ <strong>下载队列已暂停</strong>（剩余 {{ counts.active }} 项）— 现在可随时切换上方「默认下载存储源」，所有排队任务会自动改向新目录。
          </span>
          <n-button size="tiny" type="success" :loading="togglingPause" @click="togglePause">▶ 继续下载</n-button>
        </n-space>
      </div>

      <!-- Live Active Transfer Monitor -->
      <div v-if="!isPaused && (runningJobs.length > 0 || (counts.active > 0 && qobuzCooldownSec > 0))" class="active-monitor">
        <div class="active-monitor-head">
          <n-space align="center" :size="8">
            <span class="pulse-dot" :class="{ cooldown: runningJobs.length === 0 }" />
            <strong v-if="runningJobs.length > 0">
              正在下载 {{ runningJobs.length }} 首
            </strong>
            <strong v-else>
              🛡️ {{ qobuzCooldownReason || "Qobuz 防封间隔" }} · {{ qobuzCooldownSec }} 秒后自动拉取下一首
            </strong>
          </n-space>
          <n-space align="center" :size="8">
            <n-tag v-if="totalSpeedBps > 0" size="small" type="info" round :bordered="false">
              总速率 {{ fmtSpeed(totalSpeedBps) }}
            </n-tag>
            <span v-if="queuedCount > 0" style="font-size: 12px; opacity: 0.68">
              另有 {{ queuedCount }} 首排队中
            </span>
          </n-space>
        </div>

        <div v-if="runningJobs.length > 0" class="active-job-list">
          <div v-for="job in runningJobs" :key="job.id" class="active-job-card">
            <div class="active-job-top">
              <div class="active-job-title">
                <n-tag size="tiny" type="info" :bordered="false">{{ stageLabel(job) }}</n-tag>
                <strong>{{ job.title || `曲目 ${job.track}` }}</strong>
                <span class="active-job-sub">{{ job.artist }}{{ job.album ? ` · ${job.album}` : "" }}</span>
                <n-tag size="tiny" :bordered="false">{{ job.source }}</n-tag>
              </div>
              <div class="active-job-metrics">
                <span class="metric-pct">{{ jobPercent(job) }}%</span>
                <span v-if="jobSpeedBps(job) > 0" class="metric-speed">{{ fmtSpeed(jobSpeedBps(job)) }}</span>
                <span class="metric-bytes">{{ jobBytesText(job) }}</span>
                <span v-if="jobEtaText(job)" class="metric-eta">剩余 {{ jobEtaText(job) }}</span>
              </div>
            </div>
            <n-progress
              type="line"
              :percentage="jobBarPercent(job)"
              :show-indicator="false"
              :processing="true"
              :height="6"
              color="#3b82f6"
            />
            <div class="active-job-foot">
              <span>
                {{ job.resolution || (job.state === "preparing" ? "正在解析无损流地址…" : job.quality || "无损音频") }}
                {{ job.targetLabel ? ` · 落盘 → ${job.targetLabel}` : "" }}
              </span>
              <n-button size="tiny" quaternary type="warning" @click="runJobAction('cancel', [job.id])">取消</n-button>
            </div>
          </div>
        </div>
      </div>

      <!-- Batch Bar for Flat View -->
      <div v-if="viewMode === 'flat' && checkedJobIds.length > 0" class="batch-bar">
        <n-space align="center" justify="space-between" style="width: 100%">
          <span>已选 <strong>{{ checkedJobIds.length }}</strong> 项</span>
          <n-space :size="6">
            <n-button size="tiny" secondary @click="runBatch('prioritize')">置顶优先</n-button>
            <n-button size="tiny" secondary type="info" @click="runBatch('retry')">重试</n-button>
            <n-button size="tiny" secondary type="warning" @click="runBatch('cancel')">取消</n-button>
            <n-button size="tiny" secondary type="error" @click="runBatch('remove')">移除</n-button>
            <n-button size="tiny" quaternary @click="checkedJobIds = []">取消选择</n-button>
          </n-space>
        </n-space>
      </div>

      <n-empty v-if="!filteredJobs.length" description="当前筛选条件下暂无下载任务" style="padding: 30px 0" />

      <!-- Grouped View -->
      <n-collapse v-else-if="viewMode === 'grouped'" v-model:expanded-names="expandedKeys">
        <n-collapse-item v-for="grp in groupedJobs" :key="grp.key" :name="grp.key">
          <template #header>
            <n-space align="center" :size="8" wrap>
              <strong>{{ grp.title }}</strong>
              <span style="opacity: 0.65; font-size: 12.5px">{{ grp.artist }}</span>
              <n-tag size="tiny" :bordered="false">{{ grp.source }}</n-tag>
              <n-tag v-if="grp.runningJob" size="tiny" type="info" :bordered="false">
                ⬇ {{ groupLiveSummary(grp.runningJob, grp.speedBps) }}
              </n-tag>
              <n-tag
                size="tiny"
                :bordered="false"
                :type="grp.failed > 0 ? 'error' : grp.running > 0 ? 'info' : grp.active > 0 ? 'warning' : 'success'"
              >
                {{ grp.done }}/{{ grp.jobs.length }} 完成{{ grp.failed ? ` · ${grp.failed} 失败` : "" }}
              </n-tag>
            </n-space>
          </template>
          <template #header-extra>
            <n-space :size="6" @click.stop>
              <n-button v-if="grp.queuedIds.length" size="tiny" secondary @click="runJobAction('prioritize', grp.queuedIds)">
                整张置顶
              </n-button>
              <n-button v-if="grp.failedIds.length" size="tiny" secondary type="error" @click="runJobAction('retry', grp.failedIds)">
                重试失败
              </n-button>
              <n-button v-if="grp.activeIds.length" size="tiny" secondary type="warning" @click="runJobAction('cancel', grp.activeIds)">
                取消剩余
              </n-button>
            </n-space>
          </template>

          <n-data-table :columns="compactJobColumns" :data="grp.jobs" size="small" :bordered="false" :pagination="false" />
        </n-collapse-item>
      </n-collapse>

      <!-- Flat View -->
      <n-data-table
        v-else
        :columns="flatJobColumns"
        :data="sortedFlatJobs"
        :row-key="(r: DownloadJob) => r.id"
        v-model:checked-row-keys="checkedJobIds"
        :pagination="{ pageSize: 30 }"
        size="small"
        :scroll-x="960"
      />
    </n-card>

    <!-- Album Tracklist Inspect Drawer -->
    <n-drawer v-model:show="colDrawerOpen" :width="520" placement="right">
      <n-drawer-content :title="colTitle" closable>
        <n-spin :show="colLoading">
          <n-space justify="space-between" style="margin-bottom: 12px">
            <span style="opacity: 0.7">共 {{ colTracks.length }} 首曲目</span>
            <n-button type="primary" size="small" @click="enqueueColWhole">整张专辑加入下载队列</n-button>
          </n-space>
          <n-list bordered hoverable>
            <n-list-item v-for="(t, i) in colTracks" :key="String(t.id)">
              <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px">
                <div style="min-width: 0; flex: 1">
                  <strong>{{ i + 1 }}. {{ t.title }}</strong>
                  <div style="font-size: 12px; opacity: 0.65">{{ t.artist }} · {{ fmtTrackTime(t.duration) }}</div>
                </div>
                <n-button size="tiny" secondary type="primary" @click="enqueueSingleFromCol(t)">下载</n-button>
              </div>
            </n-list-item>
          </n-list>
        </n-spin>
      </n-drawer-content>
    </n-drawer>

    <!-- Single Job Detail Modal -->
    <n-modal v-model:show="infoModalOpen" preset="card" title="下载任务详情" style="width: 560px; max-width: 94vw">
      <n-descriptions v-if="jobDetail" bordered :column="1" label-placement="left" size="small">
        <n-descriptions-item label="任务 ID"><span class="mono">{{ jobDetail.id }}</span></n-descriptions-item>
        <n-descriptions-item label="曲目 / 专辑">{{ jobDetail.name }} · {{ jobDetail.album }}</n-descriptions-item>
        <n-descriptions-item label="来源平台">{{ jobDetail.source }}</n-descriptions-item>
        <n-descriptions-item label="落盘路径"><span class="mono" style="word-break: break-all">{{ jobDetail.path }}</span></n-descriptions-item>
        <n-descriptions-item label="目标存储">{{ jobDetail.folder || "-" }}</n-descriptions-item>
        <n-descriptions-item label="规格 / 体积">{{ jobDetail.resolution || "-" }} · {{ fmtBytes(jobDetail.size) }}</n-descriptions-item>
        <n-descriptions-item label="尝试次数">{{ jobDetail.attempts }}</n-descriptions-item>
        <n-descriptions-item v-if="jobDetail.error" label="错误信息">
          <span style="color: #ef4444">{{ jobDetail.error }}</span>
        </n-descriptions-item>
      </n-descriptions>
    </n-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, reactive, ref, watch, type VNode } from "vue";
import { useRoute } from "vue-router";
import {
  NButton,
  NCard,
  NCheckbox,
  NCollapse,
  NCollapseItem,
  NDataTable,
  NDescriptions,
  NDescriptionsItem,
  NDrawer,
  NDrawerContent,
  NEmpty,
  NGi,
  NGrid,
  NInput,
  NInputNumber,
  NList,
  NListItem,
  NModal,
  NProgress,
  NRadioButton,
  NRadioGroup,
  NSelect,
  NSpace,
  NSpin,
  NSwitch,
  NTag,
  useMessage,
  type DataTableColumns,
  type DataTableRowKey,
} from "naive-ui";
import { callAdmin, callControl } from "../api/client";
import { useAdminStore } from "../stores/admin";
import type { DownloadJob, DownloadListResponse } from "../types/api";
import { fmtBytes, fmtEta, fmtSpeed, fmtTimeAgo, fmtTrackTime } from "../utils/format";

const store = useAdminStore();
const route = useRoute();
const message = useMessage();

const manualLoading = ref(false);
const togglingPause = ref(false);
const autoRefresh = ref(true);
const filter = ref<"all" | "active" | "failed" | "complete">("all");
const viewMode = ref<"grouped" | "flat">("grouped");
const checkedJobIds = ref<DataTableRowKey[]>([]);
const expandedKeys = ref<string[]>([]);
const autoExpandedOnce = new Set<string>();

const dlData = ref<DownloadListResponse | null>(null);
const parallel = ref(2);
const dlSettings = reactive({
  targetSourceId: "",
  qobuzSafeMode: "balanced" as "balanced" | "strict" | "fast",
  autoRouteClassical: true,
});

// Client-side EMA speed tracker (fallback when server speedBps is 0 or older backend)
const clientSpeedMap = reactive<Record<string, { bytes: number; at: number; bps: number }>>({});

// Cloud Search
interface CloudResultItem {
  id: string | number;
  title?: string;
  name?: string;
  artist?: string;
  album?: string;
  tracks?: number;
  duration?: number;
}
const searchPlat = ref<"qobuz" | "tidal" | "netease">("qobuz");
const searchKind = ref<"ALBUM" | "TRACK" | "PLAYLIST">("ALBUM");
const searchQuery = ref("");
const searching = ref(false);
const searchResults = ref<CloudResultItem[]>([]);

// New Release Radar
interface RadarAlbumItem {
  id: string;
  source: "qobuz" | "tidal";
  title: string;
  artist: string;
  year?: string;
  tracks?: number;
  cover?: string;
  matchedArtist?: string;
}
const radarInput = ref("");
const radarShowAll = ref(false);
const radar = reactive({
  items: [] as RadarAlbumItem[],
  watchlist: [] as string[],
  autoArtists: [] as string[],
  autoScanHours: 24,
  scannedAt: 0,
  scanning: false,
});

// Collection Drawer
const colDrawerOpen = ref(false);
const colLoading = ref(false);
const colTitle = ref("");
const colCurrentItem = ref<CloudResultItem | null>(null);
const colTracks = ref<CloudResultItem[]>([]);

// Job Info Modal
const infoModalOpen = ref(false);
const jobDetail = ref<Record<string, any> | null>(null);

let pollTimer: ReturnType<typeof setTimeout> | null = null;
let isFetching = false;
let isUnmounted = false;

const counts = computed(() => dlData.value?.counts ?? { all: 0, active: 0, failed: 0, complete: 0 });
const allJobs = computed(() => dlData.value?.jobs ?? []);
const isPaused = computed(() => Boolean(dlData.value?.paused ?? dlData.value?.settings?.paused));
const qobuzCooldownSec = computed(() => Number(dlData.value?.qobuzCooldownSec || 0));
const qobuzCooldownReason = computed(() => dlData.value?.qobuzCooldownReason || "");

function isRunningState(state: string): boolean {
  return state === "transferring" || state === "preparing";
}

function jobRank(j: DownloadJob): number {
  if (j.state === "transferring") return 0;
  if (j.state === "preparing") return 1;
  if (j.state === "queued" || j.state === "waiting") return 2;
  if (j.state === "failed" || j.state === "cancelled") return 3;
  return 4;
}

function stageLabel(job: DownloadJob): string {
  if (job.state === "preparing") return "准备解析中";
  if (job.state === "transferring") {
    if (job.stage === "uploading") return "上传入库中";
    if (job.stage === "tagging") return "写入标签中";
    if (job.stage === "remuxing") return "封装无损中";
    return "下载中";
  }
  const map: Record<string, string> = {
    complete: "已完成",
    queued: "排队中",
    waiting: "等待中",
    failed: "失败",
    cancelled: "已取消",
  };
  return map[job.state] || job.state;
}

function jobPercent(job: DownloadJob): number {
  if (job.state === "complete") return 100;
  if (job.state === "preparing") return 0;
  const total = Number(job.total || 0);
  const bytes = Number(job.bytes || 0);
  if (total > 0) {
    return Math.min(100, Math.max(0, Math.round((bytes * 100) / total)));
  }
  return 0;
}

function jobBarPercent(job: DownloadJob): number {
  const pct = jobPercent(job);
  if (job.state === "preparing") return 6;
  if (job.state === "transferring" && pct < 2) return 2;
  return pct;
}

function jobSpeedBps(job: DownloadJob): number {
  if (job.state !== "transferring") return 0;
  if (job.stage && job.stage !== "downloading" && job.stage !== "uploading") return 0;
  const srv = Number(job.speedBps || 0);
  if (srv > 0) return srv;
  return clientSpeedMap[job.id]?.bps || 0;
}

function jobBytesText(job: DownloadJob): string {
  const bytes = Number(job.bytes || 0);
  const total = Number(job.total || 0);
  if (job.stage === "uploading") {
    if (total > 0 && bytes >= total) return `${fmtBytes(bytes)} / ${fmtBytes(total)} · 等待网盘确认`;
    if (total > 0) return `已上传 ${fmtBytes(bytes)} / ${fmtBytes(total)}`;
    return "准备上传…";
  }
  if (total > 0) return `${fmtBytes(bytes)} / ${fmtBytes(total)}`;
  if (bytes > 0) return `已下载 ${fmtBytes(bytes)}`;
  return job.state === "preparing" ? "正在解析流…" : "连接中…";
}

function jobEtaText(job: DownloadJob): string {
  const speed = jobSpeedBps(job);
  const bytes = Number(job.bytes || 0);
  const total = Number(job.total || 0);
  if (speed <= 0 || total <= bytes) return "";
  return fmtEta((total - bytes) / speed);
}

const runningJobs = computed(() =>
  allJobs.value
    .filter((j) => isRunningState(j.state))
    .sort((a, b) => jobRank(a) - jobRank(b))
);

const queuedCount = computed(() => Math.max(0, counts.value.active - runningJobs.value.length));

const totalSpeedBps = computed(() => {
  const sum = runningJobs.value.reduce((acc, j) => acc + jobSpeedBps(j), 0);
  return sum > 0 ? sum : Number(dlData.value?.speedBps || 0);
});

const overallPercent = computed(() => {
  const t = counts.value.all;
  if (t <= 0) return 0;
  const inFlightFraction = runningJobs.value.reduce((acc, j) => acc + jobPercent(j) / 100, 0);
  return Math.min(100, Math.round(((counts.value.complete + inFlightFraction) / t) * 100));
});

const targetSourceOptions = computed(() =>
  (dlData.value?.settings?.sources ?? []).map((s) => ({
    label: `[${s.kind.toUpperCase()}${s.libraryType === "classical" ? " · 古典" : ""}] ${s.name}`,
    value: s.id,
  }))
);

const filteredJobs = computed(() =>
  allJobs.value.filter((j) => {
    if (filter.value === "all") return true;
    if (filter.value === "active") return ["transferring", "preparing", "queued", "waiting"].includes(j.state);
    if (filter.value === "failed") return ["failed", "cancelled"].includes(j.state);
    if (filter.value === "complete") return j.state === "complete";
    return true;
  })
);

const sortedFlatJobs = computed(() =>
  [...filteredJobs.value].sort(
    (a, b) => jobRank(a) - jobRank(b) || Number(b.priority || 0) - Number(a.priority || 0)
  )
);

interface DownloadGroup {
  key: string;
  title: string;
  artist: string;
  source: string;
  jobs: DownloadJob[];
  done: number;
  running: number;
  active: number;
  failed: number;
  speedBps: number;
  runningJob: DownloadJob | null;
  queuedIds: string[];
  failedIds: string[];
  activeIds: string[];
}

const groupedJobs = computed(() => {
  const map = new Map<string, DownloadGroup>();
  for (const j of filteredJobs.value) {
    const key = j.batch || `${j.source}::${j.album || j.title}`;
    let g = map.get(key);
    if (!g) {
      g = {
        key,
        title: j.album || j.title || "未命名专辑",
        artist: j.artist || "",
        source: j.source || "",
        jobs: [],
        done: 0,
        running: 0,
        active: 0,
        failed: 0,
        speedBps: 0,
        runningJob: null,
        queuedIds: [],
        failedIds: [],
        activeIds: [],
      };
      map.set(key, g);
    }
    g.jobs.push(j);
    if (j.state === "complete") {
      g.done++;
    } else if (["failed", "cancelled"].includes(j.state)) {
      g.failed++;
      g.failedIds.push(j.id);
    } else {
      g.active++;
      g.activeIds.push(j.id);
      if (isRunningState(j.state)) {
        g.running++;
        g.speedBps += jobSpeedBps(j);
        if (!g.runningJob || jobRank(j) < jobRank(g.runningJob)) {
          g.runningJob = j;
        }
      }
      if (j.state === "queued") g.queuedIds.push(j.id);
    }
  }
  const list = Array.from(map.values());
  for (const g of list) {
    g.jobs.sort((a, b) => jobRank(a) - jobRank(b) || Number(b.priority || 0) - Number(a.priority || 0));
  }
  list.sort((a, b) => {
    const ra = a.running > 0 ? 0 : a.active > 0 ? 1 : a.failed > 0 ? 2 : 3;
    const rb = b.running > 0 ? 0 : b.active > 0 ? 1 : b.failed > 0 ? 2 : 3;
    return ra - rb;
  });
  return list;
});

watch(
  groupedJobs,
  (groups) => {
    for (const g of groups) {
      if (g.running > 0 && !autoExpandedOnce.has(g.key)) {
        autoExpandedOnce.add(g.key);
        if (!expandedKeys.value.includes(g.key)) {
          expandedKeys.value = [...expandedKeys.value, g.key];
        }
      }
    }
  },
  { immediate: true }
);

function groupLiveSummary(job: DownloadJob, groupSpeed: number): string {
  const lbl = stageLabel(job);
  if (job.state === "preparing") return lbl;
  const parts: string[] = [lbl];
  if (Number(job.total || 0) > 0) {
    parts.push(`${jobPercent(job)}%`);
  }
  const spd = groupSpeed > 0 ? groupSpeed : jobSpeedBps(job);
  if (spd > 0) parts.push(fmtSpeed(spd));
  if (Number(job.total || 0) > 0) {
    parts.push(`${fmtBytes(job.bytes)} / ${fmtBytes(job.total)}`);
  } else if (Number(job.bytes || 0) > 0) {
    parts.push(`已下 ${fmtBytes(job.bytes)}`);
  }
  return parts.join(" · ");
}

function stateTag(row: DownloadJob) {
  if (row.state === "transferring") {
    const pct = jobPercent(row);
    const spd = jobSpeedBps(row);
    const eta = jobEtaText(row);
    const bytesTxt = jobBytesText(row);
    return h("div", { class: "dl-cell-progress" }, [
      h("div", { class: "dl-cell-top" }, [
        h(NTag, { size: "tiny", type: "info", bordered: false }, { default: () => stageLabel(row) }),
        h("span", { class: "dl-cell-pct" }, `${pct}%`),
        spd > 0 ? h("span", { class: "dl-cell-speed" }, fmtSpeed(spd)) : null,
      ]),
      h(NProgress, {
        type: "line",
        percentage: jobBarPercent(row),
        showIndicator: false,
        processing: true,
        height: 5,
        color: "#3b82f6",
      }),
      h("div", { class: "dl-cell-sub" }, [
        h("span", { class: "mono" }, bytesTxt),
        eta ? h("span", { style: "opacity:0.75;" }, ` · 剩余 ${eta}`) : null,
        row.resolution ? h("span", { style: "opacity:0.55;" }, ` · ${row.resolution}`) : null,
      ]),
    ]);
  }

  if (row.state === "preparing") {
    return h("div", { class: "dl-cell-progress" }, [
      h("div", { class: "dl-cell-top" }, [
        h(NTag, { size: "tiny", type: "info", bordered: false }, { default: () => "准备解析中" }),
      ]),
      h(NProgress, {
        type: "line",
        percentage: 8,
        showIndicator: false,
        processing: true,
        height: 5,
        color: "#3b82f6",
      }),
      h("div", { class: "dl-cell-sub" }, "正在解析无损音频流地址…"),
    ]);
  }

  const map: Record<string, { type: "success" | "info" | "warning" | "error" | "default"; label: string }> = {
    complete: { type: "success", label: "已完成" },
    queued: { type: "warning", label: Number(row.priority || 0) > 0 ? "排队中 · 置顶" : "排队中" },
    waiting: { type: "warning", label: "等待中" },
    failed: { type: "error", label: "失败" },
    cancelled: { type: "default", label: "已取消" },
  };
  const cfg = map[row.state] || { type: "default", label: row.state };
  const subParts: string[] = [];
  if (row.error) {
    subParts.push(row.error);
  } else if (row.state === "complete") {
    if (Number(row.total || 0) > 0) subParts.push(fmtBytes(row.total));
    if (row.resolution) subParts.push(row.resolution);
  } else {
    if (row.resolution) subParts.push(row.resolution);
    else if (row.quality) subParts.push(row.quality);
    if (row.targetLabel) subParts.push(`→ ${row.targetLabel}`);
  }
  return h("div", [
    h(NTag, { size: "tiny", type: cfg.type, bordered: false }, { default: () => cfg.label }),
    subParts.length
      ? h(
          "div",
          { style: `font-size:11.5px; margin-top:3px; ${row.error ? "color:#ef4444;" : "opacity:0.65;"}` },
          subParts.join(" · ")
        )
      : null,
  ]);
}

function renderJobActions(row: DownloadJob) {
  const btns: VNode[] = [];
  if (row.state === "queued") {
    btns.push(h(NButton, { size: "tiny", secondary: true, onClick: () => runJobAction("prioritize", [row.id]) }, { default: () => "优先" }));
  }
  if (["failed", "cancelled"].includes(row.state)) {
    btns.push(h(NButton, { size: "tiny", secondary: true, type: "info", onClick: () => runJobAction("retry", [row.id]) }, { default: () => "重试" }));
  }
  if (["queued", "preparing", "transferring"].includes(row.state)) {
    btns.push(h(NButton, { size: "tiny", secondary: true, type: "warning", onClick: () => runJobAction("cancel", [row.id]) }, { default: () => "取消" }));
  }
  btns.push(h(NButton, { size: "tiny", quaternary: true, onClick: () => openJobInfo(row.id) }, { default: () => "详情" }));
  btns.push(h(NButton, { size: "tiny", quaternary: true, type: "error", onClick: () => runJobAction("remove", [row.id]) }, { default: () => "移除" }));
  return h(NSpace, { size: 4 }, () => btns);
}

const compactJobColumns: DataTableColumns<DownloadJob> = [
  {
    title: "曲目",
    key: "title",
    ellipsis: { tooltip: true },
    render: (r) => h("div", [h("strong", r.title), h("span", { style: "opacity:0.6; font-size:12px;" }, ` — ${r.artist}`)]),
  },
  { title: "状态 / 进度 / 速率", key: "state", width: 320, render: stateTag },
  { title: "操作", key: "actions", width: 195, render: renderJobActions },
];

const flatJobColumns: DataTableColumns<DownloadJob> = [
  { type: "selection" },
  {
    title: "曲目 / 专辑",
    key: "title",
    width: 260,
    ellipsis: { tooltip: true },
    render: (r) =>
      h("div", [
        h("div", { style: "font-weight:600" }, r.title),
        h("div", { style: "font-size:12px; opacity:0.65" }, `${r.artist}${r.album ? " · " + r.album : ""}`),
      ]),
  },
  { title: "平台", key: "source", width: 84, render: (r) => h(NTag, { size: "tiny", bordered: false }, { default: () => r.source }) },
  { title: "状态 / 进度 / 速率", key: "state", width: 320, render: stateTag },
  { title: "操作", key: "actions", width: 195, render: renderJobActions },
];

function updateClientSpeedSamples(jobs: DownloadJob[]) {
  const now = performance.now();
  const activeIds = new Set<string>();
  for (const j of jobs) {
    if (j.state !== "transferring" || (j.stage && j.stage !== "downloading" && j.stage !== "uploading")) continue;
    activeIds.add(j.id);
    const bytes = Number(j.bytes || 0);
    const prev = clientSpeedMap[j.id];
    if (prev && bytes >= prev.bytes && now - prev.at >= 250) {
      const inst = ((bytes - prev.bytes) * 1000) / (now - prev.at);
      const bps = prev.bps > 0 ? prev.bps * 0.5 + inst * 0.5 : inst;
      clientSpeedMap[j.id] = { bytes, at: now, bps };
    } else if (!prev) {
      clientSpeedMap[j.id] = { bytes, at: now, bps: Number(j.speedBps || 0) };
    }
  }
  for (const id of Object.keys(clientSpeedMap)) {
    if (!activeIds.has(id)) delete clientSpeedMap[id];
  }
}

function applyDlData(data: DownloadListResponse) {
  updateClientSpeedSamples(data.jobs || []);
  dlData.value = data;
  if (data.settings) {
    dlSettings.targetSourceId = data.settings.targetSourceId || "";
    dlSettings.qobuzSafeMode = data.settings.qobuzSafeMode || "balanced";
    dlSettings.autoRouteClassical = Boolean(data.settings.autoRouteClassical);
  }
  if (data.parallel) parallel.value = data.parallel;
  if (store.overview) {
    store.overview.downloads = data;
  }
}

function scheduleNextPoll() {
  if (pollTimer) {
    clearTimeout(pollTimer);
    pollTimer = null;
  }
  if (isUnmounted || !autoRefresh.value) return;
  const delay = counts.value.active > 0 ? 1000 : 3500;
  pollTimer = setTimeout(() => {
    void loadDownloads(true);
  }, delay);
}

async function loadDownloads(silent = false) {
  if (isFetching) return;
  isFetching = true;
  if (!silent) manualLoading.value = true;
  try {
    const res = await callControl<DownloadListResponse>("downloads", { action: "list", limit: 400 });
    applyDlData(res);
  } catch (err) {
    if (!silent) {
      message.error(err instanceof Error ? err.message : "加载下载队列失败");
    }
  } finally {
    isFetching = false;
    if (!silent) manualLoading.value = false;
    scheduleNextPoll();
  }
}

watch(autoRefresh, (enabled) => {
  if (enabled) scheduleNextPoll();
  else if (pollTimer) {
    clearTimeout(pollTimer);
    pollTimer = null;
  }
});

async function togglePause() {
  togglingPause.value = true;
  try {
    const action = isPaused.value ? "resume" : "pause";
    const res = await callControl<DownloadListResponse>("downloads", { action, limit: 400 });
    applyDlData(res);
    message.success(action === "pause" ? "已暂停下载队列（进行中的任务将安全回退至排队）" : "已恢复下载队列");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "切换暂停状态失败");
  } finally {
    togglingPause.value = false;
  }
}

async function saveSettings() {
  try {
    await callControl("downloads", {
      action: "settings",
      save: {
        targetSourceId: dlSettings.targetSourceId,
        qobuzSafeMode: dlSettings.qobuzSafeMode,
        autoRouteClassical: dlSettings.autoRouteClassical,
      },
    });
    message.success("下载落盘与防封策略已保存，排队中的任务已同步更新目标目录");
    await loadDownloads(true);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  }
}

async function updateParallel(val: number) {
  try {
    const res = await callControl<DownloadListResponse>("downloads", { action: "parallel", count: val });
    applyDlData(res);
    message.success(`最大并发已更新为 ${val}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "更新并发失败");
  }
}

async function runJobAction(action: string, ids: string[]) {
  if (!ids.length) return;
  try {
    const res = await callControl<DownloadListResponse>("downloads", { action, ids });
    applyDlData(res);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "操作失败");
  }
}

async function runBatch(action: string) {
  const ids = checkedJobIds.value.map(String);
  await runJobAction(action, ids);
  checkedJobIds.value = [];
  message.success("批量操作已执行");
}

async function retryAllFailed() {
  const ids = allJobs.value.filter((j) => ["failed", "cancelled"].includes(j.state)).map((j) => j.id);
  await runJobAction("retry", ids);
  message.success(`已重新加入 ${ids.length} 个失败任务`);
}

async function clearDone() {
  try {
    const res = await callControl<DownloadListResponse>("downloads", { action: "clear" });
    applyDlData(res);
    message.success("已清理所有已结束任务");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "清理失败");
  }
}

async function openJobInfo(id: string) {
  try {
    const res = await callControl<{ info: Record<string, any> }>("downloads", { action: "info", ids: [id] });
    jobDetail.value = res.info || null;
    infoModalOpen.value = true;
  } catch (err) {
    message.error(err instanceof Error ? err.message : "获取任务详情失败");
  }
}

async function runCloudSearch() {
  if (!searchQuery.value.trim()) return;
  searching.value = true;
  try {
    const isTrack = searchKind.value === "TRACK";
    const action = isTrack ? `${searchPlat.value}-search` : `${searchPlat.value}-collections`;
    const res = await callControl<{ tracks?: CloudResultItem[]; collections?: CloudResultItem[] }>("library", {
      action,
      query: searchQuery.value.trim(),
      kind: searchKind.value,
      offset: 0,
    });
    searchResults.value = (isTrack ? res.tracks : res.collections)?.slice(0, 16) || [];
    if (!searchResults.value.length) message.info("未找到匹配结果，请确认该平台已登录");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "检索失败");
  } finally {
    searching.value = false;
  }
}

async function inspectCollection(item: CloudResultItem) {
  colCurrentItem.value = item;
  colTitle.value = `${item.title || item.name || ""} — ${item.artist || ""}`;
  colTracks.value = [];
  colDrawerOpen.value = true;
  colLoading.value = true;
  try {
    const res = await callControl<{ tracks?: CloudResultItem[] }>("library", {
      action: `${searchPlat.value}-collection`,
      kind: searchKind.value,
      collection: String(item.id),
      offset: 0,
    });
    colTracks.value = res.tracks || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "获取曲目失败");
  } finally {
    colLoading.value = false;
  }
}

async function enqueueItem(item: CloudResultItem) {
  try {
    const isTrack = searchKind.value === "TRACK";
    const payload = isTrack
      ? { source: searchPlat.value, kind: "TRACK", id: item.id, title: item.title, artist: item.artist, album: item.album, track: item }
      : { source: searchPlat.value, kind: searchKind.value, collection: String(item.id), title: item.title || item.name, artist: item.artist || "" };
    await callControl("download", payload);
    message.success(`已加入下载队列：${item.title || item.name}`);
    await loadDownloads(false);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加入下载队列失败");
  }
}

async function enqueueColWhole() {
  if (!colCurrentItem.value) return;
  await enqueueItem(colCurrentItem.value);
  colDrawerOpen.value = false;
}

async function enqueueSingleFromCol(t: CloudResultItem) {
  try {
    await callControl("download", {
      source: searchPlat.value,
      kind: "TRACK",
      id: t.id,
      title: t.title,
      artist: t.artist,
      album: t.album || colCurrentItem.value?.title || "",
      track: t,
    });
    message.success(`已加入单曲下载：${t.title}`);
    await loadDownloads(false);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "下载失败");
  }
}

async function loadRadar() {
  try {
    const res = await callAdmin<{
      items?: RadarAlbumItem[];
      watchlist?: string[];
      autoArtists?: string[];
      autoScanHours?: number;
      scannedAt?: number;
      scanning?: boolean;
    }>("release-radar");
    radar.items = res.items || [];
    radar.watchlist = res.watchlist || [];
    radar.autoArtists = res.autoArtists || [];
    radar.autoScanHours = res.autoScanHours ?? 24;
    radar.scannedAt = res.scannedAt || 0;
    radar.scanning = Boolean(res.scanning);
  } catch {
    // non-fatal
  }
}

async function saveRadarWatchlist() {
  try {
    const res = await callAdmin<{ watchlist?: string[]; autoScanHours?: number }>("release-radar-watchlist", {
      watchlist: radar.watchlist,
      autoScanHours: radar.autoScanHours,
    });
    radar.watchlist = res.watchlist || radar.watchlist;
    radar.autoScanHours = res.autoScanHours ?? radar.autoScanHours;
    message.success("新碟雷达配置已保存");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  }
}

async function addRadarArtist() {
  const name = radarInput.value.trim();
  if (!name) return;
  if (!radar.watchlist.includes(name)) {
    radar.watchlist = [...radar.watchlist, name];
    radarInput.value = "";
    await saveRadarWatchlist();
  } else {
    radarInput.value = "";
  }
}

async function removeRadarArtist(name: string) {
  radar.watchlist = radar.watchlist.filter((x) => x !== name);
  await saveRadarWatchlist();
}

async function scanRadarNow() {
  radar.scanning = true;
  try {
    const res = await callAdmin<{ items?: RadarAlbumItem[]; scannedAt?: number; scanning?: boolean }>(
      "release-radar-scan",
      { sync: true }
    );
    radar.items = res.items || [];
    radar.scannedAt = res.scannedAt || Math.floor(Date.now() / 1000);
    radar.scanning = Boolean(res.scanning);
    message.success(`新碟雷达扫描完成，发现 ${radar.items.length} 张库外新碟`);
  } catch (err) {
    radar.scanning = false;
    message.error(err instanceof Error ? err.message : "新碟扫描失败");
  }
}

async function inspectRadarAlbum(alb: RadarAlbumItem) {
  searchPlat.value = alb.source;
  searchKind.value = "ALBUM";
  await inspectCollection({ id: alb.id, title: alb.title, artist: alb.artist, tracks: alb.tracks });
}

async function enqueueRadarAlbum(alb: RadarAlbumItem) {
  try {
    await callControl("download", {
      source: alb.source,
      kind: "ALBUM",
      collection: String(alb.id),
      title: alb.title,
      artist: alb.artist,
    });
    message.success(`已加入新碟下载：${alb.title}`);
    await loadDownloads(false);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加入下载失败");
  }
}

// Local Cache → Cloud Archive (#1)
interface ArchiveAlbum {
  key: string;
  folder: string;
  album: string;
  artist: string;
  trackCount: number;
  totalBytes: number;
  trackIds: number[];
}
interface ArchiveJobState {
  running: boolean;
  sourceId: string;
  targetSourceId: string;
  totalTracks: number;
  completedTracks: number;
  failedTracks: number;
  totalBytes: number;
  sentBytes: number;
  speedBps: number;
  currentFile: string;
  lastError: string;
}
const archiveLoading = ref(false);
const archiveShowAll = ref(false);
const archiveLocalSources = ref<Array<{ id: string; name: string; kind: string }>>([]);
const archiveTargetSources = ref<Array<{ id: string; name: string; kind: string }>>([]);
const archiveSourceId = ref("");
const archiveTargetId = ref("");
const archiveMaxMbps = ref(0);
const archiveDeleteLocal = ref(false);
const archiveAlbums = ref<ArchiveAlbum[]>([]);
const archiveSelectedFolders = ref<string[]>([]);
const archiveJob = reactive<ArchiveJobState>({
  running: false,
  sourceId: "",
  targetSourceId: "",
  totalTracks: 0,
  completedTracks: 0,
  failedTracks: 0,
  totalBytes: 0,
  sentBytes: 0,
  speedBps: 0,
  currentFile: "",
  lastError: "",
});
const archiveCfg = reactive({
  enabled: false,
  sourceId: "",
  targetSourceId: "",
  startHour: 1,
  endHour: 7,
  maxMbps: 0,
  deleteLocal: false,
});
let archivePollTimer: ReturnType<typeof setInterval> | null = null;

const archiveLocalOptions = computed(() =>
  archiveLocalSources.value.map((s) => ({ label: `[LOCAL] ${s.name}`, value: s.id }))
);
const archiveTargetOptions = computed(() =>
  archiveTargetSources.value
    .filter((s) => s.id !== archiveSourceId.value)
    .map((s) => ({ label: `[${s.kind.toUpperCase()}] ${s.name}`, value: s.id }))
);
const archiveSelectedBytes = computed(() => {
  const set = new Set(archiveSelectedFolders.value);
  return archiveAlbums.value.filter((a) => set.has(a.key)).reduce((sum, a) => sum + a.totalBytes, 0);
});

async function loadArchiveStatus(overrideSourceId?: string) {
  archiveLoading.value = true;
  try {
    const res = await callAdmin<{
      localSources: Array<{ id: string; name: string; kind: string }>;
      targetSources: Array<{ id: string; name: string; kind: string }>;
      selectedSourceId: string;
      albums: ArchiveAlbum[];
      job: ArchiveJobState;
      config: typeof archiveCfg;
    }>("archive-status", { sourceId: overrideSourceId ?? archiveSourceId.value });
    archiveLocalSources.value = res.localSources || [];
    archiveTargetSources.value = res.targetSources || [];
    if (res.selectedSourceId) archiveSourceId.value = res.selectedSourceId;
    if (!archiveTargetId.value) {
      const defTarget =
        res.config?.targetSourceId ||
        archiveTargetSources.value.find((s) => s.id !== archiveSourceId.value && s.kind !== "local")?.id ||
        archiveTargetSources.value.find((s) => s.id !== archiveSourceId.value)?.id ||
        "";
      archiveTargetId.value = defTarget;
    }
    archiveAlbums.value = res.albums || [];
    const validKeys = new Set(archiveAlbums.value.map((a) => a.key));
    archiveSelectedFolders.value = archiveSelectedFolders.value.filter((k) => validKeys.has(k));
    Object.assign(archiveJob, res.job || {});
    if (res.config) {
      Object.assign(archiveCfg, res.config);
      if (archiveMaxMbps.value === 0 && res.config.maxMbps) archiveMaxMbps.value = res.config.maxMbps;
    }
    if (archiveJob.running) startArchivePolling();
  } catch {
    // non-fatal
  } finally {
    archiveLoading.value = false;
  }
}

function startArchivePolling() {
  if (archivePollTimer) return;
  archivePollTimer = setInterval(async () => {
    if (isUnmounted) return;
    try {
      const res = await callAdmin<{ job: ArchiveJobState; albums: ArchiveAlbum[] }>("archive-status", {
        sourceId: archiveSourceId.value,
      });
      Object.assign(archiveJob, res.job || {});
      archiveAlbums.value = res.albums || [];
      if (!archiveJob.running) {
        if (archivePollTimer) {
          clearInterval(archivePollTimer);
          archivePollTimer = null;
        }
        message.success(
          `归档结束：成功 ${archiveJob.completedTracks}/${archiveJob.totalTracks} 首${archiveJob.failedTracks ? `，失败 ${archiveJob.failedTracks} 首` : ""}`
        );
        void store.refreshOverview();
      }
    } catch {}
  }, 1500);
}

function toggleArchiveAlbum(key: string, checked: boolean) {
  if (checked) {
    if (!archiveSelectedFolders.value.includes(key)) archiveSelectedFolders.value.push(key);
  } else {
    archiveSelectedFolders.value = archiveSelectedFolders.value.filter((k) => k !== key);
  }
}

function toggleSelectAllArchiveAlbums(checked: boolean) {
  archiveSelectedFolders.value = checked ? archiveAlbums.value.map((a) => a.key) : [];
}

async function startArchiveFolders(folders: string[], label: string) {
  if (!archiveSourceId.value || !archiveTargetId.value) {
    message.warning("请先选择来源本地目录和目标网盘源");
    return;
  }
  try {
    const res = await callAdmin<{ job: ArchiveJobState }>("archive-start", {
      sourceId: archiveSourceId.value,
      targetSourceId: archiveTargetId.value,
      folders,
      maxMbps: archiveMaxMbps.value,
      deleteLocal: archiveDeleteLocal.value,
    });
    Object.assign(archiveJob, res.job || {});
    startArchivePolling();
    message.success(`已启动归档上传：${label}（完成后自动无感切换索引）`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "启动归档失败");
  }
}

function startArchiveSelected() {
  void startArchiveFolders(archiveSelectedFolders.value, `${archiveSelectedFolders.value.length} 张专辑`);
}

function startArchiveSingle(folder: string, album: string) {
  void startArchiveFolders([folder], album);
}

async function cancelArchiveNow() {
  try {
    await callAdmin("archive-cancel");
    message.info("已发送取消归档指令（当前文件传完后停止）");
  } catch {}
}

async function saveArchiveSchedule() {
  try {
    const res = await callAdmin<{ config: typeof archiveCfg }>("archive-config", {
      enabled: archiveCfg.enabled,
      sourceId: archiveSourceId.value,
      targetSourceId: archiveTargetId.value,
      startHour: archiveCfg.startHour,
      endHour: archiveCfg.endHour,
      maxMbps: archiveMaxMbps.value,
      deleteLocal: archiveDeleteLocal.value,
    });
    if (res.config) Object.assign(archiveCfg, res.config);
    message.success("夜间错峰自动归档策略已保存");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  }
}

onMounted(() => {
  isUnmounted = false;
  void loadDownloads(false);
  void loadRadar();
  void loadArchiveStatus();
  const qParam = typeof route.query.q === "string" ? route.query.q.trim() : "";
  if (qParam) {
    searchQuery.value = qParam;
    void runCloudSearch();
  }
});

onUnmounted(() => {
  isUnmounted = true;
  if (pollTimer) {
    clearTimeout(pollTimer);
    pollTimer = null;
  }
  if (archivePollTimer) {
    clearInterval(archivePollTimer);
    archivePollTimer = null;
  }
});
</script>

<style scoped>
.field-lbl {
  font-size: 12px;
  opacity: 0.7;
  margin-bottom: 5px;
}
.queue-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.search-grid {
  margin-top: 12px;
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(310px, 1fr));
  gap: 8px;
}
.search-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 9px 11px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
.batch-bar {
  margin-bottom: 12px;
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(229, 184, 105, 0.1);
  border: 1px solid rgba(229, 184, 105, 0.28);
}
.paused-banner {
  margin-bottom: 12px;
  padding: 10px 14px;
  border-radius: 10px;
  background: rgba(245, 158, 11, 0.12);
  border: 1px solid rgba(245, 158, 11, 0.36);
  font-size: 13px;
}
.active-monitor {
  margin-bottom: 14px;
  padding: 12px 14px;
  border-radius: 10px;
  background: rgba(59, 130, 246, 0.08);
  border: 1px solid rgba(59, 130, 246, 0.24);
}
.active-monitor-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.pulse-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #3b82f6;
  box-shadow: 0 0 0 3px rgba(59, 130, 246, 0.28);
  display: inline-block;
}
.pulse-dot.cooldown {
  background: #e5b869;
  box-shadow: 0 0 0 3px rgba(229, 184, 105, 0.25);
}
.active-job-list {
  margin-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.active-job-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.07);
  border: 1px solid rgba(128, 128, 128, 0.14);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.active-job-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.active-job-title {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  flex-wrap: wrap;
}
.active-job-sub {
  font-size: 12px;
  opacity: 0.68;
}
.active-job-metrics {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
}
.metric-pct {
  font-weight: 700;
  color: #60a5fa;
}
.metric-speed {
  font-weight: 600;
  color: #34d399;
}
.metric-bytes {
  opacity: 0.85;
}
.metric-eta {
  opacity: 0.65;
  font-size: 12px;
}
.active-job-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11.5px;
  opacity: 0.65;
}
:deep(.dl-cell-progress) {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
:deep(.dl-cell-top) {
  display: flex;
  align-items: center;
  gap: 8px;
  font-variant-numeric: tabular-nums;
}
:deep(.dl-cell-pct) {
  font-size: 12px;
  font-weight: 700;
  color: #60a5fa;
}
:deep(.dl-cell-speed) {
  font-size: 12px;
  font-weight: 600;
  color: #34d399;
}
:deep(.dl-cell-sub) {
  font-size: 11.5px;
  opacity: 0.78;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.archive-album-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 280px;
  overflow-y: auto;
}
.archive-album-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 7px 10px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.12);
}
.archive-sched-bar {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed rgba(128, 128, 128, 0.18);
}
</style>
