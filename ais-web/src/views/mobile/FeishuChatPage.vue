<script setup lang="ts">
import { computed, h, inject, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  ArrowRight,
  Camera,
  ChatDotRound,
  Check,
  Close,
  Collection,
  CopyDocument,
  Crop,
  Delete,
  Download,
  EditPen,
  FullScreen,
  MagicStick,
  Paperclip,
  Picture,
  Plus,
  Promotion,
  RefreshRight,
  Setting,
  Star,
  StarFilled,
  View,
} from '@element-plus/icons-vue'
import { useSessionStore } from '@/stores/session'
import { useFavoriteStore } from '@/stores/favorite'
import { sessionApi } from '@/api/sessions'
import { userDefaultsApi } from '@/api/billing'
import type { Message, ModelProvider, UploadResponse, Attachment, DrawReference, DrawSettings } from '@/types'
import { CHAT_COMMAND_HELP, parseChatCommand } from '@/utils/chatCommands'
import { extractPromptFromAssistantText, parseAssistantDrawSuggestion } from '@/utils/drawPromptParse'
import CollapsibleMessageText from '@/components/CollapsibleMessageText.vue'
import MobileImageViewer from '@/components/MobileImageViewer.vue'
import SessionConfigPanel from '@/components/SessionConfigPanel.vue'
import TempModelSelect from '@/components/TempModelSelect.vue'
import RegenerateDialog from '@/components/RegenerateDialog.vue'
import { messageSpeakerName as resolveMessageSpeakerName, providerLabel } from '@/utils/modelDisplay'
import { drawOptionSets, drawOptionWarnings, withStoredValue } from '@/utils/drawOptions'
import { getAttachmentThumbnailUrl, getThumbnailUrl } from '@/utils/imageUrl'
import { referenceFromHistory, referenceFromUpload, referenceUrlForBackend } from '@/utils/historyReference'
import { getAppBasePath } from '@/utils/appBasePath'
import { formatTimeHm, parseApiDate } from '@/utils/dateTime'
import { getMessageEditableText } from '@/utils/messageText'
import { useLongPress } from '@/composables/useLongPress'
import { useImageActions } from '@/composables/useImageActions'
import { useSignedUrlRefresh } from '@/composables/useSignedUrlRefresh'
import type { MobileKeyboardApi } from './FeishuMobileLayout.vue'
import { isPwaEntry, readPwaKeyboardDiagnostics } from '@/utils/visualViewport'

defineOptions({
  name: 'FeishuChatPage',
})

const store = useSessionStore()
const favoriteStore = useFavoriteStore()
const router = useRouter()
const route = useRoute()

const { recoverImage } = useSignedUrlRefresh()

const entryPrefix = computed(() => route.meta.mobileEntry ?? 'mobile')

const messagesRef = ref<HTMLElement | null>(null)
const inputRef = ref<HTMLTextAreaElement | null>(null)
const fullscreenInputRef = ref<HTMLTextAreaElement | null>(null)
const cameraInputRef = ref<HTMLInputElement | null>(null)
const albumInputRef = ref<HTMLInputElement | null>(null)

/** Keyboard state owned by FeishuMobileLayout (single visualViewport subscription). */
const mobileKeyboard = inject<MobileKeyboardApi>('mobileKeyboard')
const inputChromeCollapsed = computed(() => mobileKeyboard?.inputChromeCollapsed.value ?? false)

const fullscreenInput = ref(false)
const inputText = ref('')
const pendingAttachments = ref<UploadResponse[]>([])
/** History references (draw mode only): reused server-side files, no new attachment. */
const historyReferences = ref<DrawReference[]>([])
const uploadCount = ref(0)
const uploading = computed(() => uploadCount.value > 0)
const initializing = ref(true)
const mode = ref<'chat' | 'draw'>('draw')
const referenceVisible = ref(false)
const referenceAdding = ref(false)
const referenceUseOriginal = ref(false)
const selectedHistoryIds = ref<string[]>([])
const referenceFullscreen = ref(false)
const referenceSourceTab = ref<'history'>('history')
/** 齿轮 = 会话配置（会话默认模型 + 绘画参数），三端含义一致。 */
const sessionConfigVisible = ref(false)
/** 对话框内下拉框的临时选择：仅本次发送 / 本次生成。 */
const tempChatProviderId = ref<number | null>(null)
const tempImageProviderId = ref<number | null>(null)
const regenerateDialogVisible = ref(false)
const regenerateTargetId = ref<number | null>(null)
const imageViewerVisible = ref(false)
const imageViewerImages = ref<string[]>([])
const imageViewerIndex = ref(0)
const messageActionVisible = ref(false)
const messageActionTarget = ref<Message | null>(null)
/** Message owning the image currently shown in the image-action drawer. */
const imageActionTarget = ref<Message | null>(null)
const editingMessageId = ref<number | null>(null)
const editingAction = ref<'edit' | 'resend' | null>(null)
const selectedChatProviderId = ref<number | null>(null)
const defaultChatProviderId = ref<number | null>(null)
const defaultImageProviderId = ref<number | null>(null)
const selectedImageProviderId = ref<number | null>(null)
let messageFocusTimer: ReturnType<typeof setTimeout> | null = null
/**
 * 绘画参数直接读**会话存储值**（store.drawSettings，注册表默认值已补齐）：
 * 唯一来源，不做本地工作副本，也不按选项集静默校正。写入成功后 store 回流，
 * 失败时值不变（即自动回滚）。
 */
const drawSize = computed(() => store.drawSettings.size)
const drawQuality = computed(() => store.drawSettings.quality)
const drawFormat = computed(() => store.drawSettings.format)
const originalTitle = document.title
const isDev = import.meta.env.DEV
let disposed = false
let selectionGeneration = 0
let pendingFocusMessageId: number | null = null

const {
  longPressTriggered,
  startLongPress,
  moveLongPress,
  cancelLongPress,
  finishLongPress,
  clearResidualSelection,
  setSelectionSuppressed,
} = useLongPress()

const {
  imageActionVisible,
  imageActionUrl,
  imageActionFilename,
  saveHelperVisible,
  saveHelperUrl,
  saveHelperFilename,
  openImageAction: openImageActionBase,
  downloadImageAction,
  downloadImage,
  shareFromHelper,
  closeSaveHelper,
} = useImageActions()

interface HistoryImageItem {
  id: string
  url: string
  thumbUrl: string
  label: string
  format: string
  messageId: number
  attachmentId?: number
}

const messageThumbFailedIds = ref<Set<number>>(new Set())
const historyThumbFailedIds = ref<Set<string>>(new Set())

function onMessageThumbError(message: Message) {
  const failedUrl = messageDisplayUrl(message)
  messageThumbFailedIds.value = new Set(messageThumbFailedIds.value).add(message.id)
  recoverImage(failedUrl)
}
function onHistoryThumbError(item: HistoryImageItem) {
  const failedUrl = item.thumbUrl || item.url
  historyThumbFailedIds.value = new Set(historyThumbFailedIds.value).add(item.id)
  recoverImage(failedUrl)
}
function onAttachmentImageError(attachment: Attachment) {
  recoverImage(attachment.fileUrl)
}
function messageDisplayUrl(message: Message) {
  if (!message.imageUrl) return ''
  if (messageThumbFailedIds.value.has(message.id)) return message.imageUrl
  return getThumbnailUrl(message, 'small') || message.imageUrl
}
function historyDisplayUrl(item: HistoryImageItem) {
  if (historyThumbFailedIds.value.has(item.id)) return item.url
  return item.thumbUrl || item.url
}

// Re-arm thumbnails after a refresh delivers fresh signed URLs.
const messagesUrlKey = computed(() => store.messages
  .filter((m) => !!m.imageUrl)
  .map((m) => `${m.imageUrl ?? ''}|${m.thumbnailUrl ?? ''}`)
  .join('#'))
watch(messagesUrlKey, () => {
  messageThumbFailedIds.value = new Set()
  historyThumbFailedIds.value = new Set()
})

const activeSession = computed(() => store.sessions.find((item) => item.id === store.activeSessionId) || null)

const generatedImages = computed(() => store.messages.filter((message) => Boolean(message.imageUrl)))

const historyImages = computed<HistoryImageItem[]>(() => {
  const items: HistoryImageItem[] = []
  for (const message of store.messages) {
    if (message.imageUrl && message.status !== 'FAILED') {
      items.push({
        id: `gen-${message.id}`,
        url: message.imageUrl,
        thumbUrl: getThumbnailUrl(message, 'small'),
        label: message.drawPrompt || 'AI 生成图片',
        format: message.drawFormat || 'png',
        messageId: message.id,
      })
    }
    if (message.attachments?.length) {
      for (const attachment of message.attachments) {
        if (attachment.contentType?.startsWith('image/') && !attachment.originalName?.startsWith('history-')) {
          const ext = attachment.originalName?.split('.').pop() || 'png'
          items.push({
            id: `att-${message.id}-${attachment.id}`,
            url: attachment.fileUrl,
            thumbUrl: getAttachmentThumbnailUrl(attachment, 'small'),
            label: attachment.originalName || '用户上传图片',
            format: ext,
            messageId: message.id,
            attachmentId: attachment.id,
          })
        }
      }
    }
  }
  return items.reverse()
})

/**
 * 绘画选项集必须按**实际生效的绘画模型**推导：会话默认 → 用户默认 → 系统启用项
 * （resolvedImageProvider 已按该顺序解析）。只看「系统启用项」会在会话跟随默认时
 * 把 Gemini 的合法 `16:9` 当成 OpenAI 选项处理。
 */
const drawOptionBase = computed(() => drawOptionSets(resolvedImageProvider.value))
/** 下拉选项 = 基准选项集 ∪ 会话存储值，保证显示的就是会话里存的值。 */
const drawSizeOptions = computed(() => withStoredValue(drawOptionBase.value.size, drawSize.value))
const drawQualityOptions = computed(() => withStoredValue(drawOptionBase.value.quality, drawQuality.value))
const drawFormatOptions = computed(() => withStoredValue(drawOptionBase.value.format, drawFormat.value))
const drawOptionHints = computed(() => drawOptionWarnings({
  size: drawSize.value,
  quality: drawQuality.value,
  format: drawFormat.value,
}, drawOptionBase.value))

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
/** 会话未显式设置时实际生效的模型 id（用于发送与重生成默认值）。 */
const resolvedChatProviderId = computed(() => selectedChatProviderId.value ?? fallbackChatProvider.value?.id ?? null)
const resolvedImageProviderId = computed(() => selectedImageProviderId.value ?? fallbackImageProvider.value?.id ?? null)
const resolvedChatProvider = computed<ModelProvider | null>(() => selectedChatProviderId.value == null
  ? fallbackChatProvider.value
  : store.chatProviders.find((item) => item.id === selectedChatProviderId.value) || null)
const resolvedImageProvider = computed<ModelProvider | null>(() => selectedImageProviderId.value == null
  ? fallbackImageProvider.value
  : store.imageProviders.find((item) => item.id === selectedImageProviderId.value) || null)

/** 对话框内临时切换：对话/绘画共用同一个下拉框，按模式切换数据源。 */
const tempProviders = computed(() => mode.value === 'chat' ? store.chatProviders : store.imageProviders)
const tempDefaultProvider = computed<ModelProvider | null>(() => mode.value === 'chat'
  ? resolvedChatProvider.value
  : resolvedImageProvider.value)
// 「会话默认（X）」里的 X：取该会话实际生效的默认模型（会话默认 → 用户默认 → 系统启用项），
// 而不是无条件显示用户/系统默认，否则会出现「显示 B、实际跑 A」。
const tempDefaultLabel = computed(() => providerLabel(tempDefaultProvider.value, '系统默认'))
const tempProviderId = computed<number | null>({
  get: () => mode.value === 'chat' ? tempChatProviderId.value : tempImageProviderId.value,
  set: (value) => {
    if (mode.value === 'chat') tempChatProviderId.value = value
    else tempImageProviderId.value = value
  },
})
const referenceImageCount = computed(() => pendingAttachments.value.filter((item) => item.contentType?.startsWith('image/')).length + historyReferences.value.length)
/** Merged draft references (uploads + history) for the composer strip. */
const composerItems = computed<DrawReference[]>(() => [
  ...pendingAttachments.value.map(referenceFromUpload),
  ...historyReferences.value,
])
const editingMessage = computed(() => store.messages.find((item) => item.id === editingMessageId.value) || null)
const isEditing = computed(() => editingMessage.value != null)
const canSubmit = computed(() => !store.loading && !uploading.value && (Boolean(inputText.value.trim()) || pendingAttachments.value.length > 0 || historyReferences.value.length > 0))
const canSubmitEdit = computed(() => isEditing.value && !store.loading && !uploading.value && Boolean(inputText.value.trim()))
const activeSessionTitle = computed(() => activeSession.value?.title || 'AI 创作')
const selectedHistoryItems = computed(() =>
  selectedHistoryIds.value
    .map((id) => historyImages.value.find((item) => item.id === id))
    .filter((item): item is HistoryImageItem => item != null),
)
const referenceSelectionCount = computed(() => selectedHistoryIds.value.length)
const showOriginalCheckbox = computed(() => mode.value === 'chat' && selectedHistoryIds.value.length > 0)
const canConfirmReference = computed(() => referenceSelectionCount.value > 0 && !referenceAdding.value && !store.loading)
const referencePreviewItems = computed(() =>
  selectedHistoryItems.value.map((item) => ({
    id: item.id,
    url: historyDisplayUrl(item),
    kind: 'history' as const,
  })),
)

/**
 * 会话配置展示的是**会话里真实记录的**默认模型；会话未显式设置时保持 null，
 * 由「跟随默认」表达，而不是把解析结果冒充成会话设置。临时选择一并重置。
 */
function syncProviderSelection() {
  selectedChatProviderId.value = activeSession.value?.chatProviderId ?? null
  selectedImageProviderId.value = activeSession.value?.imageProviderId ?? null
  tempChatProviderId.value = null
  tempImageProviderId.value = null
}
function messageSpeakerName(message: Message) {
  return resolveMessageSpeakerName(message, {
    chatProviders: store.chatProviders,
    imageProviders: store.imageProviders,
  })
}
function messageTypeClass(message: Message) {
  if (message.messageType === 'DRAW_REQUEST') return 'msg-type-draw-request'
  if (message.messageType === 'DRAW_RESPONSE') return 'msg-type-draw-response'
  return 'msg-type-chat'
}

function isAssistantTextMessage(message: Message) {
  return message.role === 'ASSISTANT'
    && (message.messageType == null || message.messageType === 'CHAT')
    && !message.imageUrl
    && message.status !== 'FAILED'
    && Boolean(message.content?.trim())
}

function getLastAssistantText() {
  for (let index = store.messages.length - 1; index >= 0; index -= 1) {
    const message = store.messages[index]
    if (message && isAssistantTextMessage(message)) return message.content.trim()
  }
  return ''
}

/**
 * 齿轮面板里改绘画参数 = 改会话设置（持久生效，稀疏合并写回后端）。
 * 不做本地乐观赋值：面板绑定会话存储值，写入成功由 store 回流，失败保持原值
 * （即自动回滚）并给出可见提示。
 */
async function changeDrawSetting(patch: Partial<DrawSettings>) {
  if (!store.activeSessionId) {
    ElMessage.warning('还没有会话：发送第一条消息创建会话后即可保存。')
    return
  }
  try {
    await store.updateSessionSettings({ draw: patch })
  } catch (error: any) {
    ElMessage.error(error?.message || '保存绘画参数失败，已恢复原值')
  }
}
async function scrollToBottom() {
  await nextTick()
  if (messagesRef.value) messagesRef.value.scrollTop = messagesRef.value.scrollHeight
}

function routeSessionId(): number | null {
  const raw = route.params.id
  const value = Array.isArray(raw) ? raw[0] : raw
  const id = Number(value)
  return Number.isFinite(id) && id > 0 ? id : null
}

function routeMessageFocusId(): number | null {
  const raw = route.query.focusMessageId
  const value = Array.isArray(raw) ? raw[0] : raw
  if (typeof value !== 'string' || !/^\d+$/.test(value)) return null
  const messageId = Number(value)
  return Number.isSafeInteger(messageId) && messageId > 0 ? messageId : null
}

function beginSelection() {
  selectionGeneration += 1
  return selectionGeneration
}

function isCurrentSelection(generation: number) {
  return !disposed && selectionGeneration === generation
}

function queueRouteMessageFocus() {
  const messageId = routeMessageFocusId()
  if (messageId != null) pendingFocusMessageId = messageId
}

function applyPendingMessageFocus() {
  if (pendingFocusMessageId == null) return
  const messageId = pendingFocusMessageId
  pendingFocusMessageId = null
  store.requestMessageFocus(messageId)
}

async function selectCurrentSession(sessionId: number, generation: number) {
  if (!isCurrentSelection(generation)) return false
  await store.selectSession(sessionId)
  return isCurrentSelection(generation)
}

async function navigateToSession(id: number) {
  if (Number(route.params.id) === id) return
  await router.replace({ name: entryPrefix.value + '-chat', params: { id } })
}

async function initialize() {
  const generation = beginSelection()
  queueRouteMessageFocus()
  initializing.value = true
  try {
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
    if (!isCurrentSelection(generation)) return

    const targetId = routeSessionId()
    if (targetId != null) {
      if (!await selectCurrentSession(targetId, generation)) return
    } else if (store.activeSessionId != null) {
      const activeId = store.activeSessionId
      if (!await selectCurrentSession(activeId, generation)) return
      if (!isCurrentSelection(generation)) return
      await navigateToSession(activeId)
    } else {
      const first = store.sessions[0]
      if (first) {
        if (!await selectCurrentSession(first.id, generation)) return
        if (!isCurrentSelection(generation)) return
        await navigateToSession(first.id)
      } else {
        const session = await store.createSession()
        if (!session || !isCurrentSelection(generation)) return
        if (!await selectCurrentSession(session.id, generation)) return
        if (!isCurrentSelection(generation)) return
        await navigateToSession(session.id)
      }
    }
    if (!isCurrentSelection(generation)) return
    applyPendingMessageFocus()
    syncProviderSelection()
    await scrollToBottom()
  } catch (error: any) {
    if (!disposed) ElMessage.error(error.message || '初始化创作页面失败')
  } finally {
    // A route selection can supersede initialization before its request settles.
    // This page has no second initialization run, so it must always release the
    // initial loading state once this run finishes.
    if (!disposed) initializing.value = false
  }
}

async function createNewSession() {
  try {
    const session = await store.createSession()
    if (!session) return
    await store.selectSession(session.id)
    syncProviderSelection()
    inputText.value = ''
    pendingAttachments.value = []
    await navigateToSession(session.id)
    await scrollToBottom()
  } catch (error: any) {
    ElMessage.error(error.message || '新建会话失败')
  }
}

async function selectSession(id: number) {
  const generation = beginSelection()
  pendingFocusMessageId = null
  try {
    if (!await selectCurrentSession(id, generation)) return
    applyPendingMessageFocus()
    syncProviderSelection()
    if (!isCurrentSelection(generation)) return
    await navigateToSession(id)
    if (!isCurrentSelection(generation)) return
    await scrollToBottom()
  } catch (error: any) {
    if (!disposed) ElMessage.error(error.message || '加载会话失败')
  }
}

async function ensureSession() {
  if (store.activeSessionId != null) return true
  pendingFocusMessageId = null
  try {
    const session = await store.createSession()
    if (!session) return false
    await store.selectSession(session.id)
    syncProviderSelection()
    await navigateToSession(session.id)
    return true
  } catch (error: any) {
    ElMessage.error(error.message || '创建会话失败')
    return false
  }
}

function goSessions() {
  void router.push({ name: entryPrefix.value + '-sessions' })
}

function parseId(argument: string): number | null {
  if (!/^\d+$/.test(argument)) return null
  const id = Number(argument)
  return Number.isSafeInteger(id) && id > 0 ? id : null
}

async function showCommandHelp() {
  await ElMessageBox({
    title: '系统命令',
    message: () => h('pre', { style: 'margin: 0; white-space: pre-wrap; font: inherit; line-height: 1.65;' }, CHAT_COMMAND_HELP),
    confirmButtonText: '关闭',
  })
}

async function handleSystemCommand(prompt: string, attachments: UploadResponse[]): Promise<{ handled: boolean; keepDraft?: boolean }> {
  const command = parseChatCommand(prompt)
  if (!command) return { handled: false }
  if (attachments.length > 0 && command.name !== 'draw') {
    ElMessage.warning('系统命令不能携带附件；请移除附件后重试。')
    return { handled: true, keepDraft: true }
  }
  switch (command.name) {
    case 'help':
      await showCommandHelp()
      return { handled: true }
    case 'new': {
      pendingFocusMessageId = null
      const session = await store.createSession(command.argument || undefined)
      if (!session) return { handled: true }
      await store.selectSession(session.id)
      syncProviderSelection()
      inputText.value = ''
      pendingAttachments.value = []
      await navigateToSession(session.id)
      await scrollToBottom()
      ElMessage.success(`已切换到新会话 #${session.id}`)
      return { handled: true }
    }
    case 'sessions':
      await store.fetchSessions()
      goSessions()
      return { handled: true }
    case 'switch': {
      pendingFocusMessageId = null
      const sessionId = parseId(command.argument)
      if (sessionId == null) {
        ElMessage.warning('用法：/switch <会话ID>')
        return { handled: true }
      }
      const exists = store.sessions.some((item) => item.id === sessionId)
      if (!exists) {
        ElMessage.warning(`未找到会话 #${sessionId}`)
        return { handled: true }
      }
      await selectSession(sessionId)
      ElMessage.success(`已切换到会话 #${sessionId}`)
      return { handled: true }
    }
    case 'rename': {
      if (store.activeSessionId == null) {
        ElMessage.warning('请先创建或切换到一个会话。')
        return { handled: true }
      }
      if (!command.argument) {
        ElMessage.warning('用法：/rename <新标题>')
        return { handled: true }
      }
      const session = await store.updateSessionTitle(store.activeSessionId, command.argument)
      ElMessage.success(`会话已重命名为“${session.title}”`)
      return { handled: true }
    }
    case 'delete': {
      if (store.activeSessionId == null) {
        ElMessage.warning('当前没有可删除的会话。')
        return { handled: true }
      }
      const session = store.sessions.find((item) => item.id === store.activeSessionId)
      await ElMessageBox.confirm(`将永久删除会话“${session?.title || `#${store.activeSessionId}`}”及其中的全部消息和附件。`, '确认删除会话', {
        type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消',
      })
      await store.deleteSession(store.activeSessionId)
      const nextSession = store.sessions[0]
      if (nextSession) await selectSession(nextSession.id)
      else await createNewSession()
      ElMessage.success('会话已删除')
      return { handled: true }
    }
    case 'cancel':
      if (!store.canCancel) ElMessage.info('当前没有正在执行的请求。')
      else {
        store.cancelActiveRequest()
        ElMessage.info('正在终止请求…')
      }
      return { handled: true }
    case 'draw':
      if (!command.argument) {
        const lastPrompt = getLastAssistantText()
        const prompt = lastPrompt ? extractPromptFromAssistantText(lastPrompt) : ''
        if (!prompt) {
          ElMessage.warning('当前没有可用的 AI 回复')
          return { handled: true }
        }
        mode.value = 'draw'
        inputText.value = prompt
        void nextTick(() => {
          autoResizeTextarea()
          inputRef.value?.focus()
        })
        return { handled: true, keepDraft: true }
      }
      mode.value = 'draw'
      inputText.value = command.argument
      return { handled: true, keepDraft: true }
    case 'gen': {
      const lastPrompt = getLastAssistantText()
      if (!lastPrompt) {
        ElMessage.warning('当前没有可用的 AI 回复')
        return { handled: true }
      }
      const parsed = parseAssistantDrawSuggestion(lastPrompt)
      if (!parsed.prompt) {
        ElMessage.warning('未能从 AI 回复中解析出提示词')
        return { handled: true }
      }
      const hadSession = store.activeSessionId != null
      if (!(await ensureSession())) return { handled: true, keepDraft: !hadSession }
      try {
        await store.draw({
          prompt: parsed.prompt,
          attachmentIds: [],
          referenceUrls: [],
          imageProviderId: tempImageProviderId.value,
          size: parsed.size || drawSize.value,
          quality: parsed.quality || drawQuality.value,
          format: parsed.format || drawFormat.value,
        }, [])
        await scrollToBottom()
      } catch (error: any) {
        if (error?.name !== 'CanceledError') ElMessage.error(error.message || '图片生成失败')
      }
      return { handled: true }
    }
    default:
      // 有 UI 的端不再支持 /model、/models：模型切换走齿轮「会话配置」（会话默认）
      // 或对话框内的临时下拉框。命令仅是纯文本渠道（飞书机器人）的手段。
      if (command.rawName === 'model' || command.rawName === 'models') {
        ElMessage.warning('模型切换请使用输入框旁的模型下拉框（仅本次）或齿轮「会话配置」（会话默认）。')
        return { handled: true }
      }
      ElMessage.warning(`未知命令 /${command.rawName}；输入 /help 查看可用命令。`)
      return { handled: true, keepDraft: true }
  }
}

async function handleSubmit() {
  if (isEditing.value) {
    await handleEditSend()
    return
  }
  if (!canSubmit.value) {
    if (mode.value === 'draw') ElMessage.info('请先输入绘画描述')
    return
  }
  const prompt = inputText.value.trim()
  const attachments = [...pendingAttachments.value]
  const historyRefs = [...historyReferences.value]
  try {
    const commandResult = await handleSystemCommand(prompt, attachments)
    if (commandResult.handled) {
      if (!commandResult.keepDraft) {
        inputText.value = ''
        pendingAttachments.value = []
        historyReferences.value = []
      }
      return
    }
  } catch (error: any) {
    if (error !== 'cancel' && error !== 'close') ElMessage.error(error?.message || '执行系统命令失败')
    return
  }
  if (!(await ensureSession())) return
  inputText.value = ''
  pendingAttachments.value = []
  historyReferences.value = []
  try {
    // 临时切换只影响这一次：null 表示跟随会话默认。
    if (mode.value === 'draw') {
      await store.draw({
        prompt,
        attachmentIds: attachments.map((item) => item.id),
        referenceUrls: historyRefs.map((ref) => referenceUrlForBackend(ref.url, getAppBasePath())),
        imageProviderId: tempImageProviderId.value,
        size: drawSize.value,
        quality: drawQuality.value,
        format: drawFormat.value,
      }, [...attachments.map(referenceFromUpload), ...historyRefs])
    } else {
      await store.chat(prompt, attachments.map((item) => item.id), tempChatProviderId.value, attachments)
    }
    // 发送后回到会话默认。
    tempChatProviderId.value = null
    tempImageProviderId.value = null
    await scrollToBottom()
  } catch (error: any) {
    if (error?.name !== 'CanceledError') ElMessage.error(error.message || '请求失败，请稍后重试')
  }
}

function handleInputKeydown(event: KeyboardEvent) {
  // Edit mode: Enter inserts a newline (mobile). Sending is via the button only.
  if (isEditing.value) return
  if (event.isComposing || (!event.ctrlKey && !event.metaKey) || event.key !== 'Enter') return
  event.preventDefault()
  void handleSubmit()
}

function toggleMode() {
  mode.value = mode.value === 'draw' ? 'chat' : 'draw'
  // History references only apply to drawing; drop them when leaving draw mode.
  historyReferences.value = []
}

/** 齿轮 = 会话配置，与模式无关（三端一致）。面板直接绑定会话存储值。 */
function openSettingsPanel() {
  sessionConfigVisible.value = true
}

const refreshing = ref(false)

async function forceRefresh() {
  const id = store.activeSessionId
  if (id == null || refreshing.value) return
  refreshing.value = true
  try {
    await store.forceRefreshSession(id)
    await scrollToBottom()
  } catch (error: any) {
    if (!disposed) ElMessage.error(error.message || '刷新失败')
  } finally {
    refreshing.value = false
  }
}

function autoResizeTextarea() {
  // Fullscreen textarea fills the viewport height via flex, no auto-resize.
  if (fullscreenInput.value) return
  const el = inputRef.value
  if (!el) return
  el.style.height = 'auto'
  const lineHeight = parseInt(getComputedStyle(el).lineHeight, 10) || 20
  // Feishu-style compact composer: grow up to 6 lines.
  const maxHeight = lineHeight * 6 + 16
  el.style.height = Math.min(el.scrollHeight, maxHeight) + 'px'
  el.style.overflowY = el.scrollHeight > maxHeight ? 'auto' : 'hidden'
}

function toggleFullscreenInput() {
  fullscreenInput.value = !fullscreenInput.value
  void nextTick(() => {
    if (fullscreenInput.value) {
      fullscreenInputRef.value?.focus()
    } else {
      autoResizeTextarea()
      inputRef.value?.focus()
    }
  })
}

async function uploadFile(file: File) {
  if (mode.value === 'draw' && !file.type.startsWith('image/')) {
    ElMessage.warning('绘画模式仅支持添加图片参考图')
    return
  }
  if (mode.value === 'chat' && !file.type.startsWith('image/') && !/\.(pdf|docx?|txt)$/i.test(file.name)) {
    ElMessage.warning('对话模式支持图片、PDF、Word 和文本文件')
    return
  }
  uploadCount.value++
  try {
    pendingAttachments.value.push(await sessionApi.uploadFile(file))
  } catch (error: any) {
    ElMessage.error(error.message || '图片上传失败')
  } finally {
    uploadCount.value--
  }
}

/** Reset file input after the user picks (or cancels) files. */
function resetFileInput(input: HTMLInputElement) {
  input.value = ''
}

/**
 * Handle file selection from the composer toolbar 📎 button.
 * Called by the native file input change event — no JS click() or label forwarding.
 */
function handleFileUpload(event: Event) {
  const input = event.target as HTMLInputElement
  const files = Array.from(input.files || [])
  resetFileInput(input)
  for (const file of files) void uploadFile(file)
}

/**
 * Handle camera capture / album pick from the reference panel 📷 🖼.
 * Images upload immediately in the background and the panel returns to the
 * composer without going through the history multi-select flow.
 */
function handleImagePick(event: Event) {
  const input = event.target as HTMLInputElement
  const files = Array.from(input.files || []).filter((file) => file.type.startsWith('image/'))
  resetFileInput(input)
  if (!files.length) return
  referenceVisible.value = false
  resetReferencePanel()
  for (const file of files) void uploadFile(file)
}

/**
 * 相机/相册按钮：改为 <label> 包裹 overlaid <input type="file">（opacity:0 +
 * position:absolute; inset:0 覆盖整个按钮），用户点击按钮即原生命中 input，
 * 不依赖 JS click()。
 *
 * 兜底：部分 WebView 不转发 label→input 的原生点击（此时点击落在 label/图标/文字
 * 上，event.target 不是 input），在用户手势（@click）内同步调用 input.click()，
 * 确保 PWA（小米 Android WebAPK）也能唤起系统相机 / 相册。不能 await / 异步后再 click。
 * 若点击已由 input 原生命中（event.target === input），则跳过 click() 避免二次唤起。
 */
function triggerCamera(event?: MouseEvent) {
  if (store.loading || uploading.value || referenceAdding.value) return
  if (event && event.target === cameraInputRef.value) return
  cameraInputRef.value?.click()
}

function triggerAlbum(event?: MouseEvent) {
  if (store.loading || uploading.value || referenceAdding.value) return
  if (event && event.target === albumInputRef.value) return
  albumInputRef.value?.click()
}

// ── Cold-start file-picker priming (PWA / WebAPK only) ─────────────────────
// 小米 Android WebAPK 冷启动后的**第一次**点击（pointerdown→click）有时不会触发
// overlaid <input type="file"> 的原生选择器（首次手势的 transient activation 被
// 首帧 focus/layout 抖动吞掉），第二次起才正常。
//
// 修复：在同一个受信手势的 pointerup/touchend 阶段（早于原生 click 默认行为、且
// 手指已抬起），对**首次**点击同步重放一次 input.click() 把选择器提前唤起，随后吞掉
// 同一手势补发的可信原生 click（isTrusted）避免二次弹窗。首次之后恢复纯原生 overlay
// 路径，不影响浏览器标签页 / 飞书 WebView（isPwaEntry 门控）。
let coldStartFilePickerPrimed = false
let suppressNextNativeFileClick = false
let primeGestureActive = false
let primeGestureStartX = 0
let primeGestureStartY = 0

function primeGesturePoint(event: Event): { x: number; y: number } {
  if (typeof TouchEvent !== 'undefined' && event instanceof TouchEvent) {
    const touch = event.type === 'touchend' || event.type === 'touchcancel'
      ? event.changedTouches[0]
      : event.touches[0]
    return { x: touch?.clientX ?? 0, y: touch?.clientY ?? 0 }
  }
  const pointer = event as MouseEvent
  return { x: pointer.clientX ?? 0, y: pointer.clientY ?? 0 }
}

function primeFilePicker(input: HTMLInputElement | null | undefined) {
  if (!input || input.disabled || coldStartFilePickerPrimed) return
  coldStartFilePickerPrimed = true
  suppressNextNativeFileClick = true
  // 必须同步调用，不能 await / 异步后再 click（会丢失 user activation）。
  input.click()
}

function onFileInputPrimeStart(event: Event) {
  if (!isPwaEntry()) return
  // 新手势开始：上一次手势的抑制已不再需要（其原生 click 要么已触发、要么已丢失）。
  suppressNextNativeFileClick = false
  primeGestureActive = true
  const point = primeGesturePoint(event)
  primeGestureStartX = point.x
  primeGestureStartY = point.y
}

function onFileInputPrime(event: Event) {
  if (!isPwaEntry() || !primeGestureActive) return
  primeGestureActive = false
  // 仅处理“点按”：位移过大视为拖拽/滚动，不唤出选择器。
  const point = primeGesturePoint(event)
  const dx = point.x - primeGestureStartX
  const dy = point.y - primeGestureStartY
  if ((dx * dx) + (dy * dy) > 120) return
  primeFilePicker(event.currentTarget as HTMLInputElement)
}

function onFileInputClick(event: MouseEvent) {
  // primeFilePicker 派发的是不可信 click（isTrusted=false），必须放行以打开首个
  // 选择器；同一手势随后补发的可信原生 click 才需要吞掉，避免二次弹窗。
  if (event.isTrusted && suppressNextNativeFileClick) {
    suppressNextNativeFileClick = false
    event.preventDefault()
    event.stopPropagation()
  }
}

async function handlePaste(event: ClipboardEvent) {
  const files = Array.from(event.clipboardData?.items || [])
    .filter((item) => item.type.startsWith('image/'))
    .map((item) => item.getAsFile())
    .filter((file): file is File => file != null)
  if (!files.length) return
  event.preventDefault()
  for (const file of files) await uploadFile(file)
}

function removeAttachment(id: number) {
  pendingAttachments.value = pendingAttachments.value.filter((item) => item.id !== id)
}

function removeComposerItem(ref: DrawReference) {
  if (ref.kind === 'upload') {
    pendingAttachments.value = pendingAttachments.value.filter((a) => a.id !== ref.attachmentId)
  } else {
    historyReferences.value = historyReferences.value.filter((r) => r.key !== ref.key)
  }
}

function isHistorySelected(id: string) {
  return selectedHistoryIds.value.includes(id)
}

function toggleHistorySelection(item: HistoryImageItem) {
  if (store.loading || referenceAdding.value) return
  if (isHistorySelected(item.id)) {
    selectedHistoryIds.value = selectedHistoryIds.value.filter((id) => id !== item.id)
  } else {
    selectedHistoryIds.value = [...selectedHistoryIds.value, item.id]
  }
}

function showHistoryGrid() {
  referenceSourceTab.value = 'history'
}

function toggleReferenceFullscreen() {
  referenceFullscreen.value = !referenceFullscreen.value
}

function historyTileUrl(item: HistoryImageItem) {
  return referenceFullscreen.value ? item.url : historyDisplayUrl(item)
}

function removeHistorySelection(id: string) {
  selectedHistoryIds.value = selectedHistoryIds.value.filter((item) => item !== id)
}

function clearReferenceSelection() {
  selectedHistoryIds.value = []
  referenceUseOriginal.value = false
}

function resetReferencePanel() {
  clearReferenceSelection()
  referenceAdding.value = false
  referenceFullscreen.value = false
  referenceSourceTab.value = 'history'
}

function openReferencePreview() {
  const urls = selectedHistoryItems.value.map((item) => item.url).filter(Boolean)
  openImageViewer(urls, 0)
}

async function confirmReferenceSelection() {
  if (!canConfirmReference.value) return
  referenceAdding.value = true
  uploadCount.value++
  let added = 0
  try {
    if (mode.value === 'draw') {
      // Drawing: reuse the server-side file directly — no new attachment, no copy.
      for (const item of selectedHistoryItems.value) {
        if (historyReferences.value.some((ref) => ref.url === item.url)) continue
        historyReferences.value.push(referenceFromHistory(
          { url: item.url, thumbUrl: item.thumbUrl },
          `history-${item.messageId}.${item.format}`,
          `image/${item.format === 'jpg' ? 'jpeg' : item.format}`,
        ))
        added += 1
      }
    } else {
      // Chat: history images are real multimodal attachments (existing path).
      for (const item of selectedHistoryItems.value) {
        const attachment = await sessionApi.reuseAttachment(
          referenceUseOriginal.value ? item.url : (item.thumbUrl || item.url),
        )
        pendingAttachments.value.push(attachment)
        added += 1
      }
    }
    referenceVisible.value = false
    resetReferencePanel()
    if (added > 0) ElMessage.success(added === 1 ? '参考图已添加' : `已添加 ${added} 张参考图`)
  } catch (error: any) {
    ElMessage.error(error.message || '添加参考图失败')
  } finally {
    referenceAdding.value = false
    uploadCount.value--
  }
}

/** 会话配置：写入会话默认对话模型（持久）。失败回滚到写入前的值。 */
async function selectSessionChatProvider(id: number | null) {
  if (!store.activeSessionId) {
    ElMessage.warning('还没有会话：发送第一条消息创建会话后即可保存。')
    return
  }
  const previous = selectedChatProviderId.value
  selectedChatProviderId.value = id
  try {
    await persistSessionProviders(id, undefined)
  } catch {
    selectedChatProviderId.value = previous
  }
}

/** 会话配置：写入会话默认绘画模型（持久）。失败回滚到写入前的值。 */
async function selectSessionImageProvider(id: number | null) {
  if (!store.activeSessionId) {
    ElMessage.warning('还没有会话：发送第一条消息创建会话后即可保存。')
    return
  }
  const previous = selectedImageProviderId.value
  selectedImageProviderId.value = id
  try {
    await persistSessionProviders(undefined, id)
  } catch {
    selectedImageProviderId.value = previous
  }
}

async function persistSessionProviders(chatProviderId?: number | null, imageProviderId?: number | null) {
  try {
    await store.updateSessionProviders(chatProviderId, imageProviderId)
    ElMessage.success('会话默认模型已更新')
  } catch (error: any) {
    ElMessage.error(error?.message || '保存模型选择失败，已恢复原值')
    throw error
  }
}

function isImageAttachment(contentType: string) {
  return contentType.startsWith('image/')
}

function imageAttachmentUrls(message: Message) {
  return (message.attachments || [])
    .filter((attachment) => isImageAttachment(attachment.contentType))
    .map((attachment) => attachment.fileUrl)
}

function openImageViewer(images: string[], index = 0) {
  const validImages = images.filter(Boolean)
  if (!validImages.length) return
  imageViewerImages.value = validImages
  imageViewerIndex.value = Math.max(0, Math.min(index, validImages.length - 1))
  imageViewerVisible.value = true
}

function handleImageClick(images: string[], index = 0) {
  if (longPressTriggered.value) {
    longPressTriggered.value = false
    return
  }
  openImageViewer(images, index)
}

function openImageAction(url: string, filename = 'ai-image.png', message: Message | null = null) {
  imageActionTarget.value = message
  openImageActionBase(url, filename)
  clearResidualSelection()
  window.setTimeout(() => {
    clearResidualSelection()
    setSelectionSuppressed(false)
  }, 320)
}

/** Work-library state for a message: local override wins over the payload flag. */
function isMessageFavorited(message: Message) {
  return favoriteStore.isFavorited(message.id, message.favorited)
}

/** Save / unsave a generated image; the state reflects immediately in both ends. */
async function toggleFavorite(message: Message | null) {
  if (!message || !message.imageUrl) return
  try {
    const favorited = await favoriteStore.toggleFavorite(
      message.id,
      message.favorited,
      favoriteStore.favoriteIdFor(message.id, message.favoriteId),
    )
    ElMessage.success(favorited ? '已收藏到作品库' : '已取消收藏')
  } catch (error: any) {
    ElMessage.error(error?.message || '收藏操作失败')
  }
}

async function toggleFavoriteFromImageAction() {
  const message = imageActionTarget.value
  imageActionVisible.value = false
  await toggleFavorite(message)
}

function openMessageAction(message: Message) {
  messageActionTarget.value = message
  messageActionVisible.value = true
  clearResidualSelection()
  window.setTimeout(() => {
    clearResidualSelection()
    setSelectionSuppressed(false)
  }, 320)
}

async function handleMessageAction(action: 'copy' | 'edit' | 'resend' | 'download' | 'delete' | 'favorite' | 'generate') {
  const message = messageActionTarget.value
  messageActionVisible.value = false
  messageActionTarget.value = null
  if (!message) return
  if (action === 'copy') await copyText(messageText(message))
  else if (action === 'edit') openEdit(message)
  else if (action === 'resend') await resendMessage(message)
  else if (action === 'generate') useMessageForDrawing(message)
  else if (action === 'download' && message.imageUrl) {
    await downloadImage(message.imageUrl, `ai-image-${message.id}.${message.drawFormat || 'png'}`)
  } else if (action === 'favorite') await toggleFavorite(message)
  else if (action === 'delete') await deleteMessage(message)
}

function focusComposerForDrawing() {
  void nextTick(() => {
    autoResizeTextarea()
    inputRef.value?.focus()
  })
}

async function useMessageForDrawing(message: Message) {
  const parsed = parseAssistantDrawSuggestion(message.content || '')
  if (!parsed.prompt) {
    ElMessage.warning('未能从这条回复中解析出提示词')
    return
  }
  mode.value = 'draw'
  inputText.value = parsed.prompt
  if (parsed.size) await changeDrawSetting({ size: parsed.size })
  if (parsed.quality) await changeDrawSetting({ quality: parsed.quality })
  if (parsed.format) await changeDrawSetting({ format: parsed.format })
  await scrollToBottom()
  focusComposerForDrawing()
}

function generateAgainFromMessage(message: Message) {
  const prompt = message.drawPrompt?.trim()
  if (!prompt) return
  mode.value = 'draw'
  inputText.value = prompt
  focusComposerForDrawing()
}

function messageText(message: Message) {
  return message.messageType === 'DRAW_REQUEST'
    ? (message.drawPrompt || message.content.replace(/^绘画提示词：/, ''))
    : message.content
}

function startComposerEditing(message: Message, action: 'edit' | 'resend') {
  editingMessageId.value = message.id
  editingAction.value = action
  inputText.value = getMessageEditableText(message)
  void nextTick(() => {
    inputRef.value?.focus()
    autoResizeTextarea()
  })
}

function openEdit(message: Message) {
  startComposerEditing(message, 'edit')
}

function cancelEdit() {
  editingMessageId.value = null
  editingAction.value = null
  inputText.value = ''
}

function resetComposerDraft() {
  editingMessageId.value = null
  editingAction.value = null
  inputText.value = ''
  pendingAttachments.value = []
  historyReferences.value = []
}

async function handleEditSend() {
  const message = editingMessage.value
  const content = inputText.value.trim()
  if (!message || !content) {
    ElMessage.warning('内容不能为空')
    return
  }
  const isDraw = message.messageType === 'DRAW_REQUEST'
  // 临时切换语义：对话用输入框下拉的临时选择，绘画用本次临时选择的绘画模型。
  const chatProviderId = isDraw ? null : tempChatProviderId.value
  const imageProviderId = isDraw ? tempImageProviderId.value : null

  try {
    // Unified edit/resend: save the (possibly adjusted) prompt then re-trigger.
    await store.editMessage(message.id, content)
    await store.resendUserMessage(message.id, chatProviderId, imageProviderId)
    // Only leave edit mode once both calls succeeded; on failure the composer
    // stays in edit mode with its content intact so the user can retry.
    editingMessageId.value = null
    editingAction.value = null
    inputText.value = ''
    tempChatProviderId.value = null
    tempImageProviderId.value = null
    await scrollToBottom()
  } catch (error: any) {
    if (error?.name !== 'CanceledError') ElMessage.error(error.message || '重新发送失败，可重新点击发送重试')
  }
}

function copyTextViaExecCommand(text: string): boolean {
  const textarea = document.createElement('textarea')
  textarea.value = text
  textarea.setAttribute('readonly', '')
  textarea.style.position = 'fixed'
  textarea.style.top = '0'
  textarea.style.left = '0'
  textarea.style.width = '1px'
  textarea.style.height = '1px'
  textarea.style.padding = '0'
  textarea.style.border = '0'
  textarea.style.outline = '0'
  textarea.style.boxShadow = 'none'
  textarea.style.background = 'transparent'
  textarea.style.opacity = '0'
  document.body.appendChild(textarea)

  const selection = document.getSelection()
  const previousRange = selection && selection.rangeCount > 0 ? selection.getRangeAt(0) : null

  textarea.focus()
  textarea.select()
  textarea.setSelectionRange(0, textarea.value.length)

  let ok = false
  try {
    ok = document.execCommand('copy')
  } catch {
    ok = false
  }

  document.body.removeChild(textarea)
  if (previousRange && selection) {
    selection.removeAllRanges()
    selection.addRange(previousRange)
  } else {
    window.getSelection()?.removeAllRanges()
  }
  return ok
}

async function copyText(text: string, successMessage = '内容已复制') {
  if (!text.trim()) return

  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
      window.getSelection()?.removeAllRanges()
      ElMessage.success(successMessage)
      return
    }
  } catch {
    // Fall through to execCommand fallback (PWA / WebView / non-HTTPS).
  }

  if (copyTextViaExecCommand(text)) {
    ElMessage.success(successMessage)
    return
  }

  window.getSelection()?.removeAllRanges()
  ElMessage.error('复制失败，请手动选择复制')
}

async function deleteMessage(message: Message) {
  try {
    await ElMessageBox.confirm('确认删除此消息？', '确认删除', {
      type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消',
    })
    await store.deleteMessage(message.id)
    ElMessage.success('消息已删除')
  } catch {
    // 用户取消操作
  }
}

async function resendMessage(message: Message) {
  if (store.loading) return
  if (message.role === 'USER') {
    // Unified Feishu-style flow: resend reuses the original content in the
    // composer (editable, same model selector as normal send).
    startComposerEditing(message, 'resend')
    return
  }
  // 重新生成走统一的弹窗：默认选中这条消息当时实际使用的模型，可临时改选。
  regenerateTargetId.value = message.id
  regenerateDialogVisible.value = true
}

const regenerateTarget = computed(() => regenerateTargetId.value == null
  ? null
  : store.messages.find((item) => item.id === regenerateTargetId.value) || null)

async function confirmRegenerate(payload: { chatProviderId: number | null; imageProviderId: number | null }) {
  const target = regenerateTarget.value
  if (!target) return
  try {
    await store.regenerateMessage(target.id, payload.chatProviderId, payload.imageProviderId)
    regenerateDialogVisible.value = false
    await scrollToBottom()
  } catch (error: any) {
    if (error?.name !== 'CanceledError') ElMessage.error(error.message || '重新生成失败')
  }
}

function formatTime(value: string) {
  return formatTimeHm(value, '')
}

/** 🖼 reference button: panel with camera/album direct-add + multi-select history grid. */
function openReferenceShortcut() {
  resetReferencePanel()
  referenceVisible.value = true
}

function onComposerFocus() {
  mobileKeyboard?.setComposerFocus()
  // PWA standalone: force the composer into view after keyboard opens,
  // since some Android overlay keyboards do not trigger a layout resize.
  void nextTick(() => {
    const el = fullscreenInput.value ? fullscreenInputRef.value : inputRef.value
    if (isPwaEntry() && el) {
      el.scrollIntoView({ block: 'center', behavior: 'instant' })
    }
  })
}

function onComposerBlur() {
  // Keep focus within composer / fullscreen input from flashing chrome.
  // Layout's setComposerBlur already delays and re-checks activeElement.
  mobileKeyboard?.setComposerBlur()
}

watch(() => store.messages.length, () => {
  if (store.focusMessageId == null) void scrollToBottom()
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
watch(() => store.activeSessionId, syncProviderSelection)
// Switching sessions leaves the previous session's local editing state behind;
// clear it (and the composer draft) so returning to the old session doesn't
// re-enter edit mode with a stale draft.
watch(() => store.activeSessionId, resetComposerDraft)
watch(inputText, () => void nextTick(() => autoResizeTextarea()))
watch(mode, () => {
  // 切换对话/绘画时，上一次的临时选择不跨模式复用。
  tempChatProviderId.value = null
  tempImageProviderId.value = null
})

watch(
  () => route.params.id,
  async (id) => {
    queueRouteMessageFocus()
    const sessionId = Number(Array.isArray(id) ? id[0] : id)
    if (!Number.isFinite(sessionId) || sessionId <= 0) return
    if (store.activeSessionId === sessionId && store.selectionTargetId === sessionId) {
      return
    }
    const generation = beginSelection()
    try {
      if (!await selectCurrentSession(sessionId, generation)) return
      applyPendingMessageFocus()
      syncProviderSelection()
      if (!isCurrentSelection(generation)) return
      await scrollToBottom()
    } catch (error: any) {
      if (!disposed) ElMessage.error(error.message || '加载会话失败')
    }
  },
)
watch(
  () => route.query.focusMessageId,
  async () => {
    queueRouteMessageFocus()
    if (pendingFocusMessageId != null) applyPendingMessageFocus()
  },
)

onMounted(() => {
  document.title = 'AI 创作'
  void initialize()
  if (import.meta.env.DEV) {
    bumpDebugSample()
    window.addEventListener('resize', bumpDebugSample)
    window.visualViewport?.addEventListener('resize', bumpDebugSample)
    window.visualViewport?.addEventListener('scroll', bumpDebugSample)
    debugSampleTimer = setInterval(bumpDebugSample, 500)
  }
})

onBeforeUnmount(() => {
  if (messageFocusTimer) clearTimeout(messageFocusTimer)
  disposed = true
  selectionGeneration += 1
  cancelLongPress(true)
  setSelectionSuppressed(false)
  // Ensure layout bottom-nav returns if this page unmounts while focused.
  mobileKeyboard?.setComposerBlur()
  // Invalidate the store selection even if its request has not committed yet.
  // Polling remains active so terminal updates can refresh sessions and unread.
  store.clearActiveSession()
  document.title = originalTitle
  if (import.meta.env.DEV) {
    window.removeEventListener('resize', bumpDebugSample)
    window.visualViewport?.removeEventListener('resize', bumpDebugSample)
    window.visualViewport?.removeEventListener('scroll', bumpDebugSample)
    if (debugSampleTimer != null) {
      clearInterval(debugSampleTimer)
      debugSampleTimer = null
    }
  }
})

/** Debug info — always visible floating overlay. */
function readCssVar(name: string): string {
  if (typeof document === 'undefined') return '?'
  try {
    const val = document.documentElement.style.getPropertyValue(name)
    if (val) return val
    // Fallback: read from .feishu-layout if present
    const layout = document.querySelector('.feishu-layout') as HTMLElement | null
    return layout?.style.getPropertyValue(name) || 'not set'
  } catch { return 'err' }
}

/** Bumps so computed re-reads window / DOM geometry (no keyboard behavior change). */
const debugSampleTick = ref(0)
let debugSampleTimer: ReturnType<typeof setInterval> | null = null

function bumpDebugSample() {
  debugSampleTick.value += 1
}

function matchDisplayMode(mode: string): boolean {
  try {
    return Boolean(window.matchMedia?.(`(display-mode: ${mode})`).matches)
  } catch {
    return false
  }
}

function detectStandalone() {
  try {
    return matchDisplayMode('standalone') || Boolean((navigator as Navigator & { standalone?: boolean }).standalone)
  } catch { return false }
}

function readVirtualKeyboard(): { has: boolean; h: string; overlays: string } {
  try {
    const vk = (navigator as Navigator & {
      virtualKeyboard?: { boundingRect?: DOMRect; overlaysContent?: boolean }
    }).virtualKeyboard
    if (!vk) return { has: false, h: 'N/A', overlays: 'N/A' }
    const h = vk.boundingRect?.height
    return {
      has: true,
      h: typeof h === 'number' && Number.isFinite(h) ? String(Math.round(h)) : '0',
      overlays: typeof vk.overlaysContent === 'boolean' ? String(vk.overlaysContent) : 'N/A',
    }
  } catch {
    return { has: false, h: 'N/A', overlays: 'N/A' }
  }
}

const debugInfo = computed(() => {
  // Depend on tick so geometry re-samples after resize / vv events / interval.
  void debugSampleTick.value

  const sid = store.activeSessionId
  const s = sid != null ? store.sessions.find(item => item.id === sid) : null
  const isStandalone = typeof window !== 'undefined' && detectStandalone()
  const vv = typeof window !== 'undefined' ? window.visualViewport : null
  const layoutEl = typeof document !== 'undefined'
    ? (document.querySelector('.feishu-layout') as HTMLElement | null)
    : null
  const chatEl = typeof document !== 'undefined'
    ? (document.querySelector('.chat-page') as HTMLElement | null)
    : null
  const composerEl = typeof document !== 'undefined'
    ? (document.querySelector('.composer') as HTMLElement | null)
    : null
  const composerBottom = composerEl?.getBoundingClientRect().bottom ?? null
  const vvH = vv?.height
  const gap = (typeof vvH === 'number' && composerBottom != null)
    ? Math.round((vvH - composerBottom) * 10) / 10
    : null
  const vk = readVirtualKeyboard()
  const pwaDiagnostics = typeof window !== 'undefined'
    ? readPwaKeyboardDiagnostics({
        isPwaWorkspace: route.meta.mobileEntry === 'pwa',
        focused: mobileKeyboard?.composerFocused.value === true,
      }, window)
    : null

  const activityMs = s
    ? (parseApiDate(s.lastMessageAt || s.updatedAt)?.getTime() ?? null)
    : null
  const viewedMs = sid != null ? store.getLastViewed(sid) : null
  const gt = activityMs != null && viewedMs != null ? activityMs > viewedMs : null
  const unreadHas = sid != null ? store.unreadSessions.includes(sid) : false

  const nStandalone = (() => {
    try {
      return Boolean((navigator as Navigator & { standalone?: boolean }).standalone)
    } catch { return false }
  })()

  return {
    kbd: `colpsd=${inputChromeCollapsed.value} kbd=${mobileKeyboard?.keyboardOpen.value} focus=${mobileKeyboard?.composerFocused.value}`,
    entry: route.meta.mobileEntry ?? 'unknown',
    mode: isStandalone ? 'standalone' : 'not-standalone',
    vv: `h=${readCssVar('--vv-height')} top=${readCssVar('--vv-offset-top')} ins=${readCssVar('--vv-keyboard-inset')} open=${readCssVar('--vv-keyboard-open')}`,
    dims: `ih=${typeof window !== 'undefined' ? window.innerHeight : '?'} oh=${typeof window !== 'undefined' ? window.outerHeight : '?'} ch=${typeof document !== 'undefined' ? document.documentElement.clientHeight : '?'}`,
    dims2: `vvh=${vv?.height != null ? Math.round(vv.height) : 'N/A'} vvt=${vv?.offsetTop != null ? Math.round(vv.offsetTop) : 'N/A'} sh=${typeof screen !== 'undefined' ? screen.height : '?'} sah=${typeof screen !== 'undefined' ? screen.availHeight : '?'}`,
    dom: `lay=${layoutEl?.clientHeight ?? 'N/A'} chat=${chatEl?.clientHeight ?? 'N/A'} cbot=${composerBottom != null ? Math.round(composerBottom) : 'N/A'} gap=${gap ?? 'N/A'}`,
    api: `sa=${matchDisplayMode('standalone')} fs=${matchDisplayMode('fullscreen')} mu=${matchDisplayMode('minimal-ui')} nsa=${nStandalone} vk=${vk.has} vkh=${vk.h} vko=${vk.overlays}`,
    pwaLocation: pwaDiagnostics?.location ?? 'unavailable',
    pwaReferrer: pwaDiagnostics?.referrer ?? 'unavailable',
    pwaDisplay: `${pwaDiagnostics?.displayMode ?? 'unavailable'} nsa=${pwaDiagnostics?.navigatorStandalone ?? 'unavailable'}`,
    pwaUa: `uad=${pwaDiagnostics?.userAgentData ?? 'unavailable'} kw=${pwaDiagnostics?.userAgentKeywords ?? 'unavailable'}`,
    pwaVirtualKeyboard: pwaDiagnostics?.virtualKeyboard ?? 'unavailable',
    pwaDimensions: pwaDiagnostics?.dimensions ?? 'unavailable',
    pwaEntry: isPwaEntry() ? 'pwa' : (route.meta.mobileEntry === 'feishu' ? 'feishu' : 'mobile'),
    pwaGates: `androidRef=${pwaDiagnostics?.androidAppReferrerGate ?? 'unavailable'} allow=${pwaDiagnostics?.fallbackGate ?? 'unavailable'}`,
    red: `act=${activityMs ?? 'N/A'} view=${viewedMs ?? 'N/A'} gt=${gt ?? 'N/A'} unrd=${unreadHas}`,
    viewed: viewedMs ?? 'N/A',
    lastMsg: s?.lastMessageAt ?? s?.updatedAt ?? 'N/A',
    ex: `msg=${store.messages.length} load=${store.loading} sid=${sid}`,
  }
})
</script>

<template>
  <main
    class="chat-page"
    :class="{ 'keyboard-open': inputChromeCollapsed }"
  >
    <header class="mobile-header">
      <div class="brand-block">
        <button class="back-button" type="button" aria-label="会话列表" title="会话列表" @click="goSessions">
          <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><polyline points="15 18 9 12 15 6"/></svg>
        </button>
        <span class="brand-icon"><MagicStick /></span>
        <div class="brand-copy">
          <strong>{{ activeSessionTitle }}</strong>
          <span>{{ mode === 'draw' ? 'AI 绘画创作' : 'AI 对话助手' }}</span>
        </div>
      </div>
      <div class="header-actions">
        <button class="header-icon-button" type="button" aria-label="刷新消息" title="刷新消息" :disabled="!store.activeSessionId || refreshing || store.loading || uploading || referenceAdding" @click="forceRefresh"><RefreshRight /></button>
        <button class="header-icon-button" type="button" aria-label="新建会话" title="新建会话" @click="createNewSession"><Plus /></button>
      </div>
    </header>

    <section ref="messagesRef" class="conversation" :class="{ empty: !store.messages.length }">
      <div v-if="initializing" class="center-state">
        <span class="state-orb loading"><RefreshRight /></span>
        <strong>正在准备创作空间</strong>
        <p>正在同步会话与模型配置</p>
      </div>
      <div v-else-if="store.messages.length === 0" class="welcome-card">
        <div class="welcome-heading">
          <span class="welcome-icon">✦</span>
          <div>
            <span class="welcome-label">AI CREATIVE STUDIO</span>
            <h1>今天想创作什么？</h1>
          </div>
        </div>
        <p>输入画面描述或上传参考图，也可以切换到对话模式，让 AI 帮你完善灵感。</p>
        <div class="quick-prompts">
          <button type="button" @click="inputText = '一只橘猫坐在窗边晒太阳，电影感光影，细腻插画'">
            <span>柔和插画</span><strong>橘猫与午后阳光</strong><ArrowRight />
          </button>
          <button type="button" @click="inputText = '未来城市的夜景，霓虹灯与雨幕，赛博朋克风格'">
            <span>概念场景</span><strong>赛博朋克夜景</strong><ArrowRight />
          </button>
          <button type="button" @click="inputText = '水墨山水，云雾缭绕，留白构图，中国传统美学'">
            <span>东方美学</span><strong>云雾水墨山水</strong><ArrowRight />
          </button>
        </div>
      </div>
      <article v-for="message in store.messages" :key="message.id" :data-message-id="message.id" class="message-card" :class="[message.role.toLowerCase(), messageTypeClass(message)]">
        <div class="message-meta">
          <span :class="{ 'draw-speaker': message.messageType === 'DRAW_RESPONSE' || message.messageType === 'DRAW_REQUEST' }">{{ messageSpeakerName(message) }}</span>
          <time>{{ formatTime(message.createdAt) }}</time>
          <div v-if="message.status !== 'PENDING'" class="message-actions">
            <button v-if="message.content" type="button" title="复制内容" aria-label="复制内容" @click="copyText(messageText(message))"><CopyDocument /></button>
            <button
              v-if="isAssistantTextMessage(message)"
              type="button"
              title="用这条回复生成图片"
              aria-label="用这条回复生成图片"
              @click="useMessageForDrawing(message)"
            ><Picture /></button>
            <button v-if="message.role === 'USER'" type="button" title="编辑消息" aria-label="编辑消息" @click="openEdit(message)"><EditPen /></button>
            <button type="button" :title="message.role === 'USER' ? '再次发送' : '重新生成'" :aria-label="message.role === 'USER' ? '再次发送' : '重新生成'" @click="resendMessage(message)"><RefreshRight /></button>
            <button
              v-if="message.imageUrl"
              type="button"
              :class="{ 'favorite-active': isMessageFavorited(message) }"
              :title="isMessageFavorited(message) ? '取消收藏' : '收藏到作品库'"
              :aria-label="isMessageFavorited(message) ? '取消收藏' : '收藏到作品库'"
              :disabled="favoriteStore.isPending(message.id)"
              @click="toggleFavorite(message)"
            >
              <StarFilled v-if="isMessageFavorited(message)" />
              <Star v-else />
            </button>
            <button v-if="message.imageUrl" type="button" title="下载图片" aria-label="下载图片" @click="downloadImage(message.imageUrl || '')"><Download /></button>
            <button type="button" title="删除消息" aria-label="删除消息" @click="deleteMessage(message)"><Delete /></button>
          </div>
        </div>
        <div class="message-bubble" @touchstart="startLongPress($event, () => openMessageAction(message))" @touchmove="moveLongPress" @touchend="finishLongPress" @touchcancel="cancelLongPress(true)" @contextmenu.prevent.stop="openMessageAction(message)">
          <div v-if="message.attachments?.length" class="message-attachments">
            <template v-for="attachment in message.attachments" :key="attachment.id">
              <button
                v-if="isImageAttachment(attachment.contentType)"
                type="button"
                class="message-image-trigger"
                aria-label="查看图片"
                @click.stop="handleImageClick(imageAttachmentUrls(message), imageAttachmentUrls(message).indexOf(attachment.fileUrl))"
                @touchstart.stop="startLongPress($event, () => openImageAction(attachment.fileUrl, attachment.originalName || 'image.png'))"
                @touchmove.stop="moveLongPress"
                @touchend.stop="finishLongPress"
                @touchcancel.stop="cancelLongPress(true)"
                @contextmenu.prevent.stop="openImageAction(attachment.fileUrl, attachment.originalName || 'image.png')"
              >
                <img :src="attachment.fileUrl" alt="消息图片" loading="lazy" @error="onAttachmentImageError(attachment)">
              </button>
              <a v-else class="message-file" :href="attachment.fileUrl" target="_blank" rel="noopener"><Paperclip /> {{ attachment.originalName }}</a>
            </template>
          </div>
          <CollapsibleMessageText v-if="messageText(message) && message.status !== 'PENDING'" class="message-content" :content="messageText(message)" />
          <div v-if="message.status === 'PENDING'" class="message-loading" role="status" aria-live="polite">
            <span class="message-loading-dots" aria-hidden="true"><i></i><i></i><i></i></span>
            <em>{{ mode === 'draw' || message.messageType === 'DRAW_RESPONSE' || message.messageType === 'DRAW_REQUEST' ? '正在生成…' : '正在思考…' }}</em>
          </div>
          <button
            v-if="message.imageUrl"
            type="button"
            class="result-image mobile-image-trigger"
            aria-label="查看生成图片"
            @click.stop="handleImageClick(generatedImages.map((item) => item.imageUrl || ''), generatedImages.findIndex((item) => item.id === message.id))"
            @touchstart.stop="startLongPress($event, () => openImageAction(message.imageUrl || '', `ai-image-${message.id}.${message.drawFormat || 'png'}`, message))"
            @touchmove.stop="moveLongPress"
            @touchend.stop="finishLongPress"
            @touchcancel.stop="cancelLongPress(true)"
            @contextmenu.prevent.stop="openImageAction(message.imageUrl || '', `ai-image-${message.id}.${message.drawFormat || 'png'}`, message)"
          >
            <img :src="messageDisplayUrl(message)" alt="AI 生成图片" loading="lazy" @error="onMessageThumbError(message)">
          </button>
          <div v-if="message.messageType === 'DRAW_RESPONSE' && message.drawPrompt" class="message-draw-prompt">
            <span :title="message.drawPrompt">提示词：{{ message.drawPrompt }}</span>
            <button type="button" @click="generateAgainFromMessage(message)">再画一张</button>
          </div>
          <p v-if="message.status === 'FAILED'" class="error-text">{{ message.errorMessage || '请求失败，请稍后重试' }}</p>
        </div>
      </article>
    </section>

    <div
      v-if="(store.loading || store.canCancel)"
      class="operation-bar"
      role="status"
      aria-live="polite"
    >
      <span class="pulse-dot" aria-hidden="true"></span>
      <span class="operation-bar-text">{{ store.operationStage || (mode === 'draw' ? '正在生成图片…' : '正在等待模型回应…') }}</span>
      <button v-if="store.canCancel" type="button" @click="store.cancelActiveRequest">终止</button>
    </div>

    <footer class="composer">
      <div v-if="composerItems.length" class="attachment-strip">
        <div v-for="item in composerItems" :key="item.key" class="attachment-preview">
          <el-image v-if="isImageAttachment(item.contentType)" :src="item.thumbnailUrl || item.url" fit="cover" :preview-src-list="[item.url]" preview-teleported />
          <div v-else class="attachment-file-icon"><Paperclip /><small>{{ item.name }}</small></div>
          <button type="button" aria-label="移除附件" @click="removeComposerItem(item)"><Close /></button>
        </div>
      </div>
      <div class="composer-main">
        <textarea
          ref="inputRef"
          v-model="inputText"
          :disabled="store.loading"
          :placeholder="mode === 'draw' ? '描述你想生成的画面...' : '输入消息或 /help 查看命令'"
          rows="1"
          enterkeyhint="enter"
          @paste="handlePaste"
          @keydown="handleInputKeydown"
          @input="autoResizeTextarea"
          @focus="onComposerFocus"
          @blur="onComposerBlur"
        ></textarea>
        <button
          class="composer-expand-btn"
          type="button"
          aria-label="全屏编辑"
          title="全屏编辑"
          @click="toggleFullscreenInput"
        >
          <FullScreen aria-hidden="true" />
        </button>
      </div>
      <!-- 临时切换（仅本次）：发送后回到会话默认。 -->
      <div v-if="!isEditing" class="composer-temp-row">
        <TempModelSelect
          v-model="tempProviderId"
          :providers="tempProviders"
          :default-provider-id="tempDefaultProvider?.id ?? null"
          :default-label="tempDefaultLabel"
          :disabled="store.loading"
          :select-label="mode === 'chat' ? '临时切换对话模型' : '临时切换绘画模型'"
        />
      </div>
      <div class="composer-toolbar" role="toolbar" aria-label="创作工具">
        <template v-if="!isEditing">
          <button
            class="tool-btn mode-btn"
            type="button"
            :title="mode === 'draw' ? '当前：绘画，点击切换到对话' : '当前：对话，点击切换到绘画'"
            :aria-label="mode === 'draw' ? '当前绘画模式，点击切换到对话' : '当前对话模式，点击切换到绘画'"
            @click="toggleMode"
          >
            <Picture v-if="mode === 'draw'" aria-hidden="true" />
            <ChatDotRound v-else aria-hidden="true" />
            <span>{{ mode === 'draw' ? '绘画' : '对话' }}</span>
          </button>
          <div
            class="tool-btn-wrapper"
            :class="{ disabled: store.loading || uploading }"
            aria-label="上传文件"
            title="上传文件"
          >
            <span class="tool-btn">
              <Paperclip aria-hidden="true" />
            </span>
            <input
              type="file"
              class="sr-file-input"
              :accept="mode === 'draw' ? 'image/*' : 'image/*,.pdf,.doc,.docx,.txt'"
              multiple
              :disabled="store.loading || uploading"
              @pointerdown="onFileInputPrimeStart"
              @touchstart="onFileInputPrimeStart"
              @pointerup="onFileInputPrime"
              @touchend="onFileInputPrime"
              @click="onFileInputClick"
              @change="handleFileUpload"
            >
          </div>
          <button
            class="tool-btn"
            type="button"
            :disabled="store.loading || uploading"
            :aria-label="referenceImageCount ? `参考图（已添加 ${referenceImageCount} 张）` : '添加参考图'"
            :title="referenceImageCount ? `参考图 · ${referenceImageCount}` : '参考图'"
            @click="openReferenceShortcut"
          >
            <Picture aria-hidden="true" />
            <em v-if="referenceImageCount" class="tool-badge">{{ referenceImageCount }}</em>
          </button>
          <button
            class="tool-btn"
            type="button"
            aria-label="会话配置"
            title="会话配置（会话默认模型与绘画参数）"
            @click="openSettingsPanel"
          >
            <Setting aria-hidden="true" />
          </button>
        </template>
        <button
          v-if="isEditing"
          class="tool-btn edit-cancel-btn"
          type="button"
          aria-label="取消编辑"
          @click="cancelEdit"
        >
          取消
        </button>
        <button
          class="send-button"
          :class="{ disabled: isEditing ? !canSubmitEdit : !canSubmit }"
          type="button"
          :disabled="isEditing ? !canSubmitEdit : !canSubmit"
          :aria-label="isEditing ? '保存并重新发送' : (mode === 'draw' ? '生成图片' : '发送消息')"
          @click="handleSubmit"
        >
          <Promotion v-if="mode === 'chat'" aria-hidden="true" />
          <span>{{ isEditing ? '发送' : (mode === 'draw' ? '生成' : '发送') }}</span>
        </button>
      </div>
    </footer>

    <div v-if="fullscreenInput" class="fullscreen-input-overlay">
      <div class="fullscreen-input-header">
        <span class="fullscreen-input-title">{{ mode === 'draw' ? '输入绘画描述' : '输入消息' }}</span>
        <button type="button" class="fullscreen-input-exit" aria-label="退出全屏" @click="toggleFullscreenInput"><Close /></button>
      </div>
      <textarea
        ref="fullscreenInputRef"
        v-model="inputText"
        class="fullscreen-textarea"
        :placeholder="mode === 'draw' ? '描述你想生成的画面…' : '输入消息，或输入 /help 查看命令…'"
        @keydown="handleInputKeydown"
        @focus="onComposerFocus"
        @blur="onComposerBlur"
      ></textarea>
      <div class="fullscreen-input-footer">
        <button class="send-button" :class="{ disabled: !canSubmit }" type="button" :disabled="!canSubmit" @click="handleSubmit"><Promotion /> 发送</button>
      </div>
    </div>

    <!--
      Chat-page pattern (WeChat/Feishu): when the composer is focused / keyboard is
      open, drop bottom-nav entirely so the input is the last flex child and sits
      flush above the keyboard. Nav returns on blur / keyboard close.
    -->

    <el-drawer v-model="sessionConfigVisible" direction="btt" size="auto" class="h5-drawer session-config-drawer" :with-header="false">
      <div class="drawer-title compact">
        <div>
          <strong>会话配置</strong>
          <span>会话默认对话模型 / 绘画模型 / 绘画参数</span>
        </div>
      </div>
      <SessionConfigPanel
        :chat-providers="store.chatProviders"
        :image-providers="store.imageProviders"
        :chat-provider-id="selectedChatProviderId"
        :image-provider-id="selectedImageProviderId"
        :chat-default-label="chatDefaultLabel"
        :image-default-label="imageDefaultLabel"
        :draw-size="drawSize"
        :draw-quality="drawQuality"
        :draw-format="drawFormat"
        :draw-size-options="drawSizeOptions"
        :draw-quality-options="drawQualityOptions"
        :draw-format-options="drawFormatOptions"
        :draw-option-hints="drawOptionHints"
        :has-draw-panel="false"
        :disabled="store.loading"
        :disabled-reason="store.activeSessionId == null ? '还没有会话：发送第一条消息创建会话后，这里的设置才能保存。' : undefined"
        @update:chat-provider-id="selectSessionChatProvider"
        @update:image-provider-id="selectSessionImageProvider"
        @update:draw-size="changeDrawSetting({ size: $event })"
        @update:draw-quality="changeDrawSetting({ quality: $event })"
        @update:draw-format="changeDrawSetting({ format: $event })"
      />
    </el-drawer>

    <el-drawer
      v-model="referenceVisible"
      direction="btt"
      size="auto"
      class="h5-drawer reference-drawer"
      :class="{ 'reference-fullscreen': referenceFullscreen }"
      :with-header="false"
      @closed="resetReferencePanel"
    >
      <div class="drawer-title compact">
        <div>
          <strong>添加参考图</strong>
          <span>相机 / 相册直接添加，历史图片多选后确认</span>
        </div>
      </div>
      <div class="reference-panel">
        <div class="reference-body">
          <aside class="reference-side-rail" aria-label="图片来源">
            <label
              class="reference-side-action"
              :class="{ disabled: store.loading || uploading || referenceAdding }"
              title="拍照"
              aria-label="拍照"
              @click="triggerCamera"
            >
              <Camera aria-hidden="true" />
              <span>相机</span>
              <input
                ref="cameraInputRef"
                type="file"
                class="reference-side-file-input"
                accept="image/*"
                capture="environment"
                :disabled="store.loading || uploading || referenceAdding"
                @pointerdown="onFileInputPrimeStart"
                @touchstart="onFileInputPrimeStart"
                @pointerup="onFileInputPrime"
                @touchend="onFileInputPrime"
                @click="onFileInputClick"
                @change="handleImagePick"
              >
            </label>
            <label
              class="reference-side-action"
              :class="{ disabled: store.loading || uploading || referenceAdding }"
              title="从相册选择"
              aria-label="从相册选择"
              @click="triggerAlbum"
            >
              <Picture aria-hidden="true" />
              <span>相册</span>
              <input
                ref="albumInputRef"
                type="file"
                class="reference-side-file-input"
                accept="image/*"
                multiple
                :disabled="store.loading || uploading || referenceAdding"
                @pointerdown="onFileInputPrimeStart"
                @touchstart="onFileInputPrimeStart"
                @pointerup="onFileInputPrime"
                @touchend="onFileInputPrime"
                @click="onFileInputClick"
                @change="handleImagePick"
              >
            </label>
            <button
              type="button"
              class="reference-side-action"
              :class="{ active: referenceSourceTab === 'history' }"
              :aria-pressed="referenceSourceTab === 'history'"
              title="历史图片"
              aria-label="历史图片"
              @click="showHistoryGrid"
            >
              <Collection aria-hidden="true" />
              <span>历史图</span>
            </button>
          </aside>
          <div class="reference-main">
            <div class="reference-main-header">
              <span class="reference-main-title">历史图片</span>
              <button
                type="button"
                class="fullscreen-toggle"
                :title="referenceFullscreen ? '退出全屏' : '展开全屏'"
                :aria-label="referenceFullscreen ? '退出全屏' : '展开全屏'"
                @click="toggleReferenceFullscreen"
              >
                <FullScreen v-if="!referenceFullscreen" aria-hidden="true" />
                <template v-else>
                  <Crop aria-hidden="true" />
                  <span>退出</span>
                </template>
              </button>
            </div>
            <template v-if="historyImages.length">
              <div class="history-reference-grid">
                <button
                  v-for="item in historyImages"
                  :key="item.id"
                  type="button"
                  class="history-reference-tile"
                  :class="{ selected: isHistorySelected(item.id) }"
                  :disabled="referenceAdding || store.loading"
                  :aria-pressed="isHistorySelected(item.id)"
                  @click="toggleHistorySelection(item)"
                >
                  <el-image :src="historyTileUrl(item)" fit="cover" @error="onHistoryThumbError(item)" />
                  <span class="history-check" :class="{ checked: isHistorySelected(item.id) }" aria-hidden="true">
                    <Check v-if="isHistorySelected(item.id)" />
                  </span>
                </button>
              </div>
            </template>
            <p v-else class="reference-empty-hint">当前会话还没有历史作品，可先用左侧相机或相册添加。</p>
          </div>
        </div>
        <div class="reference-footer">
          <el-tooltip
            v-if="showOriginalCheckbox"
            content="仅对历史作品生效；本地图片始终为原图"
            placement="top"
            :show-after="200"
          >
            <label class="reference-original">
              <input v-model="referenceUseOriginal" type="checkbox">
              <span>原图</span>
            </label>
          </el-tooltip>
          <div class="reference-preview-strip" aria-label="已选参考图">
            <template v-if="referencePreviewItems.length">
              <div
                v-for="(item, index) in referencePreviewItems"
                :key="item.id"
                class="reference-preview-chip"
              >
                <el-image :src="item.url" fit="cover" />
                <em v-if="index === 0 && referenceSelectionCount > 1" class="reference-preview-count">{{ referenceSelectionCount }}</em>
                <button
                  type="button"
                  class="reference-preview-remove"
                  aria-label="移除已选图片"
                  @click.stop="removeHistorySelection(item.id)"
                >
                  <Close />
                </button>
              </div>
            </template>
            <span v-else class="reference-preview-empty">未选择图片</span>
          </div>
          <button
            type="button"
            class="reference-preview-btn"
            :disabled="!referenceSelectionCount"
            title="预览已选图片"
            @click="openReferencePreview"
          >
            <View aria-hidden="true" />
            <span>预览</span>
          </button>
          <button
            type="button"
            class="reference-add-btn"
            :class="{ active: canConfirmReference }"
            :disabled="!canConfirmReference"
            @click="confirmReferenceSelection"
          >
            {{ referenceAdding ? '添加中…' : '添加' }}
          </button>
        </div>
      </div>
    </el-drawer>

    <el-drawer v-model="imageActionVisible" direction="btt" size="auto" class="h5-drawer action-drawer" :with-header="false">
      <div class="drawer-title compact"><div><strong>图片操作</strong><span>长按图片即可再次打开此菜单</span></div></div>
      <div class="action-list">
        <button
          v-if="imageActionTarget && imageActionTarget.imageUrl"
          type="button"
          :class="{ 'favorite-active': isMessageFavorited(imageActionTarget) }"
          :disabled="favoriteStore.isPending(imageActionTarget.id)"
          @click="toggleFavoriteFromImageAction"
        >
          <StarFilled v-if="isMessageFavorited(imageActionTarget)" />
          <Star v-else />
          <span>{{ isMessageFavorited(imageActionTarget) ? '取消收藏' : '收藏到作品库' }}</span>
        </button>
        <button type="button" @click="downloadImageAction">
          <Download /><span>下载图片</span>
        </button>
        <button type="button" @click="imageActionVisible = false">
          <Close /><span>取消</span>
        </button>
      </div>
    </el-drawer>

    <el-drawer v-model="messageActionVisible" direction="btt" size="auto" class="h5-drawer action-drawer" :with-header="false">
      <div class="drawer-title compact"><div><strong>消息操作</strong><span>长按消息气泡即可打开</span></div></div>
      <div v-if="messageActionTarget" class="action-list">
        <button v-if="messageActionTarget.content" type="button" @click="handleMessageAction('copy')"><CopyDocument /><span>复制内容</span></button>
        <button
          v-if="isAssistantTextMessage(messageActionTarget)"
          type="button"
          @click="handleMessageAction('generate')"
        ><Picture /><span>用这条回复生成图片</span></button>
        <button v-if="messageActionTarget.role === 'USER'" type="button" @click="handleMessageAction('edit')"><EditPen /><span>编辑消息</span></button>
        <button type="button" @click="handleMessageAction('resend')"><RefreshRight /><span>{{ messageActionTarget.role === 'USER' ? '再次发送' : '重新生成' }}</span></button>
        <button
          v-if="messageActionTarget.imageUrl"
          type="button"
          :class="{ 'favorite-active': isMessageFavorited(messageActionTarget) }"
          :disabled="favoriteStore.isPending(messageActionTarget.id)"
          @click="handleMessageAction('favorite')"
        >
          <StarFilled v-if="isMessageFavorited(messageActionTarget)" />
          <Star v-else />
          <span>{{ isMessageFavorited(messageActionTarget) ? '取消收藏' : '收藏到作品库' }}</span>
        </button>
        <button v-if="messageActionTarget.imageUrl" type="button" @click="handleMessageAction('download')"><Download /><span>下载图片</span></button>
        <button type="button" class="danger-action" @click="handleMessageAction('delete')"><Delete /><span>删除消息</span></button>
      </div>
    </el-drawer>

    <Teleport to="body">
      <Transition name="save-helper-fade">
        <div v-if="saveHelperVisible" class="save-image-helper" role="dialog" aria-modal="true" aria-label="保存图片">
          <div class="save-image-helper-backdrop" @click="closeSaveHelper"></div>
          <div class="save-image-helper-panel">
            <header>
              <strong>保存图片</strong>
              <button type="button" aria-label="关闭" @click="closeSaveHelper"><Close /></button>
            </header>
            <p class="save-image-helper-tip">部分移动端 / 内置浏览器不支持直接下载。请<strong>长按下方图片</strong>，在弹出菜单中选择“保存图片 / 存储到相册”。也可尝试“系统分享”。</p>
            <div class="save-image-helper-preview">
              <img :src="saveHelperUrl" :alt="saveHelperFilename" draggable="false">
            </div>
            <div class="save-image-helper-actions">
              <button type="button" class="primary" @click="shareFromHelper">系统分享</button>
              <button type="button" @click="copyText(saveHelperUrl)">复制图片链接</button>
              <button type="button" @click="closeSaveHelper">关闭</button>
            </div>
          </div>
        </div>
      </Transition>
    </Teleport>
    <MobileImageViewer v-model:visible="imageViewerVisible" :images="imageViewerImages" :initial-index="imageViewerIndex" />
    <!-- Debug overlay — always visible on top -->
    <div v-if="isDev" class="debug-overlay">
      <div><code>kbd: {{ debugInfo.kbd }}</code></div>
      <div><code>entry: {{ debugInfo.entry }}  mode: {{ debugInfo.mode }}  vv: {{ debugInfo.vv }}</code></div>
      <div><code>win: {{ debugInfo.dims }}</code></div>
      <div><code>vv2: {{ debugInfo.dims2 }}</code></div>
      <div><code>dom: {{ debugInfo.dom }}</code></div>
      <div><code>api: {{ debugInfo.api }}</code></div>
      <div><code>pwa.loc: {{ debugInfo.pwaLocation }}</code></div>
      <div><code>pwa.ref: {{ debugInfo.pwaReferrer }} mode: {{ debugInfo.pwaDisplay }}</code></div>
      <div><code>pwa.ua: {{ debugInfo.pwaUa }}</code></div>
      <div><code>pwa.vk: {{ debugInfo.pwaVirtualKeyboard }}</code></div>
      <div><code>pwa.dim: {{ debugInfo.pwaDimensions }}</code></div>
      <div><code>pwa.entry: {{ debugInfo.pwaEntry }}</code></div>
      <div><code>pwa.gate: {{ debugInfo.pwaGates }}</code></div>
      <div><code>red: {{ debugInfo.red }}</code></div>
      <div><code>viewed: {{ debugInfo.viewed }}  lastMsg: {{ debugInfo.lastMsg }}</code></div>
      <div><code>{{ debugInfo.ex }}</code></div>
    </div>
  </main>

  <RegenerateDialog
    v-model:visible="regenerateDialogVisible"
    :action="regenerateTarget?.role === 'USER' ? 'resend' : 'regenerate'"
    :message="regenerateTarget"
    :chat-providers="store.chatProviders"
    :image-providers="store.imageProviders"
    :default-chat-provider-id="resolvedChatProviderId"
    :default-image-provider-id="resolvedImageProviderId"
    :loading="store.loading"
    @confirm="confirmRegenerate"
  />
</template>

<style scoped>

.back-button {
  display: grid;
  flex: 0 0 auto;
  width: 36px;
  height: 36px;
  padding: 0;
  place-items: center;
  color: #5365cc;
  cursor: pointer;
  border: 0;
  border-radius: 10px;
  background: #eef1ff;
}
.back-button svg { display: block; }

.mobile-header {
  position: relative;
  z-index: 10;
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  justify-content: space-between;
  min-height: calc(64px + env(safe-area-inset-top));
  padding: calc(10px + env(safe-area-inset-top)) 14px 10px;
  border-bottom: 1px solid rgba(225, 230, 240, .9);
  background: rgba(255, 255, 255, .92);
  box-shadow: 0 3px 16px rgba(41, 55, 94, .04);
  backdrop-filter: blur(18px);
}

.brand-block { display: flex; min-width: 0; align-items: center; gap: 11px; }
.brand-icon {
  display: grid;
  flex: 0 0 auto;
  width: 40px;
  height: 40px;
  place-items: center;
  color: #fff;
  font-size: 20px;
  border-radius: 13px;
  background: linear-gradient(145deg, #506cf1, #8b5be0);
  box-shadow: 0 8px 18px rgba(75, 91, 211, .24);
}
.brand-copy { display: flex; min-width: 0; flex-direction: column; line-height: 1.2; }
.brand-copy strong { max-width: 52vw; overflow: hidden; color: #26334e; font-size: 16px; letter-spacing: -.2px; text-overflow: ellipsis; white-space: nowrap; }
.brand-copy span { margin-top: 4px; color: #8c97aa; font-size: 11px; font-weight: 600; }
.header-actions { display: flex; flex: 0 0 auto; align-items: center; gap: 8px; }
.header-icon-button {
  display: grid;
  width: 40px;
  height: 40px;
  padding: 0;
  place-items: center;
  cursor: pointer;
  border: 0;
  border-radius: 13px;
  color: #5365cc;
  background: #eef1ff;
}
.header-icon-button:disabled { cursor: not-allowed; opacity: .5; }

.chat-page {
  --mobile-primary: #4f67e8;
  --mobile-primary-deep: #3d51c7;
  --mobile-text: #24314d;
  --mobile-muted: #7d899f;
  --mobile-border: #e5e9f2;
  /*
   * Nested inside FeishuMobileLayout's layout-content. Layout owns the fixed
   * shell + visualViewport geometry (pinShellToVisualViewport).
   *
   * Absolute-fill (not position:fixed, not height:100% alone):
   *  - A second position:fixed layer would ignore the parent shell's height
   *    shrink and leave the composer under overlay keyboards (Android WebAPK).
   *  - height:100% is flaky when the parent only has an intrinsic flex size;
   *    absolute inset:0 tracks the parent's concrete box as pinShell rewrites
   *    shell height when the soft keyboard opens in PWA standalone.
   * Feishu / in-app WebViews already resize the outer shell correctly, so the
   * same absolute-fill chain works there without a standalone-only branch.
   */
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  width: 100%;
  max-width: 100%;
  min-height: 0;
  min-width: 0;
  height: auto;
  max-height: none;
  box-sizing: border-box;
  /* Keep page non-scrolling; conversation is the scroll container. */
  overflow: hidden;
  color: var(--mobile-text);
  background:
    radial-gradient(circle at 95% -5%, rgba(106, 90, 238, .12), transparent 24rem),
    linear-gradient(180deg, #f7f9fd 0%, #f2f5fa 100%);
}
/*
 * Keyboard / composer-focus mode:
 *  - bottom-nav is removed from the layout (hideBottomNav)
 *  - composer is the last flex child → sits flush above the keyboard
 *  - drop safe-area bottom padding: the shell is already pinned above the
 *    keyboard, so env(safe-area-inset-bottom) would double-pad and push the
 *    input under the keyboard on some Android WebAPKs.
 */
.chat-page.keyboard-open .composer {
  padding-bottom: 6px;
}
.chat-page.keyboard-open .conversation {
  /* Conversation is the only scroll container; keep it shrinkable. */
  min-height: 0;
  flex: 1 1 auto;
}

.conversation, .gallery-panel {
  min-height: 0;
  flex: 1;
  overflow-x: hidden;
  overflow-y: auto;
  overscroll-behavior: contain;
  -webkit-overflow-scrolling: touch;
}
.conversation {
  display: flex;
  flex-direction: column;
  padding: 18px 14px 12px;
  scroll-behavior: smooth;
}
.conversation.empty { justify-content: center; }

.welcome-card {
  width: min(100%, 620px);
  margin: auto;
  padding: 22px 18px 18px;
  border: 1px solid rgba(225, 230, 242, .96);
  border-radius: 24px;
  background: rgba(255, 255, 255, .88);
  box-shadow: 0 16px 38px rgba(48, 62, 108, .08);
  backdrop-filter: blur(12px);
}
.welcome-heading { display: flex; align-items: center; gap: 13px; margin-bottom: 12px; }
.welcome-icon {
  display: grid;
  flex: 0 0 auto;
  width: 50px;
  height: 50px;
  place-items: center;
  color: #fff;
  font-size: 26px;
  border-radius: 17px;
  background: linear-gradient(145deg, #536cf0, #9b5ae4);
  box-shadow: 0 10px 22px rgba(87, 91, 218, .22);
}
.welcome-label { color: #6375d9; font-size: 9px; font-weight: 800; letter-spacing: .13em; }
.welcome-card h1 { margin: 3px 0 0; color: #25324e; font-size: 22px; line-height: 1.25; letter-spacing: -.5px; }
.welcome-card > p { margin: 0; color: #7f8a9f; font-size: 13px; line-height: 1.65; }
.quick-prompts { display: grid; gap: 9px; margin-top: 18px; }
.quick-prompts button {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  min-height: 58px;
  padding: 10px 12px;
  color: #59657d;
  text-align: left;
  cursor: pointer;
  border: 1px solid #e7eaf3;
  border-radius: 14px;
  background: #f9faff;
}
.quick-prompts button span, .quick-prompts button strong { grid-column: 1; }
.quick-prompts button span { color: #98a0b1; font-size: 10px; font-weight: 700; }
.quick-prompts button strong { margin-top: 2px; color: #44506a; font-size: 13px; }
.quick-prompts button > svg { grid-column: 2; grid-row: 1 / 3; width: 16px; align-self: center; color: #7b89dd; }

.message-card { width: fit-content; max-width: min(92%, 680px); margin: 0 0 16px; align-self: flex-start; }
.message-card.message-search-hit {
  position: relative;
  border-radius: 14px;
  animation: message-search-highlight 2.5s ease-out;
}

@keyframes message-search-highlight {
  0%, 35% { background: rgba(255, 221, 115, .36); box-shadow: 0 0 0 5px rgba(255, 209, 77, .2); }
  100% { background: transparent; box-shadow: 0 0 0 5px transparent; }
}
.message-meta > span.draw-speaker { color: #6b5bd4; }
.message-card.msg-type-draw-response .message-bubble { border-color: #ddd6ff; background: linear-gradient(180deg, rgba(248, 246, 255, .98), rgba(255, 255, 255, .96)); }
.message-card.msg-type-draw-request .message-bubble { border-style: dashed; border-color: #cfc8f5; }
.message-meta { display: flex; min-width: 0; flex-wrap: wrap; align-items: center; gap: 7px; margin: 0 4px 6px; color: #a2aabd; font-size: 10px; }
.message-meta > span { color: #6c7890; font-weight: 800; }
.message-meta time { color: #a6aec0; }
.message-bubble {
  min-width: 54px;
  padding: 12px 13px;
  border: 1px solid #e6eaf2;
  border-radius: 7px 18px 18px 18px;
  background: rgba(255, 255, 255, .96);
  box-shadow: 0 7px 20px rgba(42, 55, 97, .055);
}
.message-card.user .message-bubble {
  color: #fff;
  border: 0;
  border-radius: 18px 18px 7px 18px;
  background: linear-gradient(140deg, #536ceb, #7759d5);
  box-shadow: 0 9px 22px rgba(72, 76, 190, .18);
}
.message-content { margin: 0; font-size: 13px; line-height: 1.65; white-space: pre-wrap; word-break: break-word; }
.message-attachments { display: flex; flex-wrap: wrap; gap: 7px; margin-bottom: 9px; }
.message-attachments :deep(.el-image), .message-image-trigger { width: 76px; height: 76px; overflow: hidden; border-radius: 11px; }
.message-image-trigger, .gallery-image-trigger { display: block; padding: 0; cursor: pointer; border: 0; background: transparent; }
.message-image-trigger img, .gallery-image-trigger img { display: block; width: 100%; height: 100%; object-fit: cover; }
.message-file { display: inline-flex; align-items: center; gap: 6px; max-width: 100%; padding: 7px 9px; overflow: hidden; color: #5366d3; font-size: 11px; text-decoration: none; text-overflow: ellipsis; white-space: nowrap; border: 1px solid #e3e7f5; border-radius: 9px; background: #f7f8ff; }
.message-card.user .message-file { color: #fff; border-color: rgba(255, 255, 255, .25); background: rgba(255, 255, 255, .12); }
.message-loading {
  display: inline-flex;
  min-height: 28px;
  align-items: center;
  gap: 8px;
  padding: 4px 2px;
  color: #6d7893;
  font-size: 12px;
  font-style: normal;
  font-weight: 650;
}
.message-loading em { font-style: normal; }
.message-loading-dots { display: inline-flex; gap: 4px; }
.message-loading-dots i {
  display: block;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #7f8db0;
  animation: bounce 1.2s infinite ease-in-out;
}
.message-loading-dots i:nth-child(2) { animation-delay: .15s; }
.message-loading-dots i:nth-child(3) { animation-delay: .3s; }
.result-image { position: relative; width: min(100%, 480px); margin-top: 10px; overflow: hidden; border: 0; border-radius: 13px; background: #f1f3f8; }
.result-image img { display: block; width: 100%; max-height: 60vh; object-fit: contain; }
.message-draw-prompt { display: flex; align-items: center; gap: 7px; margin-top: 8px; padding: 7px 9px; color: #7c7898; font-size: 11px; border: 1px solid #e4e0f7; border-radius: 10px; background: #faf8ff; }
.message-draw-prompt > span { min-width: 0; flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.message-draw-prompt button { flex: 0 0 auto; padding: 4px 8px; color: #5b6ee0; font-size: 11px; font-weight: 700; cursor: pointer; border: 0; border-radius: 8px; background: #e9edff; }
.error-text { margin: 8px 0 0; color: #e15d6d; font-size: 11px; }
.message-actions { display: inline-flex; align-items: center; gap: 1px; margin-left: auto; opacity: 1; }
.message-actions button {
  display: grid;
  width: 27px;
  height: 27px;
  padding: 0;
  place-items: center;
  color: #7e89a3;
  cursor: pointer;
  border: 0;
  border-radius: 8px;
  background: transparent;
}
.message-actions button:active { color: #5366da; background: #edf0ff; }

.gallery-panel { padding: 17px 14px 20px; }
.section-heading { display: flex; align-items: flex-end; justify-content: space-between; max-width: 820px; margin: 0 auto 14px; }
.section-heading > div { display: flex; flex-direction: column; gap: 2px; }
.section-heading span { color: #8591a9; font-size: 10px; font-weight: 800; letter-spacing: .12em; }
.section-heading strong { color: #2e3b58; font-size: 20px; }
.section-heading small { padding: 4px 9px; color: #5a6bd0; font-size: 11px; font-weight: 800; border-radius: 999px; background: #e9edff; }
.image-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 11px; max-width: 820px; margin: 0 auto; }
.image-tile { min-width: 0; overflow: hidden; border: 1px solid #e4e8f1; border-radius: 16px; background: #fff; box-shadow: 0 8px 20px rgba(47, 60, 101, .06); }
.image-tile > .gallery-image-trigger { display: block; width: 100%; aspect-ratio: 1; background: #eef1f7; }
.image-info { padding: 9px; }
.image-tile time { color: #9ca5b7; font-size: 9px; }
.image-tile p { display: -webkit-box; min-height: 34px; margin: 4px 0 8px; overflow: hidden; color: #5c6780; font-size: 11px; line-height: 1.5; -webkit-box-orient: vertical; -webkit-line-clamp: 2; }
.gallery-actions { display: flex; gap: 6px; }
.gallery-actions button { display: inline-flex; flex: 1; min-width: 0; min-height: 32px; align-items: center; justify-content: center; gap: 4px; padding: 4px 6px; color: #65718e; font-size: 10px; cursor: pointer; border: 0; border-radius: 9px; background: #f1f3f9; }
.gallery-long-press-tip { display: inline-flex; flex: 1; min-width: 0; min-height: 32px; align-items: center; justify-content: center; color: #a0a8b8; font-size: 10px; border-radius: 9px; background: #f7f8fb; }

.center-state { display: flex; min-height: 180px; flex-direction: column; align-items: center; justify-content: center; gap: 8px; color: #5e6c86; text-align: center; }
.center-state p { margin: 0; color: #969fb1; font-size: 12px; }
.state-orb { display: grid; width: 52px; height: 52px; margin-bottom: 3px; place-items: center; color: #6275db; font-size: 23px; border-radius: 17px; background: #e9edff; }
.state-orb.loading { animation: spin 1s linear infinite; }
.gallery-empty { height: calc(100% - 58px); }
.gallery-empty button { min-height: 38px; margin-top: 7px; padding: 0 16px; color: #fff; font-size: 12px; font-weight: 700; cursor: pointer; border: 0; border-radius: 11px; background: var(--mobile-primary); }

.operation-bar {
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  gap: 8px;
  margin: 0 12px 8px;
  padding: 10px 12px;
  color: #6f5a16;
  font-size: 12px;
  font-weight: 650;
  border: 1px solid #f0d48a;
  border-radius: 14px;
  background: linear-gradient(180deg, #fff8e8, #fffaf0);
  box-shadow: 0 4px 14px rgba(180, 130, 20, .08);
}
.operation-bar-text { min-width: 0; flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.operation-bar .pulse-dot { flex: 0 0 auto; width: 8px; height: 8px; border-radius: 50%; background: #e8a01b; animation: pulse 1s infinite ease-in-out; }
.operation-bar button {
  flex: 0 0 auto;
  min-height: 30px;
  margin-left: 2px;
  padding: 0 10px;
  color: #b36d00;
  font-size: 12px;
  font-weight: 800;
  cursor: pointer;
  border: 1px solid #f0d48a;
  border-radius: 999px;
  background: #fff;
}
.account-tip {
  margin: 0 0 4px;
  padding: 10px 12px;
  color: #6d7890;
  font-size: 12px;
  line-height: 1.55;
  border-radius: 12px;
  background: #eef3ff;
}

.mode-toggle-bar {
  display: none;
}
.composer {
  position: relative;
  z-index: 8;
  flex: 0 0 auto;
  padding: 8px 12px max(8px, env(safe-area-inset-bottom, 0px));
  border-top: 1px solid rgba(223, 228, 239, .94);
  background: rgba(255, 255, 255, .96);
  box-shadow: 0 -8px 24px rgba(42, 54, 93, .055);
  backdrop-filter: blur(18px);
}
.composer-temp-row {
  display: flex;
  min-width: 0;
  align-items: center;
  margin: 2px 2px 6px;
}
.composer-toolbar {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 4px;
  margin-top: 6px;
}
.tool-btn-wrapper {
  position: relative;
  display: inline-flex;
  flex: 0 0 auto;
}
.tool-btn-wrapper.disabled {
  opacity: .45;
  cursor: not-allowed;
  pointer-events: none;
}
.tool-btn {
  position: relative;
  display: inline-flex;
  flex: 0 0 auto;
  min-width: 36px;
  min-height: 36px;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 0 8px;
  color: #657080;
  font-size: 12px;
  font-weight: 700;
  cursor: pointer;
  border: 0;
  border-radius: 10px;
  background: transparent;
}
.tool-btn:disabled,
.tool-btn.disabled {
  opacity: .45;
  cursor: not-allowed;
  pointer-events: none;
}
.tool-btn.tool-file-label {
  margin: 0;
}
.sr-file-input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  padding: 0;
  margin: 0;
  overflow: hidden;
  opacity: 0.01;
  z-index: 1;
  cursor: pointer;
  border: 0;
  touch-action: manipulation;
}
/* Overlaid camera / album input: transparent but covers the whole button
   (opacity:0 + absolute inset:0), so a native tap hits the input directly —
   no JS click() required, and it stays inside the visible viewport for PWA. */
.reference-side-file-input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  padding: 0;
  opacity: 0;
  cursor: pointer;
  border: 0;
  touch-action: manipulation;
}
.tool-btn :deep(svg) {
  width: 20px;
  height: 20px;
}
.tool-btn.mode-btn {
  color: #4e62d2;
  background: #eef1ff;
  padding: 0 10px;
}
.tool-btn.mode-btn span {
  font-size: 12px;
  line-height: 1;
}
.edit-cancel-btn {
  color: #7a8498;
  background: #f0f2f7;
}
.edit-cancel-btn:active { color: #55627c; background: #e6eaf2; }
.tool-badge {
  position: absolute;
  top: 2px;
  right: 2px;
  min-width: 14px;
  height: 14px;
  padding: 0 3px;
  color: #fff;
  font-size: 9px;
  font-style: normal;
  font-weight: 800;
  line-height: 14px;
  text-align: center;
  border-radius: 99px;
  background: #5b8ff9;
}
.draw-status-bar { display: none; }
.chat-status-bar { display: none; }
.draw-status-chip { display: none; }
.draw-settings-fields { display: grid; gap: 12px; padding: 14px 0 4px; }
.draw-settings-fields label { display: grid; grid-template-columns: 86px minmax(0, 1fr); min-height: 44px; align-items: center; gap: 10px; color: #65718a; font-size: 12px; font-weight: 700; }
.draw-settings-fields :deep(.el-select) { width: 100%; }
.draw-settings-fields :deep(.el-input__wrapper) { min-height: 44px; border-radius: 12px; box-shadow: 0 0 0 1px #e1e6ef inset; }
.draw-options-inline { margin: -2px 0 8px; padding: 0 2px; }
.draw-options-summary { display: flex; width: 100%; min-height: 29px; align-items: center; gap: 7px; padding: 0 7px; color: #77829a; font-size: 10px; text-align: left; cursor: pointer; border: 0; border-radius: 8px; background: #f5f7fb; }
.draw-options-summary strong { min-width: 0; overflow: hidden; color: #596681; font-size: 10px; font-weight: 700; text-overflow: ellipsis; white-space: nowrap; }
.draw-options-summary i { margin-left: auto; color: #8d98ac; font-size: 16px; font-style: normal; line-height: 1; transform: translateY(-2px); transition: transform .18s ease; }
.draw-options-summary i.expanded { transform: rotate(180deg) translateY(2px); }
.draw-options-inline-fields { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 6px; padding: 7px 2px 0; }
.draw-options-inline-fields label { display: flex; min-width: 0; flex-direction: column; gap: 3px; color: #8b95a8; font-size: 9px; font-weight: 700; }
.draw-options-inline-fields :deep(.el-select) { width: 100%; }
.draw-options-inline-fields :deep(.el-input__wrapper) { min-height: 29px; padding: 0 7px; border-radius: 8px; box-shadow: 0 0 0 1px #e1e6ef inset; }
.draw-options-inline-fields :deep(.el-input__inner) { font-size: 11px; }
.mode-switch { display: flex; flex: 0 0 auto; padding: 3px; border-radius: 11px; background: #f0f2f7; }
.mode-switch button, .tool-button, .model-trigger { display: inline-flex; min-height: 28px; align-items: center; justify-content: center; gap: 4px; padding: 0 6px; color: #7e899e; font-size: 10px; font-weight: 700; cursor: pointer; border: 0; border-radius: 8px; background: transparent; }
.mode-switch button.active { color: #4e62d2; background: #fff; box-shadow: 0 2px 7px rgba(62, 76, 133, .1); }
.tool-button { flex: 0 0 auto; padding: 0 6px; color: #68758c; background: #f3f5f9; }
.model-trigger { min-width: 0; max-width: 190px; margin-left: auto; padding: 0 7px 0 9px; color: #65718a; background: #f3f5f9; }
.model-trigger span { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.model-chevron { width: 6px; height: 6px; flex: 0 0 auto; margin: -3px 2px 0 3px; border-right: 1.5px solid currentColor; border-bottom: 1.5px solid currentColor; opacity: .72; transform: rotate(45deg); }
.attachment-strip { display: flex; gap: 8px; margin: 0 0 8px; padding-top: 3px; overflow-x: auto; }
.attachment-preview { position: relative; flex: 0 0 auto; width: 50px; height: 50px; }
.attachment-preview :deep(.el-image) { display: block; width: 50px; height: 50px; overflow: hidden; border: 1px solid #e0e5ef; border-radius: 11px; }
.attachment-preview > button { position: absolute; top: -5px; right: -5px; display: grid; width: 19px; height: 19px; padding: 0; place-items: center; color: #fff; cursor: pointer; border: 2px solid #fff; border-radius: 50%; background: #5e6b8c; }
.attachment-preview > button :deep(svg) { width: 10px; }
.attachment-file-icon { display: flex; width: 50px; height: 50px; align-items: center; justify-content: center; flex-direction: column; gap: 2px; overflow: hidden; color: #6372d4; border: 1px solid #e3e7f4; border-radius: 11px; background: #f1f3ff; }
.attachment-file-icon small { max-width: 42px; overflow: hidden; color: #77819a; font-size: 7px; text-overflow: ellipsis; white-space: nowrap; }
.composer-main {
  display: flex;
  min-height: 42px;
  align-items: flex-end;
  gap: 7px;
  padding: 8px 12px;
  border: 1px solid #dfe4ee;
  border-radius: 16px;
  background: #f7f9fc;
  transition: border-color .18s, box-shadow .18s;
}
.composer-main:focus-within { border-color: #aeb8ed; box-shadow: 0 0 0 3px rgba(83, 103, 232, .08); }
.composer-main textarea {
  flex: 1;
  min-width: 0;
  max-height: 148px;
  padding: 2px 0;
  color: #35415d;
  font: inherit;
  font-size: 15px;
  line-height: 1.45;
  resize: none;
  border: 0;
  outline: 0;
  background: transparent;
}
.composer-main textarea::placeholder { color: #a1a9b8; }
.composer-expand-btn {
  display: grid;
  flex: 0 0 auto;
  width: 32px;
  height: 32px;
  padding: 0;
  place-items: center;
  color: #8a94a8;
  cursor: pointer;
  border: 0;
  border-radius: 9px;
  background: transparent;
}
.composer-expand-btn:active { color: #5366da; background: #e9edf5; }
.composer-expand-btn :deep(svg) { width: 18px; height: 18px; }
.upload-button, .send-button { display: inline-flex; flex: 0 0 auto; align-items: center; justify-content: center; padding: 0; cursor: pointer; border: 0; border-radius: 10px; }
.upload-button { color: #69758e; background: #e9edf4; width: 30px; height: 30px; }
.upload-button:disabled { opacity: .5; }
.send-button {
  margin-left: auto;
  min-width: 64px;
  height: 36px;
  gap: 4px;
  padding: 0 14px;
  color: #fff;
  font-size: 13px;
  font-weight: 700;
  background: linear-gradient(140deg, #526bea, #7657d4);
  box-shadow: 0 5px 13px rgba(72, 83, 202, .24);
}
.send-button :deep(svg) { width: 15px; height: 15px; }
.send-button.disabled { color: #aab1c1; background: #e6eaf1; box-shadow: none; }
.composer-hint { display: none; }
.reference-panel {
  display: grid;
  gap: 10px;
  padding-top: 4px;
}
.reference-body {
  display: flex;
  min-height: min(46vh, 360px);
  overflow: hidden;
  border: 1px solid #e7ebf3;
  border-radius: 14px;
  background: #fff;
}
.reference-side-rail {
  display: flex;
  flex: 0 0 64px;
  flex-direction: column;
  align-items: center;
  justify-content: flex-start;
  gap: 18px;
  padding: 18px 8px;
  background: #2f3545;
}
.reference-side-action {
  position: relative;
  display: flex;
  width: 100%;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  margin: 0;
  padding: 8px 4px;
  color: #f4f6fb;
  font: inherit;
  font-size: 11px;
  font-weight: 700;
  text-align: center;
  cursor: pointer;
  border: 0;
  border-radius: 12px;
  background: transparent;
}
.reference-side-action.disabled {
  opacity: .45;
  cursor: not-allowed;
  pointer-events: none;
}
.reference-side-action.active {
  color: #fff;
  background: rgba(255, 255, 255, .14);
  box-shadow: inset 0 0 0 1px rgba(255, 255, 255, .22);
}
.reference-side-action :deep(svg) {
  width: 22px;
  height: 22px;
}
.reference-main {
  display: flex;
  min-width: 0;
  flex: 1;
  flex-direction: column;
  padding: 10px;
  background: #fff;
  overflow: hidden;
}
.reference-main-header {
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}
.reference-main-title {
  color: #5d6a84;
  font-size: 12px;
  font-weight: 700;
}
.reference-empty-hint {
  display: grid;
  min-height: 180px;
  place-items: center;
  margin: 0;
  padding: 16px 12px;
  color: #9aa3b5;
  font-size: 12px;
  line-height: 1.5;
  text-align: center;
}
.reference-footer {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 56px;
  padding: 4px 2px 2px;
}
.reference-original {
  display: inline-flex;
  flex: 0 0 auto;
  align-items: center;
  gap: 6px;
  margin: 0;
  color: #5d6a84;
  font-size: 12px;
  font-weight: 700;
  white-space: nowrap;
  cursor: pointer;
}
.reference-original input {
  width: 15px;
  height: 15px;
  accent-color: #536bea;
}
.reference-preview-strip {
  display: flex;
  flex: 1;
  min-width: 0;
  align-items: center;
  gap: 8px;
  overflow-x: auto;
  padding: 2px 0;
}
.reference-preview-empty {
  color: #a0a8b8;
  font-size: 12px;
}
.reference-preview-chip {
  position: relative;
  flex: 0 0 auto;
  width: 40px;
  height: 40px;
}
.reference-preview-chip :deep(.el-image) {
  display: block;
  width: 40px;
  height: 40px;
  overflow: hidden;
  border: 1px solid #dfe4ef;
  border-radius: 10px;
}
.reference-preview-count {
  position: absolute;
  top: -5px;
  right: -5px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  color: #fff;
  font-size: 10px;
  font-style: normal;
  font-weight: 800;
  line-height: 16px;
  text-align: center;
  border-radius: 99px;
  background: #5b8ff9;
}
.reference-preview-remove {
  position: absolute;
  top: -5px;
  left: -5px;
  display: grid;
  width: 16px;
  height: 16px;
  place-items: center;
  padding: 0;
  color: #fff;
  cursor: pointer;
  border: 0;
  border-radius: 50%;
  background: rgba(55, 64, 88, .88);
}
.reference-preview-remove :deep(svg) {
  width: 10px;
  height: 10px;
}
.reference-preview-btn,
.reference-add-btn {
  display: inline-flex;
  min-height: 36px;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 0 12px;
  font-size: 12px;
  font-weight: 750;
  cursor: pointer;
  border: 0;
  border-radius: 10px;
}
.reference-preview-btn {
  color: #5a6790;
  background: #eef1f7;
}
.reference-preview-btn:disabled,
.reference-add-btn:disabled {
  opacity: .5;
  cursor: not-allowed;
}
.reference-preview-btn :deep(svg) {
  width: 15px;
  height: 15px;
}
.reference-add-btn {
  min-width: 68px;
  color: #fff;
  background: #c5cad6;
}
.reference-add-btn.active {
  background: linear-gradient(140deg, #536bea, #7657d4);
  box-shadow: 0 4px 10px rgba(83, 96, 229, .2);
}

.fullscreen-toggle {
  display: inline-flex;
  flex: 0 0 auto;
  min-width: 26px;
  min-height: 26px;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 0 7px;
  color: #8892a8;
  font-size: 11px;
  font-weight: 700;
  cursor: pointer;
  border: 0;
  border-radius: 9px;
  background: transparent;
  transition: background .15s;
}
.fullscreen-toggle:active { background: #e3e8f2; }
.fullscreen-toggle:disabled { opacity: .4; cursor: not-allowed; }
.fullscreen-toggle svg { width: 15px; height: 15px; }

.fullscreen-input-overlay {
  position: fixed;
  z-index: 1000;
  inset: 0;
  display: flex;
  flex-direction: column;
  background: #f7f9fd;
  padding: env(safe-area-inset-top, 0px) 0 env(safe-area-inset-bottom, 0px);
}
.fullscreen-input-header {
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  justify-content: space-between;
  min-height: 56px;
  padding: 10px 16px;
  border-bottom: 1px solid #e5e9f2;
  background: rgba(255, 255, 255, .96);
  backdrop-filter: blur(18px);
}
.fullscreen-input-title { color: #2e3b58; font-size: 16px; font-weight: 700; }
.fullscreen-input-exit {
  display: grid;
  width: 38px;
  height: 38px;
  padding: 0;
  place-items: center;
  color: #5a6a8a;
  cursor: pointer;
  border: 0;
  border-radius: 11px;
  background: #edf0f6;
}
.fullscreen-textarea {
  flex: 1;
  display: block;
  width: 100%;
  margin: 0;
  padding: 18px 16px;
  color: #2e3b58;
  font: inherit;
  font-size: 16px;
  line-height: 1.6;
  resize: none;
  border: 0;
  outline: 0;
  background: transparent;
  box-sizing: border-box;
}
.fullscreen-textarea::placeholder { color: #a1a9b8; }
.fullscreen-input-footer {
  flex: 0 0 auto;
  display: flex;
  justify-content: flex-end;
  padding: 10px 16px calc(10px + env(safe-area-inset-bottom, 0px));
  border-top: 1px solid #e5e9f2;
  background: rgba(255, 255, 255, .96);
  backdrop-filter: blur(18px);
}
.fullscreen-input-footer .send-button { width: auto; min-width: 80px; padding: 0 18px; font-size: 14px; font-weight: 700; gap: 6px; }

:deep(.h5-drawer.el-drawer) { max-width: 760px; margin: 0 auto; border-radius: 24px 24px 0 0; background: #fff; box-shadow: 0 -18px 50px rgba(30, 42, 78, .2); }
:deep(.h5-drawer .el-drawer__body) { padding: 18px 16px calc(18px + env(safe-area-inset-bottom)); overflow-y: auto; }
/* Fullscreen history picker: expand the reference drawer to the whole viewport. */
:deep(.reference-drawer.reference-fullscreen.el-drawer) {
  height: 100% !important;
  max-width: none !important;
  max-height: 100vh;
  border-radius: 0;
}
:deep(.reference-drawer.reference-fullscreen .el-drawer__body) {
  display: flex;
  flex-direction: column;
  height: 100%;
  overflow: hidden;
  padding: 14px 14px calc(14px + env(safe-area-inset-bottom));
  box-sizing: border-box;
}
.reference-drawer.reference-fullscreen .reference-panel {
  flex: 1;
  min-height: 0;
  grid-template-rows: minmax(0, 1fr) auto;
}
.reference-drawer.reference-fullscreen .reference-body {
  min-height: 0;
}
.reference-drawer.reference-fullscreen .reference-main {
  flex: 1;
  min-height: 0;
}
.reference-drawer.reference-fullscreen .history-reference-grid {
  flex: 1;
  max-height: none;
}
/* Model picker: fixed panel height + internal list scroll so many models stay selectable on short screens. */
:deep(.model-drawer.el-drawer) {
  height: 68% !important;
  max-height: min(78vh, 720px);
}
:deep(.model-drawer .el-drawer__body) {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  overflow: hidden;
  padding-top: 14px;
  padding-bottom: calc(12px + env(safe-area-inset-bottom));
  box-sizing: border-box;
}
.drawer-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 2px 2px 15px;
  border-bottom: 1px solid #edf0f5;
  -webkit-user-select: none;
  user-select: none;
  -webkit-touch-callout: none;
}
.drawer-title > div { display: flex; min-width: 0; flex-direction: column; gap: 3px; }
.drawer-title strong { color: #303d58; font-size: 17px; -webkit-user-select: none; user-select: none; }
.drawer-title span { color: #929bad; font-size: 11px; -webkit-user-select: none; user-select: none; }
.drawer-title > button { display: inline-flex; flex: 0 0 auto; min-height: 36px; align-items: center; gap: 5px; padding: 0 11px; color: #5064d2; font-size: 12px; font-weight: 700; cursor: pointer; border: 0; border-radius: 10px; background: #edf0ff; }
.drawer-title.compact { flex: 0 0 auto; padding-bottom: 13px; }
.session-list { padding-top: 9px; }
.session-row, .model-row { display: flex; width: 100%; min-height: 58px; align-items: center; gap: 8px; padding: 7px 6px 7px 10px; color: #51607b; text-align: left; border: 0; border-bottom: 1px solid #eff1f5; background: transparent; }
.session-row.active { border-radius: 12px; background: #f2f4ff; }
.session-select { display: flex; min-width: 0; flex: 1; flex-direction: column; gap: 3px; padding: 6px 0; color: inherit; text-align: left; cursor: pointer; border: 0; background: transparent; }
.session-select span { overflow: hidden; font-size: 13px; font-weight: 750; text-overflow: ellipsis; white-space: nowrap; }
.session-select small { color: #9ba4b6; font-size: 10px; }
.session-action { display: grid; flex: 0 0 auto; width: 34px; height: 34px; padding: 0; place-items: center; color: #919caf; cursor: pointer; border: 0; border-radius: 10px; background: #f3f5f8; }
.session-action.danger { color: #d0717d; background: #fff2f4; }
.session-row > svg { flex: 0 0 auto; width: 18px; height: 18px; color: #6072db; }
.model-list {
  display: flex;
  min-height: 0;
  flex: 1;
  flex-direction: column;
  gap: 6px;
  overflow-x: hidden;
  overflow-y: auto;
  -webkit-overflow-scrolling: touch;
  overscroll-behavior: contain;
  padding-top: 10px;
  padding-bottom: 4px;
}
.model-row {
  flex: 0 0 auto;
  justify-content: space-between;
  min-height: 48px;
  max-height: 64px;
  margin-bottom: 0;
  padding: 8px 12px;
  cursor: pointer;
  border: 1px solid #e9ecf2;
  border-radius: 12px;
}
.model-check {
  display: inline-flex;
  flex: 0 0 auto;
  width: 18px;
  height: 18px;
  align-items: center;
  justify-content: center;
  color: #6072db;
}
.model-check :deep(svg),
.model-row > svg {
  display: block;
  width: 18px !important;
  height: 18px !important;
  max-width: 18px;
  max-height: 18px;
  flex: 0 0 auto;
  color: #6072db;
}
.model-row > span { display: flex; min-width: 0; flex: 1; flex-direction: column; gap: 2px; }
.model-row strong {
  overflow: hidden;
  color: #46526d;
  font-size: 13px;
  line-height: 1.3;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.model-row small {
  overflow: hidden;
  color: #96a0b2;
  font-size: 11px;
  line-height: 1.3;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.model-row.active { border-color: #ced6ff; background: #f1f4ff; }
.model-row.active strong { color: #4f62d2; }

.account-summary { display: flex; align-items: center; gap: 13px; padding: 4px 3px 16px; border-bottom: 1px solid #edf0f5; }
.account-avatar { display: grid; width: 48px; height: 48px; place-items: center; color: #fff; font-size: 22px; border-radius: 16px; background: linear-gradient(145deg, #4f68e8, #8b5dde); box-shadow: 0 8px 18px rgba(75, 85, 202, .2); }
.account-summary > div { display: flex; flex-direction: column; gap: 3px; }
.account-summary strong { color: #303d58; font-size: 17px; }
.account-summary span { color: #929bad; font-size: 11px; }
.app-menu { display: grid; gap: 7px; padding-top: 12px; }
.app-menu > button { display: grid; grid-template-columns: 42px minmax(0, 1fr) 18px; min-height: 64px; align-items: center; gap: 10px; padding: 8px 11px; color: #536079; text-align: left; cursor: pointer; border: 1px solid #e9ecf3; border-radius: 14px; background: #fafbfe; }
.menu-icon { display: grid; width: 38px; height: 38px; place-items: center; color: #586bd4; font-size: 18px; border-radius: 12px; background: #edf0ff; }
.app-menu button > span:nth-child(2) { display: flex; min-width: 0; flex-direction: column; gap: 2px; }
.app-menu strong { color: #414e69; font-size: 13px; }
.app-menu small { overflow: hidden; color: #98a1b2; font-size: 10px; text-overflow: ellipsis; white-space: nowrap; }
.app-menu button > svg { width: 16px; color: #a1a9b9; }
.app-menu .danger-menu .menu-icon { color: #cf6572; background: #fff0f2; }
.app-menu .danger-menu strong { color: #b95564; }
.install-guide-steps { display: grid; gap: 9px; padding: 15px 1px 4px; }
.install-guide-steps p { display: flex; align-items: center; gap: 9px; margin: 0; color: #56627c; font-size: 13px; font-weight: 650; }
.install-guide-steps span { display: grid; width: 23px; height: 23px; flex: 0 0 auto; place-items: center; color: #5368d8; font-size: 11px; font-weight: 800; border-radius: 50%; background: #edf0ff; }
.install-guide-confirm { width: 100%; min-height: 40px; margin-top: 17px; color: #fff; font-size: 13px; font-weight: 750; cursor: pointer; border: 0; border-radius: 11px; background: linear-gradient(140deg, #536bea, #7657d4); }

.history-reference-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  max-height: min(42vh, 320px);
  overflow-y: auto;
  padding: 2px;
}
.history-reference-tile {
  position: relative;
  min-width: 0;
  /* Definite height instead of aspect-ratio: some Android PWA / WebView engines
     (e.g. Xiaomi WebAPK) fail to resolve the aspect-ratio-derived grid row,
     collapsing rows and stacking every tile into an overlapping deck. A fixed
     height keeps rows stable and each tile independently tappable. */
  height: 94px;
  padding: 0;
  overflow: hidden;
  cursor: pointer;
  border: 2px solid transparent;
  border-radius: 10px;
  background: #f5f6fa;
}
.history-reference-tile.selected {
  border-color: #5b8ff9;
  box-shadow: 0 0 0 1px rgba(91, 143, 249, .25);
}
.history-reference-tile:disabled { cursor: wait; opacity: .7; }
.history-reference-tile :deep(.el-image) {
  display: block;
  width: 100%;
  height: 100%;
}
.history-check {
  position: absolute;
  top: 6px;
  right: 6px;
  display: grid;
  width: 18px;
  height: 18px;
  place-items: center;
  color: transparent;
  border: 1.5px solid rgba(255, 255, 255, .95);
  border-radius: 50%;
  background: rgba(255, 255, 255, .35);
  box-shadow: 0 1px 4px rgba(20, 28, 48, .18);
}
.history-check.checked {
  color: #fff;
  border-color: #5b8ff9;
  background: #5b8ff9;
}
.history-check :deep(svg) {
  width: 12px;
  height: 12px;
}
.draw-options { display: grid; gap: 12px; padding-top: 15px; }
.draw-options label { display: grid; grid-template-columns: 86px minmax(0, 1fr); align-items: center; gap: 10px; color: #65718a; font-size: 12px; }
.draw-options label > span { font-weight: 700; }
.draw-options :deep(.el-select) { width: 100%; }

.action-list { display: grid; gap: 7px; padding-top: 11px; -webkit-user-select: none; user-select: none; }
.action-list button {
  display: flex;
  width: 100%;
  min-height: 48px;
  align-items: center;
  gap: 10px;
  padding: 0 13px;
  color: #53617c;
  font-size: 13px;
  font-weight: 700;
  text-align: left;
  cursor: pointer;
  border: 0;
  border-radius: 12px;
  background: #f5f7fb;
  -webkit-user-select: none;
  user-select: none;
  -webkit-touch-callout: none;
}
.action-list button span { -webkit-user-select: none; user-select: none; }
.action-list button :deep(svg) { width: 18px; color: #6d7bd5; }
.action-list button.danger-action { color: #b95564; background: #fff1f3; }
.action-list button.danger-action :deep(svg) { color: #cf6572; }
.action-list button.favorite-active { color: #b7791f; background: #fff8e8; }
.action-list button.favorite-active :deep(svg) { color: #e6a23c; }
.action-list button:disabled { opacity: .6; }
.message-actions button.favorite-active { color: #e6a23c; }
:deep(.action-drawer .el-drawer__body),
:deep(.action-drawer .el-drawer__body *) {
  -webkit-user-select: none !important;
  user-select: none !important;
  -webkit-touch-callout: none !important;
}
:deep(.action-drawer .drawer-title),
:deep(.action-drawer .drawer-title strong),
:deep(.action-drawer .drawer-title span) {
  -webkit-user-select: none !important;
  user-select: none !important;
  -webkit-touch-callout: none !important;
}

/* WeChat-inspired mobile layout refinements */
.conversation { padding: 22px 20px 16px; background: #f4f5f7; }
.message-card { max-width: min(86%, 680px); margin-bottom: 22px; }
.message-meta { gap: 5px; margin: 0 5px 7px; color: #a8afb9; font-size: 10px; }
.message-meta > span { color: #9199a5; font-weight: 600; }
.message-meta time { color: #b6bcc5; }
.message-bubble {
  padding: 13px 14px;
  border: 0;
  border-radius: 12px;
  background: #fff;
  box-shadow: 0 1px 1px rgba(30, 41, 59, .04);
}
.message-card.user { align-self: flex-end; }
.message-card.user .message-meta { justify-content: flex-end; }
.message-card.user .message-bubble {
  color: #fff;
  border-radius: 12px;
  background: #5b8ff9;
  box-shadow: 0 2px 6px rgba(65, 119, 225, .16);
}
.message-content { font-size: 14px; line-height: 1.72; }
.message-attachments { gap: 8px; margin-bottom: 10px; }
.result-image { border-radius: 12px; }
.composer {
  padding: 10px 14px max(8px, env(safe-area-inset-bottom, 0px));
  border-top-color: #e8eaee;
  background: rgba(255, 255, 255, .98);
  box-shadow: 0 -4px 16px rgba(37, 49, 72, .04);
}
.composer-main { min-height: 42px; gap: 9px; padding: 8px 12px; border: 0; border-radius: 12px; background: #f1f2f4; }
.composer-main:focus-within { border-color: transparent; box-shadow: 0 0 0 2px rgba(91, 143, 249, .18); }
.composer-main textarea { padding: 2px 0; font-size: 15px; line-height: 1.6; }
.send-button { min-width: 58px; height: 34px; padding: 0 12px; font-size: 13px; font-weight: 700; border-radius: 9px; background: #5b8ff9; box-shadow: none; }
.send-button.disabled { color: #a7adb7; background: #e3e5e8; }
.tool-btn.mode-btn { background: #eaf2ff; color: #3979e8; }
/* Mobile administrator workspace remains in-page and never navigates to desktop routes. */
.mobile-admin-overlay { position: fixed; z-index: 2100; inset: 0; display: flex; flex-direction: column; color: #303744; background: #f5f6f8; }
.mobile-admin-header { display: grid; grid-template-columns: 40px minmax(0, 1fr) 40px; flex: 0 0 auto; min-height: calc(56px + env(safe-area-inset-top)); align-items: end; padding: env(safe-area-inset-top) 12px 8px; border-bottom: 1px solid #e8eaed; background: rgba(255, 255, 255, .97); box-sizing: border-box; }
.mobile-admin-header button { display: grid; width: 36px; height: 36px; place-items: center; color: #4f5b6d; cursor: pointer; border: 0; border-radius: 10px; background: transparent; }
.mobile-admin-header strong { overflow: hidden; color: #252c36; font-size: 17px; text-align: center; text-overflow: ellipsis; white-space: nowrap; }
.mobile-admin-content { min-height: 0; flex: 1; overflow-y: auto; padding: 16px 16px calc(24px + env(safe-area-inset-bottom)); }
.mobile-admin-tip { margin: 0 0 14px; padding: 11px 12px; color: #788291; font-size: 12px; line-height: 1.65; border-radius: 12px; background: #edf3ff; }
.mobile-admin-menu, .mobile-admin-list { display: grid; gap: 10px; }
.mobile-admin-menu button { display: grid; grid-template-columns: 40px minmax(0, 1fr) 18px; min-height: 70px; align-items: center; gap: 10px; padding: 10px; color: #596475; text-align: left; cursor: pointer; border: 0; border-radius: 12px; background: #fff; box-shadow: 0 1px 2px rgba(31, 41, 55, .04); }
.mobile-admin-menu button > span:nth-child(2), .mobile-admin-row > div { display: flex; min-width: 0; flex-direction: column; gap: 3px; }
.mobile-admin-menu strong, .mobile-admin-row strong, .mobile-admin-log strong { color: #354052; font-size: 14px; }
.mobile-admin-menu small, .mobile-admin-row small, .mobile-admin-log small { overflow: hidden; color: #9aa2ad; font-size: 11px; line-height: 1.45; text-overflow: ellipsis; white-space: nowrap; }
.mobile-admin-menu > svg, .session-admin-row > svg { width: 17px; color: #b0b6be; }
.mobile-admin-toolbar { display: flex; min-height: 40px; align-items: center; gap: 8px; margin-bottom: 13px; color: #717b89; font-size: 13px; }
.mobile-admin-toolbar input { min-width: 0; flex: 1; height: 40px; padding: 0 12px; color: #3f4856; font: inherit; font-size: 13px; border: 0; border-radius: 10px; outline: 0; background: #fff; box-sizing: border-box; }
.mobile-admin-toolbar button, .mobile-admin-row > button { min-height: 34px; padding: 0 11px; color: #3979e8; font-size: 12px; font-weight: 650; cursor: pointer; border: 0; border-radius: 8px; background: #eaf2ff; }
.mobile-admin-row { display: grid; grid-template-columns: 38px minmax(0, 1fr) auto; min-height: 64px; align-items: center; gap: 10px; padding: 9px 10px; border-radius: 12px; background: #fff; box-shadow: 0 1px 2px rgba(31, 41, 55, .04); }
.mobile-admin-row > button.danger { color: #ca5964; background: #fff0f1; }
.mobile-admin-row.session-admin-row { grid-template-columns: 38px minmax(0, 1fr) 18px; }
.mobile-admin-empty { margin: 34px 0; color: #9ca4ae; font-size: 13px; text-align: center; }
.mobile-admin-log { padding: 12px; border-radius: 12px; background: #fff; box-shadow: 0 1px 2px rgba(31, 41, 55, .04); }
.mobile-admin-log > div { display: flex; min-width: 0; align-items: center; justify-content: space-between; gap: 10px; }
.mobile-admin-log p { margin: 7px 0 0; color: #6e7785; font-size: 12px; line-height: 1.6; word-break: break-word; }

@keyframes bounce { 0%, 80%, 100% { opacity: .35; transform: translateY(0); } 40% { opacity: 1; transform: translateY(-4px); } }
@keyframes pulse { 50% { opacity: .35; transform: scale(.72); } }
@keyframes spin { to { transform: rotate(360deg); } }

@media (min-width: 700px) {
  .conversation { padding-right: max(24px, calc((100vw - 760px) / 2)); padding-left: max(24px, calc((100vw - 760px) / 2)); }
  .composer { padding-right: max(18px, calc((100vw - 760px) / 2)); padding-left: max(18px, calc((100vw - 760px) / 2)); }
  .image-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}

@media (max-width: 700px) {
  .action-list button,
  .action-list button span,
  .drawer-title,
  .drawer-title strong,
  .drawer-title span,
  .mobile-image-trigger,
  .mobile-image-trigger img {
    -webkit-user-select: none;
    user-select: none;
    -webkit-touch-callout: none;
  }
}

@media (max-width: 600px) {
  .message-actions { display: none; }
  .message-bubble,
  .message-bubble * {
    -webkit-user-select: none;
    user-select: none;
    -webkit-touch-callout: none;
  }
  .composer-main textarea { font-size: 16px; }
}

@media (max-width: 390px) {
  .mobile-header { padding-right: 11px; padding-left: 11px; }
  .brand-icon { width: 37px; height: 37px; border-radius: 12px; }
  .brand-copy strong { max-width: 38vw; }
  .header-icon-button { width: 37px; height: 37px; }
  .conversation { padding-right: 11px; padding-left: 11px; }
  .welcome-card { padding: 18px 14px 15px; border-radius: 20px; }
  .welcome-card h1 { font-size: 20px; }
  .composer { padding-right: 9px; padding-left: 9px; }
  .composer-main textarea { font-size: 16px; }
  .tool-btn.mode-btn span { font-size: 11px; }
  .history-reference-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .reference-footer { flex-wrap: wrap; }
  .draw-options label, .draw-settings-fields label { grid-template-columns: 74px minmax(0, 1fr); }
}

@media (max-height: 620px) {
  .mobile-header { min-height: calc(56px + env(safe-area-inset-top)); padding-top: calc(7px + env(safe-area-inset-top)); padding-bottom: 7px; }
  .brand-icon { width: 36px; height: 36px; }
  :deep(.model-drawer.el-drawer) {
    height: 78% !important;
    max-height: 90vh;
  }
  .model-row { min-height: 44px; padding: 6px 10px; }
}

@media (hover: hover) and (pointer: fine) {
  .header-icon-button:hover, .mode-switch button:hover, .tool-button:hover, .model-trigger:hover { filter: brightness(.97); }
  .message-actions { opacity: 0; transition: opacity .18s ease; }
  .message-card:hover .message-actions, .message-card:focus-within .message-actions { opacity: 1; }
  .quick-prompts button:hover, .app-menu > button:hover { border-color: #cfd6f4; background: #f4f6ff; transform: translateY(-1px); }
}

@media (prefers-reduced-motion: reduce) {
  .message-loading span, .pulse-dot, .state-orb.loading { animation: none; }
  .quick-prompts button, .app-menu > button { transition: none; }
}

/* Feishu / restricted WebView save surface: keep native long-press callout enabled. */
.save-image-helper {
  position: fixed;
  inset: 0;
  z-index: 3200;
  display: grid;
  place-items: end center;
  padding: 0;
}
.save-image-helper-backdrop {
  position: absolute;
  inset: 0;
  background: rgba(12, 16, 28, .55);
}
.save-image-helper-panel {
  position: relative;
  z-index: 1;
  width: min(100%, 560px);
  max-height: min(88vh, 760px);
  overflow: auto;
  padding: 16px 16px calc(16px + env(safe-area-inset-bottom));
  border-radius: 22px 22px 0 0;
  background: #fff;
  box-shadow: 0 -16px 40px rgba(20, 30, 60, .22);
  -webkit-overflow-scrolling: touch;
}
.save-image-helper-panel header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 8px;
}
.save-image-helper-panel header strong {
  color: #303d58;
  font-size: 17px;
}
.save-image-helper-panel header button {
  display: grid;
  width: 34px;
  height: 34px;
  place-items: center;
  color: #6b7690;
  cursor: pointer;
  border: 0;
  border-radius: 10px;
  background: #f1f3f8;
}
.save-image-helper-tip {
  margin: 0 0 12px;
  color: #6b7690;
  font-size: 12px;
  line-height: 1.55;
}
.save-image-helper-tip strong { color: #3f4f7d; }
.save-image-helper-preview {
  display: grid;
  place-items: center;
  min-height: 180px;
  max-height: 52vh;
  overflow: auto;
  padding: 10px;
  border-radius: 14px;
  background: #f4f6fb;
}
.save-image-helper-preview img {
  display: block;
  max-width: 100%;
  max-height: 48vh;
  object-fit: contain;
  /* Allow native long-press "save image" menus in Feishu / iOS. */
  -webkit-user-select: auto;
  user-select: auto;
  -webkit-touch-callout: default;
  pointer-events: auto;
}
.save-image-helper-actions {
  display: grid;
  gap: 8px;
  margin-top: 14px;
}
.save-image-helper-actions button {
  min-height: 44px;
  padding: 0 12px;
  color: #53617c;
  font-size: 13px;
  font-weight: 700;
  cursor: pointer;
  border: 0;
  border-radius: 12px;
  background: #f1f4f9;
}
.save-image-helper-actions button.primary {
  color: #fff;
  background: linear-gradient(140deg, #536bea, #7657d4);
  box-shadow: 0 6px 14px rgba(83, 96, 229, .22);
}
.save-helper-fade-enter-active,
.save-helper-fade-leave-active { transition: opacity .18s ease; }
.save-helper-fade-enter-active .save-image-helper-panel,
.save-helper-fade-leave-active .save-image-helper-panel { transition: transform .2s ease; }
.save-helper-fade-enter-from,
.save-helper-fade-leave-to { opacity: 0; }
.save-helper-fade-enter-from .save-image-helper-panel,
.save-helper-fade-leave-to .save-image-helper-panel { transform: translateY(18px); }


/* While a long-press is armed / opening menus, kill sticky text selection in WebViews. */
:global(html.h5-suppress-selection),
:global(html.h5-suppress-selection body),
:global(html.h5-suppress-selection body *) {
  -webkit-user-select: none !important;
  user-select: none !important;
  -webkit-touch-callout: none !important;
}

/* Debug overlay — persistent floating debug info */
.debug-overlay {
  position: fixed;
  top: 0;
  left: 0;
  z-index: 9999;
  max-width: 85vw;
  padding: 5px 8px;
  font-size: 10px;
  line-height: 1.4;
  color: rgba(0, 255, 0, .85);
  background: rgba(0, 0, 0, .65);
  border-radius: 0 0 6px 0;
  pointer-events: none;
  font-family: monospace;
}
.debug-overlay code {
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
