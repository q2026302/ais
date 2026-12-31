<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Close, Search } from '@element-plus/icons-vue'
import {
  useSearchStore,
  type SearchItem,
  type SearchKind,
  type SearchSort,
  type SearchTimeRange,
} from '@/stores/search'
import { useSessionStore } from '@/stores/session'
import { formatDateTime } from '@/utils/dateTime'

const PAGE_LIMIT = 20
const MAX_QUERY_LENGTH = 100
const TIME_RANGES: Array<{ label: string; value: SearchTimeRange }> = [
  { label: '全部', value: 'all' },
  { label: '今天', value: 'today' },
  { label: '7 天内', value: '7d' },
  { label: '30 天内', value: '30d' },
]
const SORTS: Array<{ label: string; value: SearchSort }> = [
  { label: '相关度', value: 'relevance' },
  { label: '最新', value: 'newest' },
]
const TABS: Array<{ label: string; value: SearchKind }> = [
  { label: '图片', value: 'image' },
  { label: '消息', value: 'message' },
  { label: '会话', value: 'session' },
]

interface SearchState {
  items: SearchItem[]
  total: number
  loading: boolean
  loadingMore: boolean
  error: string
  initialized: boolean
}

function createSearchState(): SearchState {
  return {
    items: [],
    total: 0,
    loading: false,
    loadingMore: false,
    error: '',
    initialized: false,
  }
}

const searchStore = useSearchStore()
const sessionStore = useSessionStore()
const router = useRouter()
const route = useRoute()

const searchInputRef = ref<{ focus: () => void } | null>(null)
const activeTab = ref<SearchKind>('image')
const timeRange = ref<SearchTimeRange>('all')
const sort = ref<SearchSort>('relevance')
const favoriteOnly = ref(false)
const states = ref<Record<SearchKind, SearchState>>({
  image: createSearchState(),
  message: createSearchState(),
  session: createSearchState(),
})

let debounceTimer: ReturnType<typeof setTimeout> | null = null
let searchGeneration = 0
let activeController: AbortController | null = null
const tabControllers: Partial<Record<SearchKind, AbortController>> = {}

const dialogVisible = computed({
  get: () => searchStore.isOpen,
  set: (visible: boolean) => {
    if (!visible) searchStore.close()
  },
})
const activeState = computed(() => states.value[activeTab.value])
const trimmedQuery = computed(() => searchStore.query.trim())
const queryTooLong = computed(() => trimmedQuery.value.length > MAX_QUERY_LENGTH)
const hasMore = computed(() => activeState.value.items.length < activeState.value.total)

function escapeHtml(value: string): string {
  return value
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;')
}

function escapeRegExp(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

function highlight(value: string | null | undefined): string {
  const text = value || ''
  const query = trimmedQuery.value
  if (!text || !query) return escapeHtml(text)
  const pattern = new RegExp(escapeRegExp(query), 'gi')
  let html = ''
  let lastIndex = 0
  for (const match of text.matchAll(pattern)) {
    const index = match.index ?? 0
    html += escapeHtml(text.slice(lastIndex, index))
    html += `<mark>${escapeHtml(match[0])}</mark>`
    lastIndex = index + match[0].length
  }
  return html + escapeHtml(text.slice(lastIndex))
}

function localDateTimeString(date: Date): string {
  const pad = (value: number) => String(value).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function rangeFrom(): string | undefined {
  if (timeRange.value === 'all') return undefined
  const now = new Date()
  if (timeRange.value === 'today') {
    return localDateTimeString(new Date(now.getFullYear(), now.getMonth(), now.getDate()))
  }
  const days = timeRange.value === '7d' ? 7 : 30
  return localDateTimeString(new Date(now.getTime() - days * 24 * 60 * 60 * 1000))
}

function cancelRequest(kind?: SearchKind) {
  if (kind) {
    tabControllers[kind]?.abort()
    delete tabControllers[kind]
    return
  }
  activeController?.abort()
  activeController = null
  for (const tab of TABS) {
    tabControllers[tab.value]?.abort()
    delete tabControllers[tab.value]
  }
}

function invalidateOtherTabs(current: SearchKind) {
  for (const tab of TABS) {
    if (tab.value === current) continue
    tabControllers[tab.value]?.abort()
    delete tabControllers[tab.value]
    states.value[tab.value] = createSearchState()
  }
}

async function runSearch(kind: SearchKind, append = false, resetOtherTabs = false) {
  const query = trimmedQuery.value
  if (!query || queryTooLong.value) {
    cancelRequest(kind)
    states.value[kind] = createSearchState()
    return
  }

  const state = states.value[kind]
  if (append && (state.loading || state.loadingMore || state.items.length >= state.total)) return

  const offset = append ? state.items.length : 0
  if (!append && resetOtherTabs) invalidateOtherTabs(kind)
  tabControllers[kind]?.abort()

  const controller = new AbortController()
  tabControllers[kind] = controller
  if (kind === activeTab.value) activeController = controller

  if (append) {
    state.loadingMore = true
  } else {
    state.loading = true
    state.loadingMore = false
    state.error = ''
  }

  const generation = searchGeneration
  try {
    const response = await searchStore.search({
      q: query,
      type: kind,
      from: rangeFrom(),
      sort: sort.value,
      favorite: kind === 'image' && favoriteOnly.value ? true : undefined,
      limit: PAGE_LIMIT,
      offset,
    }, controller.signal)
    if (generation !== searchGeneration || tabControllers[kind] !== controller) return

    state.items = append ? [...state.items, ...response.items] : response.items
    state.total = Number(response.total) || 0
    state.initialized = true
    state.error = ''
  } catch (error: unknown) {
    if (controller.signal.aborted) return
    if (generation !== searchGeneration || tabControllers[kind] !== controller) return
    state.error = error instanceof Error && error.message ? error.message : '搜索请求失败，请稍后重试'
    state.initialized = true
  } finally {
    if (tabControllers[kind] === controller) {
      delete tabControllers[kind]
      if (activeController === controller) activeController = null
    }
    if (generation === searchGeneration) {
      state.loading = false
      state.loadingMore = false
    }
  }
}

function searchActiveTab() {
  searchGeneration += 1
  void runSearch(activeTab.value, false, true)
}

function scheduleSearch() {
  if (debounceTimer) clearTimeout(debounceTimer)
  debounceTimer = null
  const query = trimmedQuery.value

  if (!query || queryTooLong.value) {
    searchGeneration += 1
    cancelRequest()
    states.value = {
      image: createSearchState(),
      message: createSearchState(),
      session: createSearchState(),
    }
    return
  }

  debounceTimer = setTimeout(() => {
    debounceTimer = null
    searchActiveTab()
  }, 250)
}

function filterChanged() {
  cancelRequest()
  searchGeneration += 1
  states.value = {
    image: createSearchState(),
    message: createSearchState(),
    session: createSearchState(),
  }
  if (trimmedQuery.value && !queryTooLong.value) void runSearch(activeTab.value)
}

function loadMore() {
  void runSearch(activeTab.value, true)
}

function closeDialog() {
  searchStore.close()
}

function imageSource(item: SearchItem): string {
  return item.thumbnailUrl || item.imageUrl || ''
}

function imageAlt(item: SearchItem): string {
  return item.snippet || item.drawPrompt || item.content || '搜索结果图片'
}

function itemKey(item: SearchItem): string {
  return `${item.kind}-${item.messageId ?? item.sessionId ?? item.createdAt ?? item.title ?? ''}`
}

function actorLabel(item: SearchItem): string {
  return item.role === 'USER' ? '我' : 'AI'
}

function formatDate(value: string | null | undefined): string {
  return formatDateTime(value, '—')
}

async function openMobileChat(sessionId: number, messageId: number) {
  const routeName = `${route.meta.mobileEntry || 'mobile'}-chat`
  if (route.name === routeName && Number(route.params.id) === sessionId) {
    searchStore.close()
    sessionStore.requestMessageFocus(messageId)
    return
  }
  await router.push({
    name: routeName,
    params: { id: sessionId },
    query: { focusMessageId: String(messageId) },
  })
}

async function openSession(sessionId: number, messageId?: number | null) {
  searchStore.close()

  if (route.meta.mobileEntry) {
    if (messageId != null) {
      await openMobileChat(sessionId, messageId)
      return
    }
    await router.push({ name: `${route.meta.mobileEntry || 'mobile'}-chat`, params: { id: sessionId } })
    return
  }

  void sessionStore.selectSession(sessionId).then(() => {
    if (messageId != null) sessionStore.requestMessageFocus(messageId)
  })
}

function handleResult(item: SearchItem) {
  if (item.sessionId == null) return
  void openSession(item.sessionId, item.messageId)
}

function handleTabClick(kind: SearchKind) {
  if (activeTab.value === kind) return
  searchGeneration += 1
  activeController?.abort()
  activeController = null
  cancelRequest(activeTab.value)
  activeTab.value = kind
  if (trimmedQuery.value && !queryTooLong.value) {
    const state = states.value[kind]
    if (!state.initialized || state.error) void runSearch(kind)
  }
}

watch(() => searchStore.isOpen, async (open) => {
  if (open) {
    await nextTick()
    searchInputRef.value?.focus()
    if (trimmedQuery.value && !states.value[activeTab.value].initialized) searchActiveTab()
    return
  }
  if (debounceTimer) clearTimeout(debounceTimer)
  debounceTimer = null
  cancelRequest()
})

watch(() => searchStore.query, () => {
  if (searchStore.isOpen) scheduleSearch()
})

watch([timeRange, sort], () => {
  if (searchStore.isOpen) filterChanged()
})

watch(favoriteOnly, () => {
  if (searchStore.isOpen && activeTab.value === 'image') filterChanged()
})

onBeforeUnmount(() => {
  if (debounceTimer) clearTimeout(debounceTimer)
  cancelRequest()
})
</script>

<template>
  <el-dialog
    v-model="dialogVisible"
    class="search-dialog"
    modal-class="search-dialog-overlay"
    width="min(920px, calc(100vw - 32px))"
    :show-close="false"
    destroy-on-close
    append-to-body
  >
    <template #header="{ close }">
      <div class="search-header">
        <el-input
          ref="searchInputRef"
          v-model="searchStore.query"
          class="search-input"
          size="large"
          clearable
          autofocus
          maxlength="100"
          placeholder="搜索消息、提示词、图片…"
          :prefix-icon="Search"
          @keydown.esc="close"
        />
        <el-button
          class="close-button"
          :icon="Close"
          circle
          text
          aria-label="关闭搜索"
          title="关闭搜索"
          @click="closeDialog"
        />
      </div>
    </template>

    <div class="search-tabs" role="tablist" aria-label="搜索类型">
      <button
        v-for="tab in TABS"
        :key="tab.value"
        type="button"
        role="tab"
        class="search-tab"
        :class="{ active: activeTab === tab.value }"
        :aria-selected="activeTab === tab.value"
        @click="handleTabClick(tab.value)"
      >
        <span>{{ tab.label }}</span>
        <em>{{ states[tab.value].total }}</em>
      </button>
    </div>

    <div class="search-filters">
      <el-radio-group v-model="timeRange" size="small">
        <el-radio-button
          v-for="option in TIME_RANGES"
          :key="option.value"
          :value="option.value"
        >
          {{ option.label }}
        </el-radio-button>
      </el-radio-group>
      <el-select v-model="sort" size="small" class="sort-select" aria-label="排序">
        <el-option
          v-for="option in SORTS"
          :key="option.value"
          :label="option.label"
          :value="option.value"
        />
      </el-select>
      <el-checkbox v-if="activeTab === 'image'" v-model="favoriteOnly">
        仅看收藏
      </el-checkbox>
    </div>

    <div class="search-results" :aria-busy="activeState.loading">
      <div v-if="queryTooLong" class="search-state">
        <strong>关键词过长</strong>
        <p>最多输入 100 个字符。</p>
      </div>
      <div v-else-if="!trimmedQuery" class="search-state search-state--idle">
        <Search />
        <strong>输入关键词开始搜索</strong>
        <p>支持查找图片、消息和会话。</p>
      </div>
      <div v-else-if="activeState.loading && activeState.items.length === 0" class="search-state">
        <el-icon class="is-loading"><Search /></el-icon>
        <strong>正在搜索…</strong>
      </div>
      <div v-else-if="activeState.error && activeState.items.length === 0" class="search-state error-state">
        <strong>搜索出错</strong>
        <p>{{ activeState.error }}</p>
        <el-button size="small" @click="searchActiveTab">重试</el-button>
      </div>
      <div v-else-if="activeState.initialized && activeState.items.length === 0" class="search-state">
        <strong>没有找到相关内容</strong>
        <p>试试更换关键词或筛选条件。</p>
      </div>

      <div v-else-if="activeTab === 'image'" class="image-grid">
        <button
          v-for="item in activeState.items"
          :key="itemKey(item)"
          type="button"
          class="image-result"
          @click="handleResult(item)"
        >
          <div class="image-thumb">
            <img
              v-if="imageSource(item)"
              :src="imageSource(item)"
              :alt="imageAlt(item)"
              loading="lazy"
            >
            <span v-else>图片</span>
          </div>
          <div class="image-copy">
            <div class="snippet" v-html="highlight(item.snippet || item.drawPrompt || item.content)" />
            <div class="result-meta">
              <span>{{ item.sessionTitle || '未命名会话' }}</span>
              <time>{{ formatDate(item.createdAt) }}</time>
            </div>
          </div>
        </button>
      </div>

      <div v-else-if="activeTab === 'message'" class="result-list">
        <button
          v-for="item in activeState.items"
          :key="itemKey(item)"
          type="button"
          class="result-row"
          @click="handleResult(item)"
        >
          <span class="role-badge" :class="{ user: item.role === 'USER' }">{{ actorLabel(item) }}</span>
          <span class="row-main">
            <span class="snippet" v-html="highlight(item.snippet || item.content)" />
            <span class="result-meta">
              <span>{{ item.sessionTitle || '未命名会话' }}</span>
              <time>{{ formatDate(item.createdAt) }}</time>
            </span>
          </span>
        </button>
      </div>

      <div v-else class="result-list">
        <button
          v-for="item in activeState.items"
          :key="itemKey(item)"
          type="button"
          class="result-row session-result"
          @click="handleResult(item)"
        >
          <span class="session-result-title snippet" v-html="highlight(item.title || item.snippet)" />
          <time>{{ formatDate(item.updatedAt || item.createdAt) }}</time>
        </button>
      </div>

      <div v-if="activeState.error && activeState.items.length > 0" class="inline-error">
        {{ activeState.error }}
      </div>
    </div>

    <template #footer>
      <div class="search-footer">
        <span>按 Enter 输入 · 共 {{ activeState.total }} 条结果</span>
        <el-button
          v-if="hasMore && trimmedQuery && !queryTooLong"
          :loading="activeState.loadingMore"
          @click="loadMore"
        >
          加载更多
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.search-header {
  display: flex;
  align-items: center;
  gap: 10px;
}

.search-input {
  min-width: 0;
  flex: 1;
}

.search-input :deep(.el-input__wrapper) {
  min-height: 46px;
  padding: 0 14px;
  border-radius: 13px;
  background: #f7f8fd;
  box-shadow: 0 0 0 1px #e5e8f2;
}

.close-button {
  flex: 0 0 auto;
  color: #7b85a0;
}

.search-tabs {
  display: flex;
  gap: 6px;
  padding: 4px;
  border-radius: 13px;
  background: #f2f4fb;
}

.search-tab {
  display: inline-flex;
  flex: 1;
  min-height: 38px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  color: #687590;
  font-size: 13px;
  font-weight: 700;
  cursor: pointer;
  border: 0;
  border-radius: 10px;
  background: transparent;
}

.search-tab em {
  min-width: 22px;
  padding: 1px 6px;
  color: #74809b;
  font-size: 11px;
  font-style: normal;
  border-radius: 999px;
  background: rgba(255, 255, 255, .72);
}

.search-tab.active {
  color: #4659ce;
  background: #fff;
  box-shadow: 0 3px 10px rgba(62, 76, 136, .1);
}

.search-filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px 12px;
  margin: 16px 0 12px;
}

.sort-select {
  width: 108px;
}

.search-results {
  min-height: 300px;
  max-height: min(56vh, 560px);
  padding: 2px;
  overflow-y: auto;
}

.search-state {
  display: flex;
  min-height: 300px;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  color: #9099ad;
  text-align: center;
}

.search-state > svg,
.search-state > .el-icon {
  width: 30px;
  height: 30px;
  color: #8d9ae8;
}

.search-state strong {
  color: #47536f;
  font-size: 15px;
}

.search-state p {
  margin: 0;
  font-size: 12px;
}

.error-state strong {
  color: #c34b59;
}

.image-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
  gap: 12px;
}

.image-result,
.result-row {
  color: inherit;
  text-align: left;
  cursor: pointer;
  border: 1px solid #e7eaf3;
  background: #fff;
}

.image-result {
  min-width: 0;
  padding: 0;
  overflow: hidden;
  border-radius: 13px;
  transition: border-color .16s ease, box-shadow .16s ease, transform .16s ease;
}

.image-result:hover,
.result-row:hover {
  border-color: #cfd6fb;
  box-shadow: 0 8px 20px rgba(65, 80, 143, .09);
}

.image-result:hover {
  transform: translateY(-2px);
}

.image-thumb {
  display: grid;
  aspect-ratio: 4 / 3;
  place-items: center;
  overflow: hidden;
  color: #909ab2;
  font-size: 12px;
  background: #f0f3fb;
}

.image-thumb img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.image-copy {
  padding: 10px 11px 11px;
}

.snippet {
  display: -webkit-box;
  overflow: hidden;
  color: #46516b;
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.snippet :deep(mark) {
  padding: 0 2px;
  color: #9a5c00;
  border-radius: 3px;
  background: #ffe8a8;
}

.result-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 8px;
  color: #98a1b5;
  font-size: 10px;
}

.result-meta > span {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.result-meta time {
  flex: 0 0 auto;
}

.result-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.result-row {
  display: flex;
  width: 100%;
  min-width: 0;
  align-items: flex-start;
  gap: 10px;
  padding: 12px;
  border-radius: 12px;
  transition: border-color .16s ease, box-shadow .16s ease;
}

.role-badge {
  display: inline-flex;
  flex: 0 0 auto;
  min-width: 31px;
  height: 25px;
  align-items: center;
  justify-content: center;
  color: #5a69c8;
  font-size: 11px;
  font-weight: 800;
  border-radius: 8px;
  background: #edf0ff;
}

.role-badge.user {
  color: #8c57bd;
  background: #f3eafc;
}

.row-main {
  display: flex;
  min-width: 0;
  flex: 1;
  flex-direction: column;
  gap: 7px;
}

.session-result {
  align-items: center;
  justify-content: space-between;
}

.session-result-title {
  min-width: 0;
  flex: 1;
  -webkit-line-clamp: 1;
}

.session-result time {
  flex: 0 0 auto;
  color: #98a1b5;
  font-size: 10px;
}

.inline-error {
  margin-top: 10px;
  padding: 9px 11px;
  color: #b94654;
  font-size: 12px;
  border-radius: 9px;
  background: #fff1f2;
}

.search-footer {
  display: flex;
  min-height: 32px;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  color: #98a1b5;
  font-size: 11px;
}

@media (max-width: 720px) {
  .search-results {
    max-height: 58vh;
  }

  .image-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 9px;
  }

  .search-filters {
    align-items: flex-start;
  }

  .search-footer {
    align-items: flex-start;
    flex-direction: column;
  }
}
</style>
