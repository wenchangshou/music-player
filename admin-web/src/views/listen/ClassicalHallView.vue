<template>
  <div>
    <div class="page-header">
      <div>
        <h2>{{ headerTitle }}</h2>
        <p>{{ headerSubtitle }}</p>
      </div>
      <n-space align="center" wrap>
        <n-button v-if="workDetail || albumDetail || filterTitle" secondary size="small" @click="goBack">← 返回</n-button>
        <n-button size="small" secondary @click="openNotesHub">📝 听感笔记</n-button>
        <n-button v-if="adminStore.isAdmin" size="small" secondary @click="openGuideEditor">📖 导览文案</n-button>
        <n-input
          v-if="activeTab !== 'governance'"
          v-model:value="query"
          clearable
          size="small"
          placeholder="筛选作曲家、作品号(BWV/Hob./Op.)、指挥或乐团…"
          style="width: 280px"
          @keyup.enter="loadHall"
          @clear="loadHall"
        />
      </n-space>
    </div>

    <!-- Primary Navigation Tabs -->
    <n-space v-if="!workDetail && !albumDetail" :size="8" wrap style="margin-bottom: 12px" align="center" justify="space-between">
      <n-space :size="8" wrap>
        <n-button
          v-for="t in visibleTabs"
          :key="t.key"
          size="small"
          round
          :type="activeTab === t.key && !filterTitle ? 'primary' : 'default'"
          :secondary="activeTab !== t.key || Boolean(filterTitle)"
          @click="selectTab(t.key)"
        >
          {{ t.label }}
        </n-button>
      </n-space>

      <!-- Sort & Quick Filters for Browse Tabs -->
      <n-space v-if="activeTab !== 'governance'" :size="8" wrap align="center">
        <n-button
          size="tiny"
          round
          :type="hiResOnly ? 'warning' : 'default'"
          :secondary="!hiResOnly"
          @click="toggleHiRes"
        >
          Hi-Res {{ focusHiResCount ? `(${focusHiResCount})` : "" }}
        </n-button>
        <n-button
          v-if="activeTab === 'works' || Boolean(filterTitle)"
          size="tiny"
          round
          :type="multiOnly ? 'warning' : 'default'"
          :secondary="!multiOnly"
          @click="toggleMultiOnly"
        >
          仅多版本 {{ focusMultiCount ? `(${focusMultiCount})` : "" }}
        </n-button>
        <n-select
          v-if="labelOptions.length"
          v-model:value="selectedLabel"
          size="tiny"
          clearable
          placeholder="全部厂牌"
          :options="labelOptions"
          style="width: 175px"
          @update:value="loadHall"
        />
        <n-select
          v-if="activeTab === 'works' || Boolean(filterTitle)"
          v-model:value="workSort"
          size="tiny"
          :options="workSortOptions"
          style="width: 140px"
        />
        <n-button v-if="hasActiveFocus" size="tiny" quaternary @click="clearFocus">重置筛选</n-button>
      </n-space>
    </n-space>

    <!-- Roon Focus Cross-Filter Chips (Era & Form) -->
    <div v-if="!workDetail && !albumDetail && activeTab !== 'governance' && activeTab !== 'performers'" class="focus-bar">
      <div v-if="eraChips.length" class="focus-row">
        <span class="focus-label">时期</span>
        <n-space :size="6" wrap>
          <n-tag
            size="small"
            round
            checkable
            :checked="!selectedEra"
            @update:checked="selectEra('')"
          >
            全部
          </n-tag>
          <n-tag
            v-for="e in eraChips"
            :key="e.name"
            size="small"
            round
            checkable
            :checked="selectedEra === e.name"
            @update:checked="selectEra(selectedEra === e.name ? '' : e.name)"
          >
            {{ e.name }} ({{ e.count }})
          </n-tag>
        </n-space>
      </div>
      <div v-if="formChips.length" class="focus-row">
        <span class="focus-label">体裁</span>
        <n-space :size="6" wrap>
          <n-tag
            size="small"
            round
            checkable
            :checked="!selectedForm"
            @update:checked="selectForm('')"
          >
            全部
          </n-tag>
          <n-tag
            v-for="f in formChips"
            :key="f.name"
            size="small"
            round
            checkable
            :checked="selectedForm === f.name"
            @update:checked="selectForm(selectedForm === f.name ? '' : f.name)"
          >
            {{ f.name }} ({{ f.count }})
          </n-tag>
        </n-space>
      </div>
    </div>

    <!-- Composer / Performer Profile Header -->
    <n-card v-if="!workDetail && !albumDetail && activeTab !== 'governance' && (composerProfile || performerProfile)" size="small" style="margin-bottom: 14px">
      <div class="profile-head">
        <div class="perf-cover round">
          <img
            v-if="artworkUrl({ cover: (composerProfile || performerProfile)?.cover }, 240)"
            :src="artworkUrl({ cover: (composerProfile || performerProfile)?.cover }, 240)"
            alt=""
          />
          <div v-else class="cover-fallback">{{ composerProfile ? "🎼" : "🎻" }}</div>
        </div>
        <div style="flex: 1; min-width: 0">
          <div style="font-size: 16px; font-weight: 700">
            {{ (composerProfile || performerProfile)?.name }}
            <n-tag v-if="composerProfile?.era" size="tiny" type="warning" :bordered="false" style="margin-left: 6px">
              {{ composerProfile.era }}
            </n-tag>
            <n-tag v-if="composerProfile?.years" size="tiny" :bordered="false" style="margin-left: 4px">
              {{ composerProfile.years }}
            </n-tag>
            <n-tag v-if="performerProfile?.role" size="tiny" type="info" :bordered="false" style="margin-left: 6px">
              {{ performerProfile.role }}
            </n-tag>
          </div>
          <div class="profile-sub">
            <template v-if="composerProfile">
              {{ composerProfile.workCount }} 部作品 · {{ composerProfile.albumCount }} 张专辑 · {{ composerProfile.trackCount }} 个乐章
              <span v-if="composerProfile.multiVersionCount"> · {{ composerProfile.multiVersionCount }} 部多版本</span>
              <span v-if="composerProfile.hiResCount"> · {{ composerProfile.hiResCount }} 部 Hi-Res</span>
            </template>
            <template v-else-if="performerProfile">
              {{ performerProfile.workCount }} 部作品 · {{ performerProfile.albumCount }} 张专辑 · {{ performerProfile.trackCount }} 个乐章
            </template>
          </div>
          <n-space v-if="composerProfile?.topPerformers?.length" :size="6" wrap style="margin-top: 8px">
            <span class="focus-label" style="line-height: 22px">代表演绎：</span>
            <n-tag
              v-for="p in composerProfile.topPerformers"
              :key="p.key"
              size="tiny"
              :bordered="false"
              style="cursor: pointer"
              @click="openPerformer(p)"
            >
              {{ p.name }} ({{ p.workCount }})
            </n-tag>
          </n-space>
          <n-space v-if="performerProfile?.topComposers?.length" :size="6" wrap style="margin-top: 8px">
            <span class="focus-label" style="line-height: 22px">常演绎作曲家：</span>
            <n-tag
              v-for="c in performerProfile.topComposers"
              :key="c.key"
              size="tiny"
              :bordered="false"
              style="cursor: pointer"
              @click="openComposer(c)"
            >
              {{ c.name }} ({{ c.workCount }})
            </n-tag>
          </n-space>
        </div>
      </div>
    </n-card>

    <n-spin :show="loading">
      <!-- 1. Multi-Edition Work Comparison View (with Preferred Star, Sort, Notes, Booklets & Related Roaming) -->
      <div v-if="workDetail" class="editions-list">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; margin-bottom: 10px">
          <n-space :size="6" align="center" wrap>
            <n-tag v-if="workDetail.era" size="small" type="warning" :bordered="false">{{ workDetail.era }}</n-tag>
            <n-tag v-if="workDetail.form" size="small" type="info" :bordered="false">{{ workDetail.form }}</n-tag>
            <n-button v-if="workDetail.composerKey" size="tiny" secondary @click="jumpToComposer(workDetail.composerKey)">
              查看作曲家全部作品
            </n-button>
          </n-space>
          <n-radio-group v-if="workDetail.performances.length > 1" v-model:value="perfSort" size="small">
            <n-radio-button value="default">默认/首选</n-radio-button>
            <n-radio-button value="duration_asc">时长 ↑</n-radio-button>
            <n-radio-button value="duration_desc">时长 ↓</n-radio-button>
            <n-radio-button value="year_asc">年代 ↑</n-radio-button>
            <n-radio-button value="year_desc">年代 ↓</n-radio-button>
            <n-radio-button value="hires">高规格</n-radio-button>
          </n-radio-group>
        </div>

        <n-card
          v-for="(perf, idx) in sortedPerformances"
          :key="`${perf.recordingKey || perf.albumKey || perf.album}-${idx}`"
          size="small"
          style="margin-bottom: 14px"
          :class="{ 'preferred-card': perf.preferred }"
        >
          <div class="perf-head">
            <div class="perf-cover">
              <img v-if="artworkUrl({ cover: perf.cover }, 240)" :src="artworkUrl({ cover: perf.cover }, 240)" alt="" />
              <div v-else class="cover-fallback">🎻</div>
            </div>
            <div style="min-width: 0; flex: 1">
              <div style="font-weight: 700; font-size: 14.5px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <n-tag v-if="perf.preferred" size="tiny" type="warning" :bordered="false">★ 首选录音</n-tag>
                <n-tag v-else-if="workDetail.performances.length > 1" size="tiny" :bordered="false">
                  版本 {{ idx + 1 }}
                </n-tag>
                <n-tag v-if="perf.rehearsal" size="tiny" type="error" :bordered="false">排练</n-tag>
                <span>{{ perf.performerLine || perf.album || "未知演绎" }}</span>
              </div>
              <div style="font-size: 12px; opacity: 0.72; margin-top: 4px; display: flex; gap: 6px; flex-wrap: wrap; align-items: center">
                <span v-if="perf.album">{{ perf.album }}</span>
                <n-tag v-if="perf.label" size="tiny" :bordered="false">{{ perf.label }}</n-tag>
                <n-tag v-if="perf.year" size="tiny" :bordered="false">{{ perf.year }}</n-tag>
                <n-tag v-if="perf.audioBadge" size="tiny" :type="perf.hiRes ? 'success' : 'default'" :bordered="false">
                  {{ perf.audioBadge }}
                </n-tag>
                <span v-if="perf.duration" class="mono">{{ fmtTrackTime(perf.duration) }}</span>
              </div>
              <n-space v-if="perf.credits?.length" :size="4" wrap style="margin-top: 6px">
                <n-tag
                  v-for="cr in perf.credits"
                  :key="`${cr.key}-${cr.role}`"
                  size="tiny"
                  :bordered="false"
                  style="cursor: pointer; opacity: 0.85"
                  @click="openPerformer({ key: cr.key })"
                >
                  {{ cr.role ? `${cr.role}: ` : "" }}{{ cr.name }}
                </n-tag>
              </n-space>
              <div v-if="perf.userNote || perf.userRating" class="perf-user-note">
                <span v-if="perf.userRating" style="color: #e5b869; margin-right: 6px">{{ "★".repeat(perf.userRating) }}</span>
                <span>{{ perf.userNote }}</span>
              </div>
            </div>
            <n-space :size="6" wrap>
              <n-button
                size="small"
                :type="perf.preferred ? 'warning' : 'default'"
                secondary
                @click="togglePreferred(perf)"
              >
                {{ perf.preferred ? "★ 已是首选" : "☆ 设为首选" }}
              </n-button>
              <n-button size="small" secondary @click="openNoteEditor(perf)">
                {{ perf.userNote || perf.userRating ? "📝 编辑笔记" : "📝 笔记" }}
              </n-button>
              <n-button
                v-if="perf.booklets?.length"
                size="small"
                secondary
                @click="openBooklet(perf.booklets[0])"
              >
                📖 小册子
              </n-button>
              <n-button
                v-if="perf.albumKey"
                size="small"
                secondary
                @click="openAlbum({ key: perf.albumKey, title: perf.album || '' })"
              >
                所属专辑
              </n-button>
              <n-button
                v-if="workDetail.performances.length > 1"
                size="small"
                secondary
                type="warning"
                @click="switchEditionAB(perf, idx + 1)"
              >
                A/B 同乐章瞬切
              </n-button>
              <n-button size="small" type="primary" @click="player.playTracks(perf.tracks, 0, false)">
                ▶ 整曲连播
              </n-button>
            </n-space>
          </div>

          <div class="move-list">
            <template v-for="(m, mi) in perf.tracks" :key="m.id">
              <div v-if="sectionHeaderAt(perf.tracks, mi)" class="move-sec-head">
                {{ sectionHeaderAt(perf.tracks, mi) }}
              </div>
              <div
                class="move-row"
                :class="{ playing: player.currentTrack?.id === m.id }"
                @click="player.playTracks(perf.tracks, mi, false)"
              >
                <span class="mono" style="width: 24px; opacity: 0.55; font-size: 12px">{{ String(mi + 1).padStart(2, "0") }}</span>
                <span style="flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                  {{ m.movementLabel || m.title }}
                </span>
                <span class="mono" style="font-size: 11.5px; opacity: 0.65">{{ fmtTrackTime(m.duration || 0) }}</span>
              </div>
            </template>
          </div>
        </n-card>

        <!-- Roon-style Related Works Roaming -->
        <n-card
          v-if="workDetail.related && (workDetail.related.sameComposer?.length || workDetail.related.samePerformer?.works?.length || workDetail.related.samePeer?.length)"
          size="small"
          title="🧭 馆藏延伸漫游"
          style="margin-top: 8px"
        >
          <div v-if="workDetail.related.sameComposer?.length" style="margin-bottom: 14px">
            <div class="roam-sub-title">同作曲家其他代表作</div>
            <div class="roam-grid">
              <div v-for="rw in workDetail.related.sameComposer" :key="rw.key" class="roam-card" @click="openWork(rw.key)">
                <div style="font-weight: 650; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">{{ rw.title }}</div>
                <div class="sub">{{ [rw.form, rw.versionCount && rw.versionCount > 1 ? `${rw.versionCount} 版` : '', rw.hiRes ? 'Hi-Res' : ''].filter(Boolean).join(' · ') }}</div>
              </div>
            </div>
          </div>
          <div v-if="workDetail.related.samePerformer?.works?.length" style="margin-bottom: 14px">
            <div class="roam-sub-title">同演绎者 · {{ workDetail.related.samePerformer.performerName }} 的其他馆藏录音</div>
            <div class="roam-grid">
              <div v-for="rw in workDetail.related.samePerformer.works" :key="rw.key" class="roam-card" @click="openWork(rw.key)">
                <div style="font-weight: 650; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">{{ rw.title }}</div>
                <div class="sub">{{ [rw.composer?.split(' · ')[0], rw.versionCount && rw.versionCount > 1 ? `${rw.versionCount} 版` : '', rw.hiRes ? 'Hi-Res' : ''].filter(Boolean).join(' · ') }}</div>
              </div>
            </div>
          </div>
          <div v-if="workDetail.related.samePeer?.length">
            <div class="roam-sub-title">{{ workDetail.related.samePeerTitle || "馆藏同期延伸" }}</div>
            <div class="roam-grid">
              <div v-for="rw in workDetail.related.samePeer" :key="rw.key" class="roam-card" @click="openWork(rw.key)">
                <div style="font-weight: 650; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">{{ rw.title }}</div>
                <div class="sub">{{ [rw.composer?.split(' · ')[0], rw.form, rw.hiRes ? 'Hi-Res' : ''].filter(Boolean).join(' · ') }}</div>
              </div>
            </div>
          </div>
        </n-card>
      </div>

      <!-- 2. Classical Album Detail View (Grouped by Work) -->
      <div v-else-if="albumDetail">
        <n-card size="small" style="margin-bottom: 14px">
          <div class="perf-head" style="margin-bottom: 0">
            <div class="album-hero-cover">
              <img v-if="artworkUrl({ cover: albumDetail.cover }, 320)" :src="artworkUrl({ cover: albumDetail.cover }, 320)" alt="" />
              <div v-else class="cover-fallback">💿</div>
            </div>
            <div style="flex: 1; min-width: 0">
              <div style="font-size: 17px; font-weight: 700">{{ albumDetail.title }}</div>
              <div style="font-size: 13px; opacity: 0.78; margin-top: 4px">
                {{ albumDetail.performerLine || albumDetail.composer || "" }}
              </div>
              <n-space :size="6" wrap style="margin-top: 8px">
                <n-tag v-if="albumDetail.era" size="tiny" type="warning" :bordered="false">{{ albumDetail.era }}</n-tag>
                <n-tag v-if="albumDetail.label" size="tiny" type="info" :bordered="false">{{ albumDetail.label }}</n-tag>
                <n-tag v-if="albumDetail.year" size="tiny" :bordered="false">{{ albumDetail.year }}</n-tag>
                <n-tag v-if="albumDetail.audioBadge" size="tiny" :type="albumDetail.hiRes ? 'success' : 'default'" :bordered="false">
                  {{ albumDetail.audioBadge }}
                </n-tag>
                <n-tag size="tiny" :bordered="false">
                  {{ albumDetail.tracks.length }} 乐章 · {{ fmtTrackTime(albumDetail.duration || 0) }}
                </n-tag>
              </n-space>
              <n-space v-if="albumDetail.composers?.length" :size="4" wrap style="margin-top: 8px">
                <span class="focus-label" style="line-height: 22px">作曲家：</span>
                <n-tag
                  v-for="c in albumDetail.composers"
                  :key="c.key"
                  size="tiny"
                  :bordered="false"
                  style="cursor: pointer"
                  @click="jumpToComposer(c.key)"
                >
                  {{ c.name }}
                </n-tag>
              </n-space>
              <n-space v-if="albumDetail.credits?.length" :size="4" wrap style="margin-top: 6px">
                <span class="focus-label" style="line-height: 22px">演职员：</span>
                <n-tag
                  v-for="cr in albumDetail.credits"
                  :key="`${cr.key}-${cr.role}`"
                  size="tiny"
                  :bordered="false"
                  style="cursor: pointer"
                  @click="jumpToPerformer(cr.key)"
                >
                  {{ cr.role ? `${cr.role}: ` : "" }}{{ cr.name }}
                </n-tag>
              </n-space>
            </div>
            <n-space :size="8">
              <n-button
                v-if="albumDetail.booklets?.length"
                size="small"
                secondary
                @click="openBooklet(albumDetail.booklets[0])"
              >
                📖 唱片小册子 (PDF)
              </n-button>
              <n-button size="small" type="primary" :disabled="!albumDetail.tracks.length" @click="player.playTracks(albumDetail.tracks, 0, false)">
                ▶ 整张播放
              </n-button>
            </n-space>
          </div>
        </n-card>

        <n-card
          v-for="(grp, gi) in albumWorkGroups"
          :key="`${grp.workKey || grp.workTitle}-${gi}`"
          size="small"
          style="margin-bottom: 12px"
        >
          <template #header>
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
              <span style="font-weight: 650; font-size: 14px">{{ grp.workTitle || "未分组曲目" }}</span>
              <n-space :size="6">
                <n-button v-if="grp.workKey" size="tiny" secondary type="warning" @click="openWork(grp.workKey)">
                  多版本对照
                </n-button>
                <n-button size="tiny" secondary @click="player.playTracks(albumDetail.tracks, grp.startIndex, false)">
                  ▶ 从此作品播
                </n-button>
              </n-space>
            </div>
          </template>
          <div class="move-list">
            <div
              v-for="item in grp.items"
              :key="item.track.id"
              class="move-row"
              :class="{ playing: player.currentTrack?.id === item.track.id }"
              @click="player.playTracks(albumDetail.tracks, item.albumIndex, false)"
            >
              <span class="mono" style="width: 26px; opacity: 0.55; font-size: 12px">{{ String(item.albumIndex + 1).padStart(2, "0") }}</span>
              <span style="flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                {{ item.track.movementLabel || item.track.title }}
              </span>
              <span class="mono" style="font-size: 11.5px; opacity: 0.65">{{ fmtTrackTime(item.track.duration || 0) }}</span>
            </div>
          </div>
        </n-card>
      </div>

      <!-- 3. Classical Governance Workspace (Admin Only) -->
      <div v-else-if="activeTab === 'governance'">
        <div class="gov-summary-grid" style="margin-bottom: 14px">
          <n-card size="small"><div class="gov-stat-num">{{ govSummary.tracks }}</div><div class="gov-stat-lbl">古典总轨数</div></n-card>
          <n-card size="small"><div class="gov-stat-num warn">{{ govSummary.missingComposer }}</div><div class="gov-stat-lbl">缺作曲家</div></n-card>
          <n-card size="small"><div class="gov-stat-num warn">{{ govSummary.genericComposer }}</div><div class="gov-stat-lbl">作曲家待核对</div></n-card>
          <n-card size="small"><div class="gov-stat-num warn">{{ govSummary.missingWork }}</div><div class="gov-stat-lbl">缺作品名</div></n-card>
          <n-card size="small"><div class="gov-stat-num">{{ govSummary.albums }}</div><div class="gov-stat-lbl">古典专辑数</div></n-card>
        </div>

        <n-card size="small">
          <template #header>
            <n-space align="center" wrap>
              <n-radio-group v-model:value="govMode" size="small" @update:value="loadGovernance">
                <n-radio-button value="suggest">确定性修复草案</n-radio-button>
                <n-radio-button value="audit">曲目索引审计</n-radio-button>
                <n-radio-button value="dirs">目录结构复核</n-radio-button>
              </n-radio-group>
              <n-input
                v-model:value="govQuery"
                clearable
                size="small"
                placeholder="过滤曲目/专辑/目录…"
                style="width: 210px"
                @keyup.enter="loadGovernance"
                @clear="loadGovernance"
              />
              <n-select
                v-if="govMode !== 'dirs'"
                v-model:value="govIssue"
                size="small"
                :options="govIssueOptions"
                style="width: 150px"
                @update:value="loadGovernance"
              />
              <n-select
                v-else
                v-model:value="govDirIssue"
                size="small"
                :options="govDirIssueOptions"
                style="width: 150px"
                @update:value="loadGovernance"
              />
            </n-space>
          </template>
          <template #header-extra>
            <n-space>
              <n-button
                v-if="govMode === 'suggest' && govProposals.length"
                size="small"
                type="primary"
                :loading="govApplying"
                :disabled="!selectedProposalIds.length"
                @click="applySelectedProposals"
              >
                应用所选修复 ({{ selectedProposalIds.length }})
              </n-button>
              <n-button size="small" secondary :loading="govLoading" @click="loadGovernance">刷新</n-button>
            </n-space>
          </template>

          <n-alert type="info" :bordered="false" style="margin-bottom: 12px">
            仅修订古典索引元数据，绝不改动物理音频文件；多作曲家专辑不自动猜测。每次批量应用都会自动记录可回滚批次（可在「系统设置 → MCP 变更批次审计」一键撤销）。
          </n-alert>

          <!-- Deterministic Suggestions -->
          <div v-if="govMode === 'suggest'">
            <div v-if="govProposals.length" style="margin-bottom: 8px; display: flex; justify-content: space-between; align-items: center">
              <span class="sub">共生成 {{ govProposalTotal }} 条确定性修复建议（多作曲家歧义跳过 {{ govAmbiguousCount }} 条）</span>
              <n-space :size="6">
                <n-button size="tiny" secondary @click="selectedProposalIds = govProposals.map((p) => p.id)">全选本页</n-button>
                <n-button size="tiny" quaternary @click="selectedProposalIds = []">清空勾选</n-button>
              </n-space>
            </div>
            <n-data-table
              v-if="govProposals.length"
              v-model:checked-row-keys="selectedProposalIds"
              :row-key="(r: GovProposal) => r.id"
              :columns="proposalColumns"
              :data="govProposals"
              :scroll-x="860"
              size="small"
              :bordered="false"
            />
            <n-empty v-else description="当前筛选条件下没有可确定性自动建议的缺项（或古典索引已整理完毕）" style="padding: 20px 0" />
          </div>

          <!-- Track Index Audit -->
          <div v-else-if="govMode === 'audit'">
            <n-data-table
              v-if="govIssues.length"
              :columns="auditColumns"
              :data="govIssues"
              :scroll-x="860"
              size="small"
              :bordered="false"
            />
            <n-empty v-else description="当前筛选下未发现索引问题" style="padding: 20px 0" />
          </div>

          <!-- Directory Preview -->
          <div v-else>
            <n-data-table
              v-if="govDirs.length"
              :columns="dirColumns"
              :data="govDirs"
              :scroll-x="860"
              size="small"
              :bordered="false"
            />
            <n-empty v-else description="暂无需要复核的古典目录" style="padding: 20px 0" />
          </div>
        </n-card>
      </div>

      <!-- 4. Composers Grid -->
      <div v-else-if="activeTab === 'composers' && !filterTitle" class="card-grid">
        <div v-for="c in composers" :key="c.key" class="cls-card" @click="openComposer(c)">
          <div class="cls-cover round">
            <img v-if="artworkUrl({ cover: c.cover }, 320)" :src="artworkUrl({ cover: c.cover }, 320)" loading="lazy" alt="" />
            <div v-else class="cover-fallback">🎼</div>
          </div>
          <div class="cls-title">{{ c.name }}</div>
          <div class="cls-sub">
            {{ [c.era, `${c.workCount} 作品`, `${c.trackCount} 乐章`].filter(Boolean).join(" · ") }}
          </div>
        </div>
      </div>

      <!-- 5. Albums Grid -->
      <div v-else-if="activeTab === 'albums' && !filterTitle" class="card-grid">
        <div v-for="al in albums" :key="al.key || al.title" class="cls-card" @click="openAlbum(al)">
          <div class="cls-cover">
            <img v-if="artworkUrl({ cover: al.cover }, 320)" :src="artworkUrl({ cover: al.cover }, 320)" loading="lazy" alt="" />
            <div v-else class="cover-fallback">💿</div>
            <span v-if="al.audioBadge" class="badge-pill" :class="{ hires: al.hiRes }">{{ al.audioBadge }}</span>
          </div>
          <div class="cls-title">{{ al.title }}</div>
          <div class="cls-sub">{{ [al.composer || al.performerLine, al.label, al.year].filter(Boolean).join(" · ") || `${al.trackCount || 0} 乐章` }}</div>
        </div>
      </div>

      <!-- 6. Performers Grid -->
      <div v-else-if="activeTab === 'performers' && !filterTitle" class="card-grid">
        <div v-for="p in performers" :key="p.key" class="cls-card" @click="openPerformer(p)">
          <div class="cls-cover round">
            <img v-if="artworkUrl({ cover: p.cover }, 320)" :src="artworkUrl({ cover: p.cover }, 320)" loading="lazy" alt="" />
            <div v-else class="cover-fallback">🎻</div>
          </div>
          <div class="cls-title">{{ p.name }}</div>
          <div class="cls-sub">{{ p.role || "指挥 / 演奏" }} · {{ p.workCount || 0 }} 作品 · {{ p.trackCount || 0 }} 乐章</div>
        </div>
      </div>

      <!-- 7. Works List -->
      <div v-else class="works-list">
        <div v-for="w in sortedWorks" :key="w.key" class="work-row" @click="openWork(w.key)">
          <div style="min-width: 0; flex: 1">
            <div style="font-weight: 650; font-size: 14px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <span v-if="w.preferredAlbumKey" style="color: #e5b869">★</span>
              <span>{{ w.title }}</span>
              <n-tag v-if="w.form" size="tiny" :bordered="false">{{ w.form }}</n-tag>
            </div>
            <div style="font-size: 12px; opacity: 0.68; margin-top: 2px">
              {{ [w.composer, w.performerLine, w.label, w.year].filter(Boolean).join(" · ") }}
            </div>
          </div>
          <n-space :size="6" align="center" wrap>
            <n-tag v-if="w.hiRes" size="tiny" type="success" :bordered="false" round>Hi-Res</n-tag>
            <n-tag v-if="(w.versionCount || 0) > 1" size="tiny" type="warning" :bordered="false" round>
              {{ w.versionCount }} 版本可对比
            </n-tag>
            <n-tag size="tiny" :bordered="false" round>{{ w.movementCount || 0 }} 乐章</n-tag>
            <span v-if="w.duration" class="mono" style="font-size: 11.5px; opacity: 0.65">{{ fmtTrackTime(w.duration) }}</span>
          </n-space>
        </div>
        <n-empty v-if="!sortedWorks.length && !loading" description="当前筛选条件下没有匹配的古典作品" style="padding: 28px 0" />
      </div>
    </n-spin>

    <!-- Recording Personal Listening Note Modal -->
    <n-modal v-model:show="noteModalOpen" preset="card" title="📝 私人听感笔记" style="width: min(520px, 94vw)">
      <div v-if="editingNotePerf">
        <div class="sub" style="margin-bottom: 10px">
          {{ [editingNotePerf.performerLine, editingNotePerf.album].filter(Boolean).join(" · ") }}
        </div>
        <div style="display: flex; align-items: center; gap: 10px; margin-bottom: 12px">
          <span style="font-size: 13px; opacity: 0.78">版本评分：</span>
          <n-rate v-model:value="noteFormRating" clearable />
        </div>
        <n-input
          v-model:value="noteFormText"
          type="textarea"
          :rows="4"
          :maxlength="1000"
          show-count
          placeholder="记录你对这一版的听感（如：慢板张力极佳、羽管键琴音色通透…）"
        />
        <n-space justify="space-between" style="margin-top: 14px">
          <n-button size="small" quaternary :loading="savingNote" @click="saveRecordingNote(true)">清除笔记</n-button>
          <n-space :size="8">
            <n-button size="small" secondary @click="noteModalOpen = false">取消</n-button>
            <n-button size="small" type="primary" :loading="savingNote" @click="saveRecordingNote(false)">保存</n-button>
          </n-space>
        </n-space>
      </div>
    </n-modal>

    <!-- PDF Booklet Viewer Modal -->
    <n-modal v-model:show="bookletModalOpen" preset="card" :title="`📖 ${activeBooklet?.name || '唱片小册子 (PDF)'}`" style="width: min(1040px, 95vw)">
      <template #header-extra>
        <n-button v-if="activeBookletUrl" size="tiny" secondary tag="a" :href="activeBookletUrl" target="_blank">
          新窗口打开
        </n-button>
      </template>
      <iframe v-if="activeBookletUrl" :src="activeBookletUrl" style="width: 100%; height: 76vh; border: 0; border-radius: 8px; background: #222" />
    </n-modal>

    <!-- Personal Listening Notes Hub Modal -->
    <n-modal v-model:show="notesHubOpen" preset="card" title="📝 我的古典听感笔记" style="width: min(760px, 95vw)">
      <n-space style="margin-bottom: 12px" align="center" wrap>
        <n-radio-group v-model:value="notesHubMinRating" size="small" @update:value="loadNotesHub">
          <n-radio-button :value="0">全部</n-radio-button>
          <n-radio-button :value="4">★4+</n-radio-button>
          <n-radio-button :value="5">★5</n-radio-button>
        </n-radio-group>
        <n-input
          v-model:value="notesHubQuery"
          size="small"
          clearable
          placeholder="搜索作品、作曲家、指挥或笔记关键词…"
          style="flex: 1; min-width: 200px"
          @keyup.enter="loadNotesHub"
          @clear="loadNotesHub"
        />
        <n-button size="small" secondary :loading="notesHubLoading" @click="loadNotesHub">刷新</n-button>
      </n-space>
      <n-spin :show="notesHubLoading">
        <div v-if="notesHubItems.length" style="display: flex; flex-direction: column; gap: 10px; max-height: 62vh; overflow-y: auto">
          <n-card v-for="item in notesHubItems" :key="`${item.workKey}|${item.recordingKey}`" size="small">
            <div style="display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap">
              <div style="flex: 1; min-width: 220px">
                <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                  <strong style="cursor: pointer" @click="jumpFromNotesHub(item.workKey)">
                    {{ item.workTitle || item.workKey }}
                  </strong>
                  <span v-if="item.rating" style="color: #e5b869">{{ "★".repeat(Math.min(5, item.rating)) }}</span>
                  <n-tag v-if="item.audioBadge" size="tiny" :bordered="false" :type="item.hiRes ? 'success' : 'default'">
                    {{ item.audioBadge }}
                  </n-tag>
                </div>
                <div style="font-size: 12px; opacity: 0.7; margin-top: 2px">
                  {{ [item.composer, item.performerLine, item.album, item.year].filter(Boolean).join(" · ") }}
                </div>
                <div v-if="item.note" class="perf-user-note">{{ item.note }}</div>
              </div>
              <n-space :size="6">
                <n-button size="tiny" secondary @click="jumpFromNotesHub(item.workKey)">查看作品</n-button>
              </n-space>
            </div>
          </n-card>
        </div>
        <n-empty v-else description="暂无匹配的听感笔记（可在作品详情的录音卡片上点击「📝 笔记」记录）" style="padding: 24px 0" />
      </n-spin>
    </n-modal>

    <!-- Admin Classical Guide Introductions Editor Modal -->
    <n-modal v-model:show="guideModalOpen" preset="card" :title="`📖 古典导览作品介绍管理（全局版本 r${guideGlobalRev}）`" style="width: min(880px, 95vw)">
      <n-space style="margin-bottom: 12px" align="center" wrap>
        <n-input
          v-model:value="guideQuery"
          size="small"
          clearable
          placeholder="搜索作曲家、作品名、编号（如 BWV 988 / Op. 67）…"
          style="flex: 1; min-width: 240px"
          @keyup.enter="loadGuideList"
          @clear="loadGuideList"
        />
        <n-button size="small" secondary :loading="guideLoading" @click="loadGuideList">查询</n-button>
      </n-space>
      <n-spin :show="guideLoading">
        <div v-if="guideEditing" style="margin-bottom: 14px">
          <n-card size="small" :title="`${guideEditing.composerName} · ${guideEditing.title} (${guideEditing.code})`">
            <template #header-extra>
              <n-tag size="tiny" type="info" :bordered="false">revision {{ guideEditing.revision }}</n-tag>
            </template>
            <div v-if="guideEditing.note" style="font-size: 12px; opacity: 0.76; margin-bottom: 8px">
              聆听提示（保留不覆盖）：{{ guideEditing.note }}
            </div>
            <n-input
              v-model:value="guideEditText"
              type="textarea"
              :rows="5"
              :maxlength="2000"
              show-count
              placeholder="输入作品背景与导览介绍（保存后网页与手机端刷新即生效，系统页可按 batchId 回滚）"
            />
            <n-space justify="end" style="margin-top: 10px">
              <n-button size="small" secondary @click="guideEditing = null">取消</n-button>
              <n-button size="small" type="primary" :loading="guideSaving" @click="saveGuideIntro">保存并生效</n-button>
            </n-space>
          </n-card>
        </div>
        <div style="display: flex; flex-direction: column; gap: 8px; max-height: 55vh; overflow-y: auto">
          <div
            v-for="item in guideItems"
            :key="`${item.composerKey}::${item.code}`"
            class="roam-card"
            style="display: flex; justify-content: space-between; align-items: flex-start; gap: 12px"
          >
            <div style="flex: 1; min-width: 0">
              <div style="font-size: 13px; font-weight: 600">
                {{ item.composerName }} · {{ item.title }}
                <n-tag size="tiny" :bordered="false" style="margin-left: 4px">{{ item.code }}</n-tag>
                <n-tag v-if="item.persisted" size="tiny" type="success" :bordered="false" style="margin-left: 4px">
                  在线 r{{ item.revision }}
                </n-tag>
              </div>
              <div style="font-size: 12px; opacity: 0.72; margin-top: 3px; line-height: 1.45">
                {{ item.introduction || "（暂无作品介绍）" }}
              </div>
            </div>
            <n-button size="tiny" secondary @click="startEditGuide(item)">编辑</n-button>
          </div>
          <n-empty v-if="!guideItems.length && !guideLoading" description="未找到匹配的导览作品" style="padding: 20px 0" />
        </div>
      </n-spin>
    </n-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from "vue";
import {
  NAlert,
  NButton,
  NCard,
  NDataTable,
  NEmpty,
  NInput,
  NModal,
  NRadioButton,
  NRadioGroup,
  NRate,
  NSelect,
  NSpace,
  NSpin,
  NTag,
  useMessage,
  type DataTableColumns,
} from "naive-ui";
import { callAdmin, callControl } from "../../api/client";
import { useAdminStore } from "../../stores/admin";
import { artworkUrl, usePlayerStore, type PlayerTrack } from "../../stores/player";
import { fmtTrackTime } from "../../utils/format";

interface CreditItem {
  key: string;
  name: string;
  role?: string;
}

interface ClassicalTrack extends PlayerTrack {
  movementLabel?: string;
  workTitle?: string;
  workKey?: string;
}

interface BookletItem {
  trackId: number;
  name: string;
  scope?: string;
  size?: number;
  url: string;
}

interface RelatedWorkItem {
  key: string;
  title: string;
  composer?: string;
  composerKey?: string;
  era?: string;
  form?: string;
  versionCount?: number;
  hiRes?: boolean;
  cover?: string;
}

interface RelatedWorks {
  sameComposer?: RelatedWorkItem[];
  samePerformer?: {
    performerKey: string;
    performerName: string;
    performerRole?: string;
    works: RelatedWorkItem[];
  } | null;
  samePeerTitle?: string;
  samePeer?: RelatedWorkItem[];
}

interface PerformanceItem {
  album?: string;
  albumKey?: string;
  recordingKey?: string;
  preferred?: boolean;
  rehearsal?: boolean;
  performerLine?: string;
  editionMeta?: string;
  label?: string;
  year?: string;
  audioBadge?: string;
  hiRes?: boolean;
  credits?: CreditItem[];
  cover?: string;
  duration?: number;
  userNote?: string;
  userRating?: number;
  booklets?: BookletItem[];
  tracks: ClassicalTrack[];
}

interface WorkSummary {
  key: string;
  title: string;
  composer?: string;
  composerKey?: string;
  era?: string;
  form?: string;
  label?: string;
  hiRes?: boolean;
  year?: string;
  performerLine?: string;
  preferredAlbumKey?: string;
  versionCount?: number;
  movementCount?: number;
  duration?: number;
}

interface AlbumDetailData {
  key: string;
  title: string;
  composer?: string;
  composers?: Array<{ key: string; name: string }>;
  credits?: CreditItem[];
  era?: string;
  label?: string;
  year?: string;
  audioBadge?: string;
  hiRes?: boolean;
  performerLine?: string;
  cover?: string;
  duration?: number;
  booklets?: BookletItem[];
  tracks: ClassicalTrack[];
}

interface GovProposal {
  id: number;
  sourceId: string;
  sourceName: string;
  title: string;
  artist: string;
  album: string;
  relPath: string;
  issues: string[];
  current: { composer: string; work: string; part: string };
  fields: Record<string, string>;
  expected: Record<string, string>;
  reasons: string[];
  ambiguousNote?: string;
}

interface GovIssueRow {
  id: number;
  sourceName: string;
  title: string;
  album: string;
  composer: string;
  work: string;
  issues: string[];
}

interface GovDirRow {
  sourceName: string;
  path: string;
  tracks: number;
  albums: number;
  composers: number;
  issues: string[];
}

const player = usePlayerStore();
const adminStore = useAdminStore();
const message = useMessage();

type ClsTab = "composers" | "albums" | "works" | "performers" | "governance";
const visibleTabs = computed(() => {
  const base: Array<{ key: ClsTab; label: string }> = [
    { key: "composers", label: "作曲家" },
    { key: "albums", label: "古典专辑" },
    { key: "works", label: "作品目录" },
    { key: "performers", label: "指挥与乐团" },
  ];
  if (adminStore.isAdmin) base.push({ key: "governance", label: "🛠️ 曲库治理" });
  return base;
});

const activeTab = ref<ClsTab>("composers");
const query = ref("");
const composerKey = ref("");
const performerKey = ref("");
const filterTitle = ref("");
const selectedEra = ref("");
const selectedForm = ref("");
const selectedLabel = ref<string | null>(null);
const hiResOnly = ref(false);
const multiOnly = ref(false);
const workSort = ref<"" | "title" | "versions" | "duration" | "preferred">("");
const loading = ref(false);

const workSortOptions = [
  { label: "默认排序", value: "" },
  { label: "版本最多在前", value: "versions" },
  { label: "首选录音在前", value: "preferred" },
  { label: "作品名称", value: "title" },
  { label: "时长从短到长", value: "duration" },
];

const stats = ref<{ works?: number; albums?: number; composers?: number; tracks?: number }>({});
const eraOrder = ref<string[]>([]);
const eraCounts = ref<Record<string, Record<string, number>>>({});
const formOrder = ref<string[]>([]);
const formCounts = ref<Record<string, Record<string, number>>>({});
const labelCounts = ref<Record<string, Array<{ name: string; count: number }>>>({});
const focusCounts = ref<{ hiRes?: Record<string, number>; multiOnly?: Record<string, number> }>({});

const composerProfile = ref<{
  key: string;
  name: string;
  era?: string;
  years?: string;
  cover?: string;
  workCount: number;
  albumCount: number;
  trackCount: number;
  multiVersionCount?: number;
  hiResCount?: number;
  topPerformers?: Array<{ key: string; name: string; workCount: number }>;
} | null>(null);

const performerProfile = ref<{
  key: string;
  name: string;
  role?: string;
  cover?: string;
  workCount: number;
  albumCount: number;
  trackCount: number;
  topComposers?: Array<{ key: string; name: string; workCount: number }>;
} | null>(null);

const composers = ref<Array<{ key: string; name: string; era?: string; workCount: number; trackCount: number; cover?: string }>>([]);
const albums = ref<
  Array<{
    key: string;
    title: string;
    composer?: string;
    performerLine?: string;
    label?: string;
    year?: string;
    audioBadge?: string;
    hiRes?: boolean;
    trackCount?: number;
    cover?: string;
  }>
>([]);
const performers = ref<Array<{ key: string; name: string; role?: string; workCount?: number; trackCount?: number; cover?: string }>>([]);
const works = ref<WorkSummary[]>([]);
const workDetail = ref<{
  key: string;
  title: string;
  composer?: string;
  composerKey?: string;
  era?: string;
  form?: string;
  performances: PerformanceItem[];
  related?: RelatedWorks | null;
} | null>(null);
const albumDetail = ref<AlbumDetailData | null>(null);
const perfSort = ref<"default" | "duration_asc" | "duration_desc" | "year_asc" | "year_desc" | "hires">("default");
const noteModalOpen = ref(false);
const editingNotePerf = ref<PerformanceItem | null>(null);
const noteFormText = ref("");
const noteFormRating = ref(0);
const savingNote = ref(false);
const bookletModalOpen = ref(false);
const activeBooklet = ref<BookletItem | null>(null);

interface NotesHubItem {
  workKey: string;
  recordingKey: string;
  note: string;
  rating: number;
  updatedAt?: number;
  workTitle?: string;
  composer?: string;
  performerLine?: string;
  album?: string;
  year?: string;
  audioBadge?: string;
  hiRes?: boolean;
}
const notesHubOpen = ref(false);
const notesHubLoading = ref(false);
const notesHubMinRating = ref(0);
const notesHubQuery = ref("");
const notesHubItems = ref<NotesHubItem[]>([]);

async function openNotesHub() {
  notesHubOpen.value = true;
  await loadNotesHub();
}

async function loadNotesHub() {
  notesHubLoading.value = true;
  try {
    const res = await callControl<{ items?: NotesHubItem[] }>("library", {
      action: "classical-notes-list",
      minRating: notesHubMinRating.value,
      query: notesHubQuery.value.trim(),
    });
    notesHubItems.value = res.items || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载听感笔记失败");
  } finally {
    notesHubLoading.value = false;
  }
}

async function jumpFromNotesHub(workKey: string) {
  notesHubOpen.value = false;
  await openWork(workKey);
}

interface GuideEntryItem {
  composerKey: string;
  composerName: string;
  code: string;
  title: string;
  note?: string;
  introduction?: string;
  persisted?: boolean;
  revision: number;
}
const guideModalOpen = ref(false);
const guideLoading = ref(false);
const guideSaving = ref(false);
const guideQuery = ref("");
const guideGlobalRev = ref(0);
const guideItems = ref<GuideEntryItem[]>([]);
const guideEditing = ref<GuideEntryItem | null>(null);
const guideEditText = ref("");

async function openGuideEditor() {
  guideModalOpen.value = true;
  guideEditing.value = null;
  await loadGuideList();
}

async function loadGuideList() {
  guideLoading.value = true;
  try {
    const res = await callAdmin<{ guideRevision?: number; items?: GuideEntryItem[] }>("classical-guide-list", {
      query: guideQuery.value.trim(),
      limit: 160,
    });
    guideGlobalRev.value = Number(res.guideRevision || 0);
    guideItems.value = res.items || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载古典导览列表失败");
  } finally {
    guideLoading.value = false;
  }
}

function startEditGuide(item: GuideEntryItem) {
  guideEditing.value = item;
  guideEditText.value = item.introduction || "";
}

async function saveGuideIntro() {
  if (!guideEditing.value) return;
  const intro = guideEditText.value.trim();
  if (!intro) {
    message.warning("作品介绍不能为空");
    return;
  }
  guideSaving.value = true;
  try {
    const res = await callAdmin<{ batchId?: string; guideRevision?: number }>("classical-guide-save", {
      composerKey: guideEditing.value.composerKey,
      code: guideEditing.value.code,
      introduction: intro,
      expectedRevision: guideEditing.value.revision,
    });
    message.success(`已保存并生效（批次 ${res.batchId || ""}）`);
    guideEditing.value = null;
    await loadGuideList();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  } finally {
    guideSaving.value = false;
  }
}

const activeBookletUrl = computed(() => {
  if (!activeBooklet.value?.url) return "";
  const tok = localStorage.getItem("web_player_auth_token") || localStorage.getItem("tidal_admin_token") || "";
  const sep = activeBooklet.value.url.includes("?") ? "&" : "?";
  return tok ? `${activeBooklet.value.url}${sep}token=${encodeURIComponent(tok)}` : activeBooklet.value.url;
});

function perfYearNum(p: PerformanceItem): number {
  const m = String(p.year || p.editionMeta || "").match(/\b(19\d{2}|20\d{2})\b/);
  return m ? Number(m[1]) : 0;
}

function perfAudioRank(p: PerformanceItem): number {
  const b = String(p.audioBadge || "").toUpperCase();
  if (b.includes("DSD")) return 500000;
  const r = b.match(/(\d+(?:\.\d+)?)\s*KHZ/);
  const bit = b.match(/(\d+)\s*-?BIT/);
  const sr = r ? Math.round(parseFloat(r[1]) * 1000) : 0;
  const bd = bit ? parseInt(bit[1], 10) : 16;
  return (p.hiRes ? 100000 : 0) + bd * 1000 + Math.floor(sr / 100);
}

const sortedPerformances = computed(() => {
  const list = workDetail.value?.performances ? [...workDetail.value.performances] : [];
  if (perfSort.value === "default") return list;
  const prefTie = (a: PerformanceItem, b: PerformanceItem) => (b.preferred ? 1 : 0) - (a.preferred ? 1 : 0);
  if (perfSort.value === "duration_asc") {
    list.sort((a, b) => (a.duration || 1e9) - (b.duration || 1e9) || prefTie(a, b));
  } else if (perfSort.value === "duration_desc") {
    list.sort((a, b) => (b.duration || 0) - (a.duration || 0) || prefTie(a, b));
  } else if (perfSort.value === "year_asc") {
    list.sort((a, b) => (perfYearNum(a) || 9999) - (perfYearNum(b) || 9999) || prefTie(a, b));
  } else if (perfSort.value === "year_desc") {
    list.sort((a, b) => perfYearNum(b) - perfYearNum(a) || prefTie(a, b));
  } else if (perfSort.value === "hires") {
    list.sort((a, b) => perfAudioRank(b) - perfAudioRank(a) || prefTie(a, b));
  }
  return list;
});

function extractSection(t: ClassicalTrack): string {
  for (const raw of [t.title, t.movementLabel]) {
    const s = String(raw || "");
    const mAct = s.match(/\b(?:Act|Akt|Atto|Tableau)\s+([IVX]+|\d+)\b/i);
    if (mAct) return "Act " + mAct[1].toUpperCase();
    const mCn = s.match(/第\s*([一二三四五六七八九十\d]+)\s*幕/);
    if (mCn) return "第" + mCn[1] + "幕";
    const mBook = s.match(/\b(?:Book|Part|Parte|Teil)\s+([IVX]+|\d+)\b/i);
    if (mBook) return mBook[0].replace(/\s+/g, " ");
  }
  return "";
}

function sectionHeaderAt(tracks: ClassicalTrack[], idx: number): string {
  const labels = tracks.map(extractSection);
  const uniq = new Set(labels.filter(Boolean));
  if (uniq.size < 2) return "";
  const cur = labels[idx];
  if (!cur) return "";
  if (idx === 0 || labels[idx - 1] !== cur) return cur;
  return "";
}

function openNoteEditor(perf: PerformanceItem) {
  editingNotePerf.value = perf;
  noteFormText.value = perf.userNote || "";
  noteFormRating.value = Number(perf.userRating || 0);
  noteModalOpen.value = true;
}

async function saveRecordingNote(clear: boolean) {
  if (!workDetail.value || !editingNotePerf.value) return;
  savingNote.value = true;
  try {
    const note = clear ? "" : noteFormText.value.trim();
    const rating = clear ? 0 : noteFormRating.value;
    const res = await callControl<{ note?: string; rating?: number }>("library", {
      action: "classical-recording-note",
      workKey: workDetail.value.key,
      recordingKey: editingNotePerf.value.recordingKey || editingNotePerf.value.albumKey || "",
      note,
      rating,
    });
    editingNotePerf.value.userNote = res.note || "";
    editingNotePerf.value.userRating = Number(res.rating || 0);
    noteModalOpen.value = false;
    message.success(clear ? "已清除听感笔记" : "已保存听感笔记");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存听感笔记失败");
  } finally {
    savingNote.value = false;
  }
}

function openBooklet(bk: BookletItem) {
  activeBooklet.value = bk;
  bookletModalOpen.value = true;
}

// Governance state
const govMode = ref<"suggest" | "audit" | "dirs">("suggest");
const govQuery = ref("");
const govIssue = ref("all");
const govDirIssue = ref("all");
const govLoading = ref(false);
const govApplying = ref(false);
const govSummary = ref({ tracks: 0, albums: 0, composers: 0, missingComposer: 0, genericComposer: 0, missingWork: 0, missingAlbum: 0 });
const govProposals = ref<GovProposal[]>([]);
const govProposalTotal = ref(0);
const govAmbiguousCount = ref(0);
const selectedProposalIds = ref<number[]>([]);
const govIssues = ref<GovIssueRow[]>([]);
const govDirs = ref<GovDirRow[]>([]);

const govIssueOptions = [
  { label: "全部问题", value: "all" },
  { label: "缺作曲家", value: "missingComposer" },
  { label: "作曲家待核对", value: "genericComposer" },
  { label: "缺作品名", value: "missingWork" },
  { label: "缺专辑名", value: "missingAlbum" },
];
const govDirIssueOptions = [
  { label: "全部目录", value: "all" },
  { label: "多专辑标签", value: "mixedAlbums" },
  { label: "多作曲家标签", value: "mixedComposers" },
  { label: "缺作曲家", value: "missingComposer" },
  { label: "作曲家待核对", value: "genericComposer" },
  { label: "含 CUE", value: "cue" },
];

const ISSUE_LABELS: Record<string, string> = {
  missingComposer: "缺作曲家",
  genericComposer: "待核对作曲家",
  missingWork: "缺作品名",
  missingAlbum: "缺专辑名",
  mixedAlbums: "多专辑",
  mixedComposers: "多作曲家",
  cue: "CUE",
  root: "根目录",
};

const proposalColumns: DataTableColumns<GovProposal> = [
  { type: "selection" },
  { title: "曲目 / 专辑", key: "title", render: (r) => h("div", [h("div", { style: "font-weight:600" }, r.title), h("div", { class: "sub" }, `${r.album} · ${r.sourceName}`)]) },
  {
    title: "建议补全字段",
    key: "fields",
    render: (r) =>
      h(
        NSpace,
        { size: 4, wrap: true },
        () => Object.entries(r.fields).map(([k, v]) => h(NTag, { size: "tiny", type: "success", bordered: false }, { default: () => `${k}: ${v}` }))
      ),
  },
  { title: "依据", key: "reasons", width: 220, render: (r) => r.reasons.join("；") },
];

const auditColumns: DataTableColumns<GovIssueRow> = [
  { title: "曲目", key: "title" },
  { title: "专辑", key: "album" },
  { title: "作曲家", key: "composer", width: 150, render: (r) => r.composer || "—" },
  { title: "作品", key: "work", width: 180, render: (r) => r.work || "—" },
  {
    title: "问题",
    key: "issues",
    width: 180,
    render: (r) =>
      h(
        NSpace,
        { size: 4, wrap: true },
        () => r.issues.map((i) => h(NTag, { size: "tiny", type: "warning", bordered: false }, { default: () => ISSUE_LABELS[i] || i }))
      ),
  },
];

const dirColumns: DataTableColumns<GovDirRow> = [
  { title: "存储源", key: "sourceName", width: 130 },
  { title: "目录路径", key: "path", render: (r) => r.path || "(根目录)" },
  { title: "轨数", key: "tracks", width: 70 },
  { title: "专辑数", key: "albums", width: 75 },
  {
    title: "特征",
    key: "issues",
    width: 200,
    render: (r) =>
      h(
        NSpace,
        { size: 4, wrap: true },
        () => r.issues.map((i) => h(NTag, { size: "tiny", type: "warning", bordered: false }, { default: () => ISSUE_LABELS[i] || i }))
      ),
  },
];

const focusDimension = computed(() => {
  if (filterTitle.value || activeTab.value === "works") return "works";
  if (activeTab.value === "albums") return "albums";
  return "composers";
});

const eraChips = computed(() => {
  const counts = eraCounts.value[focusDimension.value] || {};
  return eraOrder.value.map((name) => ({ name, count: counts[name] || 0 })).filter((x) => x.count > 0 || selectedEra.value === x.name);
});

const formChips = computed(() => {
  const counts = formCounts.value[focusDimension.value] || {};
  return formOrder.value.map((name) => ({ name, count: counts[name] || 0 })).filter((x) => x.count > 0 || selectedForm.value === x.name);
});

const labelOptions = computed(() => {
  const list = labelCounts.value[focusDimension.value] || [];
  return list.map((l) => ({ label: `${l.name} (${l.count})`, value: l.name }));
});

const focusHiResCount = computed(() => focusCounts.value.hiRes?.[focusDimension.value] || 0);
const focusMultiCount = computed(() => focusCounts.value.multiOnly?.works || 0);
const hasActiveFocus = computed(() => Boolean(selectedEra.value || selectedForm.value || selectedLabel.value || hiResOnly.value || multiOnly.value || query.value.trim()));

const sortedWorks = computed(() => {
  const rows = [...works.value];
  switch (workSort.value) {
    case "title":
      return rows.sort((a, b) => a.title.localeCompare(b.title, "zh-CN", { numeric: true }));
    case "versions":
      return rows.sort((a, b) => (b.versionCount || 0) - (a.versionCount || 0));
    case "preferred":
      return rows.sort((a, b) => Number(Boolean(b.preferredAlbumKey)) - Number(Boolean(a.preferredAlbumKey)));
    case "duration":
      return rows.sort((a, b) => (a.duration || Infinity) - (b.duration || Infinity));
    default:
      return rows;
  }
});

const albumWorkGroups = computed(() => {
  if (!albumDetail.value) return [];
  const groups: Array<{ workTitle: string; workKey: string; startIndex: number; items: Array<{ albumIndex: number; track: ClassicalTrack }> }> = [];
  albumDetail.value.tracks.forEach((track, albumIndex) => {
    const wt = track.workTitle || "";
    const wk = track.workKey || "";
    const last = groups[groups.length - 1];
    if (last && last.workTitle === wt && last.workKey === wk) {
      last.items.push({ albumIndex, track });
    } else {
      groups.push({ workTitle: wt, workKey: wk, startIndex: albumIndex, items: [{ albumIndex, track }] });
    }
  });
  return groups;
});

const statsSummary = computed(() => {
  const s = stats.value;
  return (
    [
      s.works ? `${s.works} 部作品` : "",
      s.albums ? `${s.albums} 张专辑` : "",
      s.composers ? `${s.composers} 位作曲家` : "",
      s.tracks ? `${s.tracks} 个乐章` : "",
    ]
      .filter(Boolean)
      .join(" · ") || "四维古典音乐馆"
  );
});

const headerTitle = computed(() => {
  if (workDetail.value) return workDetail.value.title;
  if (albumDetail.value) return albumDetail.value.title;
  return "🎻 古典音乐馆";
});

const headerSubtitle = computed(() => {
  if (workDetail.value) return `${workDetail.value.composer || ""} · ${workDetail.value.performances.length} 个演绎版本`;
  if (albumDetail.value) return `${albumDetail.value.composer || albumDetail.value.performerLine || "古典专辑"} · ${albumDetail.value.tracks.length} 个乐章`;
  return statsSummary.value;
});

function selectTab(k: ClsTab) {
  activeTab.value = k;
  composerKey.value = "";
  performerKey.value = "";
  filterTitle.value = "";
  composerProfile.value = null;
  performerProfile.value = null;
  workDetail.value = null;
  albumDetail.value = null;
  if (k === "governance") {
    void loadGovernance();
  } else {
    void loadHall();
  }
}

function goBack() {
  if (workDetail.value) {
    workDetail.value = null;
    return;
  }
  if (albumDetail.value) {
    albumDetail.value = null;
    return;
  }
  composerKey.value = "";
  performerKey.value = "";
  filterTitle.value = "";
  composerProfile.value = null;
  performerProfile.value = null;
  void loadHall();
}

function selectEra(v: string) {
  selectedEra.value = v;
  void loadHall();
}

function selectForm(v: string) {
  selectedForm.value = v;
  void loadHall();
}

function toggleHiRes() {
  hiResOnly.value = !hiResOnly.value;
  void loadHall();
}

function toggleMultiOnly() {
  multiOnly.value = !multiOnly.value;
  void loadHall();
}

function clearFocus() {
  selectedEra.value = "";
  selectedForm.value = "";
  selectedLabel.value = null;
  hiResOnly.value = false;
  multiOnly.value = false;
  query.value = "";
  void loadHall();
}

async function loadHall() {
  if (activeTab.value === "governance") return;
  loading.value = true;
  try {
    const res = await callControl<Record<string, unknown>>("library", {
      action: "classical",
      tab: activeTab.value,
      compact: true,
      composerKey: composerKey.value,
      performerKey: performerKey.value,
      era: selectedEra.value,
      form: selectedForm.value,
      label: selectedLabel.value || "",
      hiRes: hiResOnly.value,
      multiOnly: multiOnly.value,
      query: query.value.trim(),
    });
    stats.value = (res.stats as typeof stats.value) || {};
    filterTitle.value = String(res.filterTitle || "");
    eraOrder.value = (res.eraOrder as string[]) || [];
    eraCounts.value = (res.eraCounts as typeof eraCounts.value) || {};
    formOrder.value = (res.formOrder as string[]) || [];
    formCounts.value = (res.formCounts as typeof formCounts.value) || {};
    labelCounts.value = (res.labelCounts as typeof labelCounts.value) || {};
    focusCounts.value = (res.focusCounts as typeof focusCounts.value) || {};
    composerProfile.value = (res.composerProfile as typeof composerProfile.value) || null;
    performerProfile.value = (res.performerProfile as typeof performerProfile.value) || null;
    composers.value = (res.composers as typeof composers.value) || [];
    albums.value = (res.albums as typeof albums.value) || [];
    performers.value = (res.performers as typeof performers.value) || [];
    works.value = (res.works as WorkSummary[]) || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载古典馆失败");
  } finally {
    loading.value = false;
  }
}

function openComposer(c: { key: string }) {
  workDetail.value = null;
  albumDetail.value = null;
  composerKey.value = c.key;
  performerKey.value = "";
  activeTab.value = "works";
  void loadHall();
}

function openPerformer(p: { key: string }) {
  workDetail.value = null;
  albumDetail.value = null;
  performerKey.value = p.key;
  composerKey.value = "";
  activeTab.value = "works";
  void loadHall();
}

function jumpToComposer(key: string) {
  openComposer({ key });
}

function jumpToPerformer(key: string) {
  openPerformer({ key });
}

async function openWork(workKey: string) {
  loading.value = true;
  try {
    const res = await callControl<{
      key?: string;
      title: string;
      composer?: string;
      composerKey?: string;
      era?: string;
      form?: string;
      performances?: PerformanceItem[];
      related?: RelatedWorks | null;
    }>("library", {
      action: "classical",
      workKey,
    });
    albumDetail.value = null;
    perfSort.value = "default";
    workDetail.value = {
      key: res.key || workKey,
      title: res.title || "古典作品",
      composer: res.composer || "",
      composerKey: res.composerKey || "",
      era: res.era || "",
      form: res.form || "",
      performances: res.performances || [],
      related: res.related || null,
    };
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取作品演绎失败");
  } finally {
    loading.value = false;
  }
}

async function togglePreferred(perf: PerformanceItem) {
  if (!workDetail.value) return;
  const nextKey = perf.preferred ? "" : perf.recordingKey || perf.albumKey || "";
  try {
    await callControl("library", {
      action: "classical-prefer",
      workKey: workDetail.value.key,
      recordingKey: nextKey,
      albumKey: nextKey,
    });
    message.success(nextKey ? "已设为该作品首选录音" : "已取消首选录音标记");
    await openWork(workDetail.value.key);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "设置首选录音失败");
  }
}

async function openAlbum(al: { key: string; title: string }) {
  loading.value = true;
  try {
    const res = await callControl<AlbumDetailData>("library", {
      action: "classical",
      albumKey: al.key || al.title,
    });
    workDetail.value = null;
    albumDetail.value = {
      ...res,
      key: res.key || al.key,
      title: res.title || al.title,
      tracks: res.tracks || [],
    };
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取古典专辑失败");
  } finally {
    loading.value = false;
  }
}

async function switchEditionAB(targetPerf: PerformanceItem, editionNum: number) {
  if (!workDetail.value || !targetPerf.tracks.length) return;
  let movIdx = 0;
  let posSec = 0;
  const cur = player.currentTrack;
  if (cur) {
    for (const p of workDetail.value.performances) {
      const hit = p.tracks.findIndex((t) => t.id === cur.id);
      if (hit >= 0) {
        movIdx = Math.min(hit, targetPerf.tracks.length - 1);
        posSec = Math.max(0, player.currentTime);
        break;
      }
    }
  }
  await player.playTracks(targetPerf.tracks, movIdx, false, posSec);
  message.success(`A/B 瞬切至版本 ${editionNum} · 第 ${movIdx + 1} 乐章 (${fmtTrackTime(posSec)})`);
}

async function loadGovernance() {
  govLoading.value = true;
  try {
    const auditRes = await callAdmin<{ summary: typeof govSummary.value; issues: GovIssueRow[] }>("classical-governance-audit", {
      issue: govMode.value === "audit" ? govIssue.value : "all",
      query: govMode.value === "audit" ? govQuery.value.trim() : "",
      limit: 60,
    });
    govSummary.value = auditRes.summary || govSummary.value;
    if (govMode.value === "audit") {
      govIssues.value = auditRes.issues || [];
    } else if (govMode.value === "suggest") {
      const sugRes = await callAdmin<{ proposals: GovProposal[]; total: number; ambiguousCount: number }>("classical-governance-suggest", {
        issue: govIssue.value === "missingAlbum" ? "all" : govIssue.value,
        query: govQuery.value.trim(),
        limit: 50,
      });
      govProposals.value = sugRes.proposals || [];
      govProposalTotal.value = sugRes.total || 0;
      govAmbiguousCount.value = sugRes.ambiguousCount || 0;
      selectedProposalIds.value = govProposals.value.map((p) => p.id);
    } else {
      const dirRes = await callAdmin<{ directories: GovDirRow[] }>("classical-directory-preview", {
        issue: govDirIssue.value,
        query: govQuery.value.trim(),
        limit: 60,
      });
      govDirs.value = dirRes.directories || [];
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载古典库治理数据失败");
  } finally {
    govLoading.value = false;
  }
}

async function applySelectedProposals() {
  const picked = govProposals.value.filter((p) => selectedProposalIds.value.includes(p.id));
  if (!picked.length) return;
  govApplying.value = true;
  try {
    const items = picked.map((p) => ({
      id: p.id,
      sourceId: p.sourceId,
      fields: p.fields,
      expected: p.expected,
    }));
    const res = await callAdmin<{ updated: number; batchId?: string }>("classical-governance-apply", { items });
    message.success(
      `已安全更新 ${res.updated} 条古典索引${res.batchId ? `（回滚批次 ${res.batchId}）` : ""}`
    );
    await loadGovernance();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "应用古典索引修订失败");
  } finally {
    govApplying.value = false;
  }
}

onMounted(() => {
  void loadHall();
});
</script>

<style scoped>
.focus-bar {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  margin-bottom: 14px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
}
.focus-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}
.focus-label {
  font-size: 12px;
  opacity: 0.65;
  flex: none;
  line-height: 24px;
}
.profile-head {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  flex-wrap: wrap;
}
.profile-sub {
  font-size: 12.5px;
  opacity: 0.72;
  margin-top: 4px;
}
.card-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(164px, 1fr));
  gap: 18px;
}
.cls-card {
  cursor: pointer;
  transition: transform 0.2s ease;
}
.cls-card:hover {
  transform: translateY(-3px);
}
.cls-cover {
  position: relative;
  width: 100%;
  aspect-ratio: 1 / 1;
  border-radius: 12px;
  overflow: hidden;
  background: rgba(128, 128, 128, 0.14);
  margin-bottom: 8px;
}
.cls-cover.round,
.perf-cover.round {
  border-radius: 999px;
}
.cls-cover img,
.perf-cover img,
.album-hero-cover img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.badge-pill {
  position: absolute;
  right: 8px;
  bottom: 8px;
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 600;
  background: rgba(0, 0, 0, 0.68);
  color: #fff;
}
.badge-pill.hires {
  background: rgba(212, 163, 89, 0.92);
  color: #161616;
}
.cover-fallback {
  width: 100%;
  height: 100%;
  display: grid;
  place-items: center;
  font-size: 36px;
  opacity: 0.45;
}
.cls-title {
  font-size: 13.5px;
  font-weight: 650;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.cls-sub,
.sub {
  font-size: 12px;
  opacity: 0.65;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.works-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.editions-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.work-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 14px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
  cursor: pointer;
}
.work-row:hover {
  background: rgba(229, 184, 105, 0.12);
}
.preferred-card {
  border-color: rgba(229, 184, 105, 0.45);
}
.perf-head {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.perf-cover {
  width: 64px;
  height: 64px;
  border-radius: 10px;
  overflow: hidden;
  background: rgba(128, 128, 128, 0.14);
  flex: none;
}
.album-hero-cover {
  width: 108px;
  height: 108px;
  border-radius: 12px;
  overflow: hidden;
  background: rgba(128, 128, 128, 0.14);
  flex: none;
}
.move-list {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.move-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 7px 10px;
  border-radius: 8px;
  cursor: pointer;
  font-size: 13px;
}
.move-row:hover {
  background: rgba(128, 128, 128, 0.09);
}
.move-row.playing {
  background: rgba(229, 184, 105, 0.14);
  color: #e5b869;
  font-weight: 600;
}
.gov-summary-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 10px;
}
.gov-stat-num {
  font-size: 22px;
  font-weight: 750;
}
.gov-stat-num.warn {
  color: #e5b869;
}
.gov-stat-lbl {
  font-size: 12px;
  opacity: 0.68;
  margin-top: 2px;
}
.perf-user-note {
  margin-top: 8px;
  padding: 6px 10px;
  border-radius: 6px;
  background: rgba(229, 184, 105, 0.12);
  border-left: 3px solid #e5b869;
  font-size: 12.5px;
  line-height: 1.5;
}
.move-sec-head {
  margin: 8px 0 3px;
  padding: 3px 9px;
  border-radius: 5px;
  background: rgba(229, 184, 105, 0.12);
  color: #e5b869;
  font-size: 11.5px;
  font-weight: 700;
}
.roam-sub-title {
  font-size: 12px;
  font-weight: 650;
  opacity: 0.72;
  margin-bottom: 8px;
}
.roam-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 8px;
}
.roam-card {
  padding: 9px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.08);
  cursor: pointer;
  transition: background 0.15s;
}
.roam-card:hover {
  background: rgba(229, 184, 105, 0.14);
}
</style>
