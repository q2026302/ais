<script setup lang="ts">
import { computed, ref, onMounted, onActivated, onDeactivated, onBeforeUnmount, nextTick, watch, h } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Menu, RefreshRight } from '@element-plus/icons-vue'
import { useSessionStore } from '@/stores/session'
import { useFavoriteStore } from '@/stores/favorite'
import SessionSidebar from '@/components/SessionSidebar.vue'
import ChatMessage from '@/components/ChatMessage.vue'
import ChatInput from '@/components/ChatInput.vue'
import DrawDialog from '@/components/DrawDialog.vue'
import RegenerateDialog from '@/components/RegenerateDialog.vue'
import WorksLibrary from '@/components/WorksLibrary.vue'
import type { Message, ModelProvider, UploadResponse, DrawReference, DrawSettings } from '@/types'
import { referenceFromUpload } from '@/utils/historyReference'
import { providerLabel } from '@/utils/modelDisplay'
import { CHAT_COMMAND_HELP, parseChatCommand } from '@/utils/chatCommands'
import { parseAssistantDrawSuggestion } from '@/utils/drawPromptParse'
import { userDefaultsApi } from '@/api/billing'

const store = useSessionStore()
const favoriteStore = useFavoriteStore()
const messagesContainer = ref<HTMLElement | null>(null)
const chatInputRef = ref<InstanceType<typeof ChatInput> | null>(null)
const sending = ref(false)
const regenerateDialogVisible = ref(false)
const regenerateAction = ref<'regenerate' | 'resend'>('regenerate')
const regenerateTargetId = ref<number | null>(null)
const editingMessageId = ref<number | null>(null)
const editingAction = ref<'edit' | 'resend' | null>(null)

const drawDialogVisible = ref(false)
const drawInitialPrompt = ref('')
const drawInitialReferences = ref<DrawReference[]>([])
const drawInitialSize = ref('1024x1024')
const drawInitialQuality = ref('auto')
const drawInitialFormat = ref('png')
const drawSmartParseInitialPrompt = ref(false)
const showScrollToBottom = ref(false)
/**
 * Top-level view: 对话 (conversation) or 作品库 (work library). The library is a
 * cross-session, user-level aggregation of favourites — not the current
 * session's generated images.
 */
const viewMode = ref<'conversation' | 'works'>('conversation')
const savedScrollTop = ref(0)
const initialized = ref(false)
const sidebarOpen = ref(false)
const refreshing = ref(false)
const composerFullscreen = ref(false)
let messageFocusTimer: ReturnType<typeof setTimeout> | null = null

/**
 * 会话默认对话模型（持久写入会话）。临时切换由 ChatInput 的输入框下拉框负责，
 * 不再经由这里；顶层头部也没有独立模型下拉框。
 */
const chatProviderId = ref<number | null>(null)
const imageProviderId = ref<number | null>(null)
const defaultChatProviderId = ref<number | null>(null)
const defaultImageProviderId = ref<number | null>(null)

const activeSessionTitle = computed(() => {
  if (!store.activeSessionId) return 'AI 图像创作'
  const session = store.sessions.find((item) => item.id === store.activeSessionId)
  return session?.title || '未命名会话'
})

/** 会话未显式设置时实际生效的默认（用户默认 → 系统启用项）。 */
const fallbackChatProvider = computed<ModelProvider | null>(() => {
  if (defaultChatProviderId.value != null) {
    const provider = store.chatProviders.find((item) => item.id === defaultChatProviderId.value)
    if (provider) return provider
  }
  return store.chatProviders.find((item) => item.active) || null
})

const fallbackImageProvider = computed<ModelProvider | null>(() => {
  if (defaultImageProviderId.value != null) {
    const provider = store.imageProviders.find((item) => item.id === defaultImageProviderId.value)
    if (provider) return provider
  }
  return store.imageProviders.find((item) => item.active) || null
})

const chatDefaultLabel = computed(() => providerLabel(fallbackChatProvider.value, '系统默认'))
const imageDefaultLabel = computed(() => providerLabel(fallbackImageProvider.value, '系统默认'))

/** 会话未显式设置时实际生效的模型 id（用户默认 → 系统启用项）。 */
const resolvedChatProviderId = computed(() => chatProviderId.value ?? fallbackChatProvider.value?.id ?? null)
const resolvedImageProviderId = computed(() => imageProviderId.value ?? fallbackImageProvider.value?.id ?? null)

const regenerateTarget = computed<Message | null>(() => {
  if (regenerateTargetId.value == null) return null
  return store.messages.find((message) => message.id === regenerateTargetId.value) || null
})

const editingMessage = computed<Message | null>(() => {
  if (editingMessageId.value == null) return null
  return store.messages.find((message) => message.id === editingMessageId.value) || null
})

const lastAssistantPromptText = computed(() => getLastAssistantPrompt())

/**
 * 会话配置展示的是**会话里真实记录的**默认模型：会话未显式设置时保持 null，
 * 由「跟随默认（用户/系统默认）」选项表达，而不是把解析结果冒充成会话设置。
 */
function syncProviderSelectionFromSession(session: { chatProviderId: number | null; imageProviderId: number | null }) {
  chatProviderId.value = session.chatProviderId ?? null
  imageProviderId.value = session.imageProviderId ?? null
}

watch(() => store.activeSessionId, (sessionId) => {
  if (sessionId == null) return
  const session = store.sessions.find((item) => item.id === sessionId)
  if (!session) return
  syncProviderSelectionFromSession(session)
})

// Switching sessions leaves the previous session's local editing state behind;
// clear it (and the composer draft) so returning to the old session doesn't
// re-enter edit mode with a stale draft.
watch(() => store.activeSessionId, () => {
  cancelComposerEditing()
})

onMounted(async () => {
  await Promise.all([
    store.fetchSessions(),
    store.fetchProviders(),
    userDefaultsApi.get()
      .then((defaults) => {
        defaultChatProviderId.value = defaults.defaultChatProviderId
        defaultImageProviderId.value = defaults.defaultImageProviderId
      })
      .catch(() => {
        defaultChatProviderId.value = null
        defaultImageProviderId.value = null
      }),
  ])
  if (store.activeSessionId == null && store.sessions.length > 0) {
    const first = store.sessions[0]
    if (first) {
      await store.selectSession(first.id)
      await nextTick()
      scrollToBottom()
    }
  } else if (store.activeSessionId != null && store.messages.length === 0) {
    await store.selectSession(store.activeSessionId)
    await nextTick()
    scrollToBottom()
  }
  const active = store.sessions.find((item) => item.id === store.activeSessionId)
  if (active) syncProviderSelectionFromSession(active)
  initialized.value = true
})

onDeactivated(() => {
  savedScrollTop.value = messagesContainer.value?.scrollTop || 0
})

onActivated(async () => {
  if (!initialized.value) return
  await store.fetchProviders()
  // The work library is a separate data source; refresh it when the kept-alive
  // HomeView becomes visible again so other devices' changes show up.
  if (viewMode.value === 'works') {
    favoriteStore.fetchFavorites(0).catch(() => { /* keep the last good page */ })
  }
  await nextTick()
  if (messagesContainer.value) {
    messagesContainer.value.scrollTop = savedScrollTop.value
    updateScrollToBottomVisibility()
  }
})

watch(() => store.messages.length, () => {
  nextTick(updateScrollToBottomVisibility)
})

watch(
  [() => store.focusMessageId, () => store.messages.length],
  async ([messageId]) => {
    if (messageId == null) return
    await nextTick()
    const target = document.querySelector<HTMLElement>(`[data-message-id="${messageId}"]`)
    store.clearMessageFocus()
    if (!target) return
    target.scrollIntoView({ block: 'center' })
    target.classList.add('message-search-hit')
    if (messageFocusTimer) clearTimeout(messageFocusTimer)
    messageFocusTimer = setTimeout(() => {
      target.classList.remove('message-search-hit')
      messageFocusTimer = null
    }, 2500)
  },
)

onBeforeUnmount(() => {
  if (messageFocusTimer) clearTimeout(messageFocusTimer)
})

type ChatInputPayload = {
  prompt: string
  attachmentIds: number[]
  attachments?: UploadResponse[]
  chatProviderId: number | null
}

async function showCommandDialog(title: string, content: string) {
  await ElMessageBox({
    title,
    message: () => h('pre', { style: 'margin: 0; white-space: pre-wrap; font: inherit; line-height: 1.65;' }, content),
    confirmButtonText: '关闭',
  })
}

function parseId(argument: string): number | null {
  if (!/^\d+$/.test(argument)) return null
  const id = Number(argument)
  return Number.isSafeInteger(id) && id > 0 ? id : null
}

function sessionListText() {
  if (store.sessions.length === 0) return '暂无会话。使用 /new 创建一个新会话。'
  return store.sessions.map((session) => {
    const active = session.id === store.activeSessionId ? '（当前）' : ''
    return `#${session.id}  ${session.title || '新会话'} ${active}`
  }).join('\n')
}

async function handleSystemCommand(payload: ChatInputPayload): Promise<boolean> {
  const command = parseChatCommand(payload.prompt)
  if (!command) return false

  if (payload.attachmentIds.length > 0 && command.name !== 'draw') {
    ElMessage.warning('系统命令不能携带附件；请移除附件后重试。')
    return true
  }

  switch (command.name) {
    case 'help':
      await showCommandDialog('系统命令', CHAT_COMMAND_HELP)
      return true
    case 'new': {
      const session = await store.createSession(command.argument || undefined)
      await store.selectSession(session.id)
      ElMessage.success(`已切换到新会话 #${session.id}`)
      return true
    }
    case 'sessions':
      await store.fetchSessions()
      await showCommandDialog('会话列表', sessionListText())
      return true
    case 'switch': {
      const sessionId = parseId(command.argument)
      if (sessionId == null) {
        ElMessage.warning('用法：/switch <会话ID>')
        return true
      }
      if (!store.sessions.some((session) => session.id === sessionId)) {
        ElMessage.warning(`未找到会话 #${sessionId}，可使用 /sessions 查看列表。`)
        return true
      }
      await store.selectSession(sessionId)
      ElMessage.success(`已切换到会话 #${sessionId}`)
      await nextTick()
      scrollToBottom()
      return true
    }
    case 'rename': {
      if (store.activeSessionId == null) {
        ElMessage.warning('请先创建或切换到一个会话。')
        return true
      }
      if (!command.argument) {
        ElMessage.warning('用法：/rename <新标题>')
        return true
      }
      const session = await store.updateSessionTitle(store.activeSessionId, command.argument)
      ElMessage.success(`会话已重命名为“${session.title}”`)
      return true
    }
    case 'delete': {
      if (store.activeSessionId == null) {
        ElMessage.warning('当前没有可删除的会话。')
        return true
      }
      const session = store.sessions.find((item) => item.id === store.activeSessionId)
      await ElMessageBox.confirm(
        `将永久删除会话“${session?.title || `#${store.activeSessionId}`}”及其中的全部消息和附件。`,
        '确认删除会话',
        { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
      )
      await store.deleteSession(store.activeSessionId)
      const nextSession = store.sessions[0]
      if (nextSession) await store.selectSession(nextSession.id)
      ElMessage.success('会话已删除')
      return true
    }
    case 'cancel':
      if (!store.canCancel) {
        ElMessage.info('当前没有正在执行的请求。')
      } else {
        store.cancelActiveRequest()
        ElMessage.info('正在终止请求…')
      }
      return true
    case 'draw':
      if (!command.argument) {
        const lastPrompt = getLastAssistantPrompt()
        if (!lastPrompt) {
          ElMessage.warning('当前没有可用的 AI 回复')
          return true
        }
        handleDraw({
          prompt: '',
          references: (payload.attachments || []).filter(isImageAttachment).map(referenceFromUpload),
          chatProviderId: payload.chatProviderId,
        })
        return true
      }
      handleDraw({
        prompt: command.argument,
        references: (payload.attachments || []).filter(isImageAttachment).map(referenceFromUpload),
        chatProviderId: payload.chatProviderId,
      })
      return true
    case 'gen': {
      const lastPrompt = getLastAssistantPrompt()
      if (!lastPrompt) {
        ElMessage.warning('当前没有可用的 AI 回复')
        return true
      }
      const parsed = parseAssistantDrawSuggestion(lastPrompt)
      if (!parsed.prompt) {
        ElMessage.warning('未能从 AI 回复中解析出提示词')
        return true
      }
      const settings = store.drawSettings
      await handleDrawGenerate({
        prompt: parsed.prompt,
        attachmentIds: [],
        referenceUrls: [],
        references: [],
        size: parsed.size || settings.size,
        quality: parsed.quality || settings.quality,
        format: parsed.format || settings.format,
        imageProviderId: resolvedImageProviderId.value ?? null,
      })
      return true
    }
    default:
      // 有 UI 的端不再支持 /model、/models：模型切换走会话配置（持久）或
      // 输入框旁的临时下拉框。命令仅是纯文本渠道（飞书机器人）的手段。
      if (command.rawName === 'model' || command.rawName === 'models') {
        ElMessage.warning('模型切换请使用输入框旁的模型下拉框（仅本次）或齿轮「会话配置」（会话默认）。')
        return true
      }
      ElMessage.warning(`未知命令 /${command.rawName}；输入 /help 查看可用命令。`)
      return true
  }
}

async function handleSend(payload: ChatInputPayload) {
  try {
    if (await handleSystemCommand(payload)) return
  } catch (e: any) {
    // Element Plus uses this value when the user closes a confirmation dialog.
    if (e !== 'cancel' && e !== 'close') ElMessage.error(e?.message || '执行系统命令失败')
    return
  }

  if (!store.activeSessionId) {
    const session = await store.createSession()
    await store.selectSession(session.id)
  }

  sending.value = true
  try {
    const chatPromise = store.chat(
      payload.prompt,
      payload.attachmentIds,
      payload.chatProviderId,
      payload.attachments || [],
    )
    await nextTick()
    scrollToBottom()
    const result = await chatPromise
    if (result?.status === 'FAILED') {
      ElMessage.error(result.errorMessage || 'AI 回应失败')
    }
    await nextTick()
    scrollToBottom()
  } catch (e: any) {
    if (e?.name === 'CanceledError') ElMessage.info('请求已终止')
    else ElMessage.error(e.message || '发送失败')
  } finally {
    sending.value = false
  }
}

function getLastAssistantPrompt() {
  for (let i = store.messages.length - 1; i >= 0; i--) {
    const message = store.messages[i]
    if (
      message?.role === 'ASSISTANT'
      && (message.messageType == null || message.messageType === 'CHAT')
      && message.status !== 'FAILED'
      && !message.imageUrl
      && message.content?.trim()
    ) {
      return message.content.trim()
    }
  }
  return ''
}

function isImageAttachment(item: UploadResponse) {
  return item.contentType?.startsWith('image/')
}

function handleDraw(payload: {
  prompt: string
  references: DrawReference[]
  chatProviderId: number | null
  size?: string
  quality?: string
  format?: string
}) {
  drawInitialReferences.value = payload.references
  const userPrompt = payload.prompt.trim()
  drawSmartParseInitialPrompt.value = !userPrompt
  drawInitialPrompt.value = userPrompt || getLastAssistantPrompt()
  // 生成面板初值取**会话设置**（注册表默认值已由 store 补齐）；单次生成可在
  // DrawDialog 里临时改，不写回会话。
  const settings = store.drawSettings
  drawInitialSize.value = payload.size || settings.size
  drawInitialQuality.value = payload.quality || settings.quality
  drawInitialFormat.value = payload.format || settings.format
  drawDialogVisible.value = true
}

function handleGenerateImageFromPrompt(payload: {
  prompt: string
  size?: string
  quality?: string
  format?: string
}) {
  drawInitialPrompt.value = payload.prompt
  drawSmartParseInitialPrompt.value = false
  drawInitialReferences.value = []
  const settings = store.drawSettings
  drawInitialSize.value = payload.size || settings.size
  drawInitialQuality.value = payload.quality || settings.quality
  drawInitialFormat.value = payload.format || settings.format
  drawDialogVisible.value = true
}

async function handleDrawGenerate(payload: {
  prompt: string
  attachmentIds: number[]
  referenceUrls?: string[]
  references: DrawReference[]
  size: string
  quality: string
  format: string
  imageProviderId: number | null
}) {
  if (!store.activeSessionId) {
    const session = await store.createSession()
    await store.selectSession(session.id)
  }

  drawDialogVisible.value = false
  chatInputRef.value?.clearDraft()
  sending.value = true
  try {
    const drawPromise = store.draw({
      prompt: payload.prompt,
      attachmentIds: payload.attachmentIds,
      referenceUrls: payload.referenceUrls,
      imageProviderId: payload.imageProviderId,
      size: payload.size,
      quality: payload.quality,
      format: payload.format,
    }, payload.references)
    await nextTick()
    scrollToBottom()
    const result = await drawPromise
    if (result?.status === 'FAILED') {
      ElMessage.error(result.errorMessage || '图片生成失败')
    }
    await nextTick()
    scrollToBottom()
  } catch (e: any) {
    if (e?.name === 'CanceledError') ElMessage.info('图片生成已终止')
    else ElMessage.error(e.message || '图片生成失败')
  } finally {
    sending.value = false
  }
}

function updateScrollToBottomVisibility() {
  const el = messagesContainer.value
  if (!el) {
    showScrollToBottom.value = false
    return
  }
  const distanceToBottom = el.scrollHeight - el.scrollTop - el.clientHeight
  showScrollToBottom.value = distanceToBottom > 260
}

function scrollToBottom() {
  nextTick(() => {
    if (messagesContainer.value) {
      messagesContainer.value.scrollTop = messagesContainer.value.scrollHeight
      showScrollToBottom.value = false
    }
  })
}

function startComposerEditing(message: Message, action: 'edit' | 'resend') {
  editingMessageId.value = message.id
  editingAction.value = action
}

function handleEditMessage(messageId: number) {
  const message = store.messages.find((item) => item.id === messageId)
  if (message) startComposerEditing(message, 'edit')
}

function handleEditCancel() {
  editingMessageId.value = null
  editingAction.value = null
}

function cancelComposerEditing() {
  editingMessageId.value = null
  editingAction.value = null
  chatInputRef.value?.clearDraft()
}

async function handleComposerEditSave(payload: {
  messageId: number
  content: string
  chatProviderId: number | null
  action: 'edit' | 'resend'
}) {
  const message = store.messages.find((item) => item.id === payload.messageId)
  if (!message) return
  const isDraw = message.messageType === 'DRAW_REQUEST'
  // 编辑/再次发送同样走「临时切换」语义：对话用输入框下拉的临时选择，
  // 绘画用会话默认绘画模型解析结果。
  const chatProviderOverride = isDraw ? null : payload.chatProviderId
  const imageProviderOverride = isDraw ? resolvedImageProviderId.value : null

  try {
    // Unified edit/resend: saving the (possibly adjusted) prompt then
    // re-triggering the response. For DRAW_REQUEST the saved content is the
    // pure prompt, which the backend mirrors into drawPrompt.
    await store.editMessage(payload.messageId, payload.content)
    await store.resendUserMessage(payload.messageId, chatProviderOverride, imageProviderOverride)
    // Only leave edit mode once both calls succeeded; on failure the composer
    // stays in edit mode with its content intact so the user can retry.
    editingMessageId.value = null
    editingAction.value = null
    await nextTick()
    scrollToBottom()
  } catch (e: any) {
    if (e?.name === 'CanceledError') {
      ElMessage.info('再次发送已终止')
    } else {
      ElMessage.error(e.message || '保存并重新生成失败，可重新点击发送重试')
    }
  }
}

function handleRegenerate(messageId: number) {
  if (store.loading) return
  regenerateTargetId.value = messageId
  regenerateAction.value = 'regenerate'
  regenerateDialogVisible.value = true
}

function handleResend(messageId: number) {
  if (store.loading) return
  const message = store.messages.find((item) => item.id === messageId)
  if (message) startComposerEditing(message, 'resend')
}

async function handleRegenerateConfirm(payload: {
  chatProviderId: number | null
  imageProviderId: number | null
}) {
  const messageId = regenerateTargetId.value
  if (messageId == null) return
  const action = regenerateAction.value
  regenerateDialogVisible.value = false
  try {
    if (action === 'resend') {
      await store.resendUserMessage(messageId, payload.chatProviderId, payload.imageProviderId)
    } else {
      await store.regenerateMessage(messageId, payload.chatProviderId, payload.imageProviderId)
    }
    await nextTick()
    scrollToBottom()
  } catch (e: any) {
    if (e?.name === 'CanceledError') {
      ElMessage.info(action === 'resend' ? '再次发送已终止' : '重新生成已终止')
    } else {
      ElMessage.error(e.message || (action === 'resend' ? '再次发送失败' : '重新生成失败'))
    }
  }
}

async function handleRefreshMessage(messageId: number) {
  const completed = await store.manualRefreshMessage(messageId)
  if (completed) {
    await nextTick()
    scrollToBottom()
  } else {
    ElMessage.info('图片仍在队列中，已继续轮询状态')
  }
}

async function handleDeleteMessage(messageId: number) {
  try {
    await ElMessageBox.confirm('确定删除此消息及后续消息？', '确认删除', {
      type: 'warning',
    })
    await store.deleteMessage(messageId)
  } catch {
    // cancelled
  }
}

function handleCopy(content: string) {
  // copy is handled inside ChatMessage, just a hook for potential future use
}

/** Switch the top-level view from the sidebar (会话 / 作品库). */
function handleViewSelect(view: 'conversation' | 'works') {
  viewMode.value = view
}

/** Save / unsave a generated image from the chat message actions (current user's own record). */
async function handleToggleFavorite(messageId: number, favorited: boolean, favoriteId: number | null) {
  try {
    if (favorited) {
      await favoriteStore.addFavorite(messageId)
      ElMessage.success('已收藏到作品库')
    } else {
      const recordId = favoriteId ?? favoriteStore.favoriteIdFor(messageId)
      if (recordId == null) {
        ElMessage.error('收藏记录已失效，请刷新后重试')
        return
      }
      await favoriteStore.removeFavorite({ id: recordId, messageId, userId: favoriteStore.currentUserId, own: true })
      ElMessage.success('已取消收藏')
    }
  } catch (e: any) {
    ElMessage.error(e?.message || '收藏操作失败')
  }
}

/** Jump back to the originating session of a saved work (when it still exists). */
async function handleOpenWorksSession(sessionId: number) {
  viewMode.value = 'conversation'
  await store.selectSession(sessionId)
  await nextTick()
  scrollToBottom()
}

async function handleChatProviderChange(id: number | null) {
  if (!store.activeSessionId) return
  const previous = chatProviderId.value
  // 只写用户真正改动的那一侧；另一侧不出现（undefined）＝保持原值，
  // 避免把移动端刚改过的值用本地旧值覆盖回去。
  chatProviderId.value = id
  try {
    await store.updateSessionProviders(id, undefined)
    ElMessage.success('会话默认对话模型已更新')
  } catch (e: any) {
    chatProviderId.value = previous
    ElMessage.error(e?.message || '保存会话默认对话模型失败，已恢复原值')
  }
}

async function handleImageProviderChange(id: number | null) {
  if (!store.activeSessionId) return
  const previous = imageProviderId.value
  imageProviderId.value = id
  try {
    await store.updateSessionProviders(undefined, id)
    ElMessage.success('会话默认绘画模型已更新')
  } catch (e: any) {
    imageProviderId.value = previous
    ElMessage.error(e?.message || '保存会话默认绘画模型失败，已恢复原值')
  }
}

/**
 * 齿轮面板里的绘画参数变更 = 改**会话设置**（持久生效，稀疏合并写回后端）。
 * 三端都走 store 的同一通道；生成面板里的临时改动不经过这里。
 */
async function handleDrawSettingChange(patch: Partial<DrawSettings>) {
  try {
    await store.updateSessionSettings({ draw: patch })
  } catch (e: any) {
    ElMessage.error(e?.message || '保存绘画参数失败')
  }
}

function fillExample(text: string) {
  // Example clicks are now handled via ChatInput
}

async function forceRefresh() {
  const id = store.activeSessionId
  if (id == null || refreshing.value) return
  refreshing.value = true
  try {
    await store.forceRefreshSession(id)
    await nextTick()
    scrollToBottom()
  } catch (e: any) {
    ElMessage.error(e?.message || '刷新失败')
  } finally {
    refreshing.value = false
  }
}
</script>

<template>
  <!-- Avoid fullscreen Element Plus mask while waiting for the model — it feels like a white screen. -->
  <div class="home-view" :class="{ 'is-busy': store.loading || sending }">
    <SessionSidebar
      :mobile-open="sidebarOpen"
      :active-view="viewMode"
      @close="sidebarOpen = false"
      @select-view="handleViewSelect"
    />
    <div class="chat-area" :class="{ 'composer-fullscreen': composerFullscreen }">
      <!-- Chat header with view and model controls -->
      <div class="chat-header">
        <el-button
          class="mobile-sidebar-button"
          text
          :icon="Menu"
          aria-label="打开会话列表"
          title="打开会话列表"
          @click="sidebarOpen = true"
        />
        <div class="chat-heading">
          <span class="chat-eyebrow">{{ viewMode === 'works' ? '作品库' : '创作空间' }}</span>
          <span class="chat-title">{{ viewMode === 'works' ? '我的 AI 作品' : activeSessionTitle }}</span>
        </div>
        <div class="header-actions">
          <el-button
            v-if="viewMode === 'conversation'"
            :icon="RefreshRight"
            :loading="refreshing"
            :disabled="!store.activeSessionId || store.loading || sending"
            text
            title="刷新消息"
            aria-label="刷新消息"
            @click="forceRefresh"
          />
          <el-radio-group v-model="viewMode" size="small">
            <el-radio-button label="conversation">对话</el-radio-button>
            <el-radio-button label="works">作品库</el-radio-button>
          </el-radio-group>
        </div>
      </div>

      <!-- Messages -->
      <div v-if="viewMode === 'conversation'" ref="messagesContainer" class="messages" @scroll="updateScrollToBottomVisibility">
        <div v-if="store.messages.length === 0" class="welcome">
          <div class="welcome-orb"><span class="welcome-icon">✦</span></div>
          <span class="welcome-badge">AI IMAGE STUDIO</span>
          <h2>把灵感变成画面</h2>
          <p>输入想法、粘贴参考图，或打开绘画面板开始创作。</p>
          <div class="examples">
            <div
              class="example-item"
              @click="handleSend({ prompt: '一只橘猫坐在窗台上晒太阳，油画风格', attachmentIds: [], chatProviderId: resolvedChatProviderId })"
            >
              一只橘猫坐在窗台上晒太阳，油画风格
            </div>
            <div
              class="example-item"
              @click="handleSend({ prompt: '未来城市夜景，赛博朋克风格', attachmentIds: [], chatProviderId: resolvedChatProviderId })"
            >
              未来城市夜景，赛博朋克风格
            </div>
            <div
              class="example-item"
              @click="handleSend({ prompt: '水墨画风格的山水，雾气缭绕的群山', attachmentIds: [], chatProviderId: resolvedChatProviderId })"
            >
              水墨画风格的山水，雾气缭绕的群山
            </div>
          </div>
        </div>
        <ChatMessage
          v-for="msg in store.messages"
          :key="msg.id"
          :message="msg"
          :chat-providers="store.chatProviders"
          :image-providers="store.imageProviders"
          :favorited="favoriteStore.isFavorited(msg.id, msg.favorited)"
          :favorite-id="favoriteStore.favoriteIdFor(msg.id, msg.favoriteId)"
          :favorite-pending="favoriteStore.isPending(msg.id)"
          @edit="handleEditMessage"
          @resend="handleResend"
          @regenerate="handleRegenerate"
          @delete="handleDeleteMessage"
          @refresh="handleRefreshMessage"
          @copy="handleCopy"
          @toggle-favorite="handleToggleFavorite"
          @generate-image="handleGenerateImageFromPrompt"
        />
      </div>
      <WorksLibrary
        v-else
        :active="viewMode === 'works'"
        @open-session="handleOpenWorksSession"
      />

      <Transition name="scroll-bottom-fade">
        <button
          v-if="showScrollToBottom"
          class="scroll-bottom-button"
          type="button"
          @click="scrollToBottom"
        >
          <span class="scroll-bottom-icon">↓</span>
          最新消息
        </button>
      </Transition>

      <!-- Non-blocking in-place progress (no full-page white mask). -->
      <div v-if="store.loading || sending || store.canCancel" class="operation-status" role="status" aria-live="polite">
        <span class="operation-spinner" aria-hidden="true"></span>
        <span class="operation-status-text">{{ store.operationStage || (store.canCancel ? '正在等待模型回应…' : '请求处理中…') }}</span>
        <el-button
          v-if="store.canCancel"
          text
          type="danger"
          size="small"
          @click="store.cancelActiveRequest"
        >终止</el-button>
      </div>
      <ChatInput
        ref="chatInputRef"
        :loading="sending || store.loading"
        :cancelable="store.canCancel"
        :provider-options="store.chatProviders"
        :image-providers="store.imageProviders"
        :active-session-id="store.activeSessionId"
        :session-chat-provider-id="chatProviderId"
        :session-image-provider-id="imageProviderId"
        :chat-default-label="chatDefaultLabel"
        :image-default-label="imageDefaultLabel"
        :image-fallback-provider-id="fallbackImageProvider?.id ?? null"
        :session-draw-size="store.drawSettings.size"
        :session-draw-quality="store.drawSettings.quality"
        :session-draw-format="store.drawSettings.format"
        :history-messages="store.messages"
        :editing-message="editingMessage"
        :editing-action="editingAction"
        :last-assistant-prompt="lastAssistantPromptText"
        @send="handleSend"
        @draw="handleDraw"
        @cancel="store.cancelActiveRequest"
        @edit-save="handleComposerEditSave"
        @edit-cancel="handleEditCancel"
        @chat-provider-change="handleChatProviderChange"
        @image-provider-change="handleImageProviderChange"
        @draw-setting-change="handleDrawSettingChange"
        @fullscreen-change="composerFullscreen = $event"
      />

      <DrawDialog
        v-model:visible="drawDialogVisible"
        :initial-prompt="drawInitialPrompt"
        :initial-references="drawInitialReferences"
        :initial-size="drawInitialSize"
        :initial-quality="drawInitialQuality"
        :initial-format="drawInitialFormat"
        :history-messages="store.messages"
        :smart-parse-initial-prompt="drawSmartParseInitialPrompt"
        :image-providers="store.imageProviders"
        :default-image-provider-id="resolvedImageProviderId"
        :loading="sending || store.loading"
        @generate="handleDrawGenerate"
      />

      <RegenerateDialog
        v-model:visible="regenerateDialogVisible"
        :action="regenerateAction"
        :message="regenerateTarget"
        :chat-providers="store.chatProviders"
        :image-providers="store.imageProviders"
        :default-chat-provider-id="resolvedChatProviderId"
        :default-image-provider-id="resolvedImageProviderId"
        :loading="store.loading"
        @confirm="handleRegenerateConfirm"
      />
    </div>
  </div>
</template>

<style scoped>
.home-view {
  display: flex;
  height: 100%;
  min-width: 0;
}

.chat-area {
  position: relative;
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
  height: 100%;
  background:
    radial-gradient(circle at 88% 4%, rgba(144, 111, 255, .12), transparent 24rem),
    radial-gradient(circle at 28% 100%, rgba(67, 173, 235, .1), transparent 28rem),
    #f7f8fe;
}

.chat-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 68px;
  padding: 10px 32px;
  border-bottom: 1px solid rgba(224, 228, 243, .9);
  background: rgba(255, 255, 255, .76);
  backdrop-filter: blur(12px);
}

.mobile-sidebar-button { display: none; }
.chat-heading { display: flex; flex-direction: column; gap: 1px; }
.chat-eyebrow { color: var(--app-primary); font-size: 10px; font-weight: 800; letter-spacing: .11em; text-transform: uppercase; }
.chat-title { color: #263452; font-size: 15px; font-weight: 700; }
.header-actions { display: flex; align-items: center; gap: 12px; }
.header-actions :deep(.el-radio-group) { padding: 3px; border-radius: 10px; background: #f0f2fa; }
.header-actions :deep(.el-radio-button__inner) { padding: 6px 11px; color: #75809b; border: 0; border-radius: 7px; background: transparent; box-shadow: none; }
.header-actions :deep(.el-radio-button__original-radio:checked + .el-radio-button__inner) { color: var(--app-primary); background: #fff; box-shadow: 0 2px 7px rgba(68, 82, 143, .12); }

.messages {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 2px;
  overflow-y: auto;
  padding: 28px clamp(20px, 4vw, 56px) 18px;
  scroll-behavior: smooth;
}

.messages :deep(.message-search-hit) {
  position: relative;
  border-radius: 14px;
  animation: message-search-highlight 2.5s ease-out;
}

@keyframes message-search-highlight {
  0%, 35% { background: rgba(255, 221, 115, .36); box-shadow: 0 0 0 5px rgba(255, 209, 77, .2); }
  100% { background: transparent; box-shadow: 0 0 0 5px transparent; }
}

/* Collapse the message list while the composer is expanded so ChatInput can
   fill the pane below the header (Feishu-style fullscreen editor). */
.chat-area.composer-fullscreen .messages,
.chat-area.composer-fullscreen .scroll-bottom-button {
  display: none;
}

.welcome {
  width: min(100%, 600px);
  margin: auto;
  padding: 40px 28px;
  text-align: center;
  border: 1px solid rgba(231, 234, 248, .9);
  border-radius: 24px;
  background: rgba(255, 255, 255, .7);
  box-shadow: 0 18px 55px rgba(72, 88, 150, .09);
  backdrop-filter: blur(12px);
}

.welcome-orb {
  display: grid;
  width: 68px;
  height: 68px;
  margin: 0 auto 16px;
  place-items: center;
  color: #fff;
  border-radius: 22px;
  background: linear-gradient(135deg, #4f6df6, #a05cf3);
  box-shadow: 0 14px 28px rgba(91, 91, 236, .27);
  transform: rotate(-7deg);
}
.welcome-icon { font-size: 34px; transform: rotate(7deg); }
.welcome-badge { display: inline-block; margin-bottom: 10px; color: var(--app-primary); font-size: 10px; font-weight: 800; letter-spacing: .14em; }
.welcome h2 { margin: 0 0 9px; color: #263452; font-size: 27px; letter-spacing: -.5px; }
.welcome p { margin: 0 0 28px; color: #7d88a2; }
.examples { display: grid; gap: 9px; text-align: left; }
.example-item {
  position: relative;
  padding: 12px 16px 12px 38px;
  overflow: hidden;
  color: #53607b;
  font-size: 13px;
  line-height: 1.45;
  cursor: pointer;
  border: 1px solid #e7eaf6;
  border-radius: 12px;
  background: rgba(255, 255, 255, .85);
  transition: transform .18s ease, border-color .18s ease, box-shadow .18s ease, color .18s ease;
}
.example-item::before { position: absolute; left: 15px; top: 11px; content: '✦'; color: #a064ef; font-size: 15px; }
.example-item:hover { color: #4356c8; border-color: #c9d0ff; box-shadow: 0 7px 18px rgba(82, 103, 246, .1); transform: translateY(-2px); }

.operation-status {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 clamp(12px, 3vw, 36px);
  padding: 9px 12px;
  color: #6b5a1a;
  font-size: 12px;
  font-weight: 600;
  border: 1px solid #ffe2a8;
  border-bottom: 0;
  border-radius: 14px 14px 0 0;
  background: linear-gradient(180deg, #fff8e8, #fffaf0);
  box-shadow: 0 -2px 10px rgba(180, 130, 20, .06);
}
.operation-status-text { min-width: 0; flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.operation-spinner { flex: 0 0 auto; width: 13px; height: 13px; border: 2px solid #f5d797; border-top-color: #df9400; border-radius: 50%; animation: operation-spin .8s linear infinite; }
.home-view.is-busy .chat-area { cursor: progress; }
@keyframes operation-spin { to { transform: rotate(360deg); } }

.scroll-bottom-button {
  position: absolute;
  right: clamp(18px, 3vw, 42px);
  bottom: 132px;
  z-index: 10;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 9px 14px;
  color: #4f60d7;
  font-size: 12px;
  font-weight: 700;
  cursor: pointer;
  border: 1px solid #d9def8;
  border-radius: 999px;
  background: rgba(255, 255, 255, .94);
  box-shadow: 0 10px 28px rgba(41, 55, 117, .14);
  backdrop-filter: blur(8px);
  transition: transform .16s ease, box-shadow .16s ease;
}
.scroll-bottom-button:hover { box-shadow: 0 13px 30px rgba(41, 55, 117, .2); transform: translateY(-2px); }
.scroll-bottom-icon { font-size: 16px; line-height: 1; }
.scroll-bottom-fade-enter-active, .scroll-bottom-fade-leave-active { transition: opacity .16s ease, transform .16s ease; }
.scroll-bottom-fade-enter-from, .scroll-bottom-fade-leave-to { opacity: 0; transform: translateY(8px); }

@media (max-width: 900px) {
  .chat-header { gap: 8px; padding: 9px 18px; }
  .messages { padding: 20px 18px 12px; }
  .mobile-sidebar-button { display: inline-flex; flex: 0 0 auto; }
  .chat-heading { display: flex; min-width: 0; }
  .chat-title { max-width: 42vw; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .header-actions { width: auto; min-width: 0; flex: 1; justify-content: flex-end; }
}
@media (max-width: 620px) {
  .welcome { padding: 30px 16px; border-radius: 18px; }
  .welcome h2 { font-size: 23px; }
}
</style>
