package me.rerere.rikkahub.service

import android.app.Application
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.cachedPercent
import me.rerere.ai.core.Tool
import me.rerere.ai.core.sum
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.CarriedDuration
import me.rerere.ai.ui.CompressedUsageEstimate
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.cumulativeGenerationDurationMs
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.totalUsage
import me.rerere.ai.ui.lastRequestUsage
import me.rerere.ai.ui.totalCompletionTokens
import me.rerere.ai.ui.totalGenerationDurationMs
import me.rerere.ai.ui.displayToolDurationMs
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.compress.ContextSizeEstimator
import me.rerere.rikkahub.data.ai.compress.LocalTokenCounter
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_REASONING_TRANSLATE_SEPARATOR
import me.rerere.rikkahub.data.datastore.ReasoningTranslateFallbackMode
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.createConversationTools
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.ai.workspace.WorkspaceChangeScanner
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.utils.applyPlaceholders
import me.rerere.rikkahub.utils.toFixed
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

internal fun backgroundTextGenerationParams(
    model: Model,
    conversationId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = conversationId.toString(),
)

private val forkTitleSuffixRegex = Regex("""\((\d+)\)$""")

internal fun forkConversationTitle(sourceTitle: String, existingTitles: Set<String>): String {
    // 源标题已带 (N) 后缀时递增序号，避免多次 fork 后叠加成 xxx(1)(1)(1)
    val suffix = forkTitleSuffixRegex.find(sourceTitle)
    val baseTitle = suffix?.let { sourceTitle.removeRange(it.range) } ?: sourceTitle
    val start = suffix?.groupValues?.get(1)?.toIntOrNull()?.plus(1) ?: 1
    return generateSequence(start) { it + 1 }
        .map { "$baseTitle($it)" }
        .first { it !in existingTitles }
}

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
    existingTitles: Set<String> = emptySet(),
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    title = forkConversationTitle(source.title, existingTitles),
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    workspaceCwd = source.workspaceCwd,
    folderId = source.folderId,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

private val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
    )
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationLoop: GenerationLoop,
    private val translationHandler: TranslationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val chatToolFactory: ChatToolFactory,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val workspaceRepository: WorkspaceRepository,
    private val folderRepository: FolderRepository,
    private val workspaceChangeScanner: WorkspaceChangeScanner,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    private val sessionManager = ConversationSessionManager(
        scope = appScope,
        createInitialConversation = { id ->
            Conversation.ofId(id, assistantId = settingsStore.settingsFlow.value.getCurrentAssistant().id)
        },
        onGenerationFinished = ::onSessionGenerationFinished,
    )

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    fun cleanup() = runCatching { sessionManager.cleanup() }

    private fun onSessionGenerationFinished(session: ConversationSession, cause: Throwable?) {
        if (cause != null) session.messageQueue.pause()
        if (session.state.value.currentMessages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) {
            session.messageQueue.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
        }
        appScope.launch { dispatchNextQueuedMessage(session.id) }
    }

    // 保留 UI/Web 的入口，生命周期和状态查询统一交给 SessionManager。
    fun addConversationReference(conversationId: Uuid) {
        sessionManager.acquire(conversationId)
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessionManager.release(conversationId)
    }

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> =
        sessionManager.getConversationFlow(conversationId)

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        sessionManager.getGenerationJobStateFlow(conversationId)

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        sessionManager.getProcessingStatusFlow(conversationId)

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> = sessionManager.getConversationJobs()

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return appScope.launch(start = CoroutineStart.LAZY) {
            val generationId = Uuid.random()
            val foregroundStarted = ChatGenerationForegroundService.acquire(
                context = context,
                generationId = generationId,
                conversationId = conversationId,
            )
            try {
                block()
            } finally {
                if (foregroundStarted) {
                    ChatGenerationForegroundService.release(context, generationId)
                }
            }
        }
    }

    // ---- 初始化对话 ----

    suspend fun initializeConversation(conversationId: Uuid) {
        sessionManager.withSession(conversationId) { session ->
            session.initialize {
                conversationRepo.getConversationById(conversationId) ?: run {
                    // 新建对话, 并添加预设消息
                    val currentSettings = settingsStore.settingsFlowRaw.first()
                    val assistant = currentSettings.getCurrentAssistant()
                    var newConversation = Conversation.ofId(
                        id = conversationId,
                        assistantId = assistant.id,
                        newConversation = true
                    ).updateCurrentMessages(assistant.presetMessages)
                    // 新会话默认放入该助手「当前选中的文件夹」（持久化记忆）；
                    // 记忆的文件夹已被删除时回退未归类
                    // 文件夹映射内存优先读取：selectFolder 同步更新内存态，避免 DataStore 异步写入竞态；
                    // 冷启动内存未加载（dummy）时回退读取原始 DataStore
                    val folderMap = settingsStore.settingsFlow.value
                        .takeIf { !it.init }
                        ?.selectedFolderIds
                        ?: currentSettings.selectedFolderIds
                    val defaultFolderId = folderMap[assistant.id.toString()]
                        ?.takeIf { it.isNotBlank() }
                        ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                        // 校验文件夹仍然存在且归属于当前助手，防止跨助手脏数据把会话塞进别的助手的文件夹
                        ?.let { fid -> folderRepository.getFolderById(fid)?.takeIf { it.assistantId == assistant.id }?.id }
                    if (defaultFolderId != null) {
                        newConversation = newConversation.copy(folderId = defaultFolderId)
                    }
                    newConversation
                }
            }
            settingsStore.updateAssistant(session.state.value.assistantId)
        }
    }

    // ---- 发送消息 ----

    fun getMessageQueueFlow(conversationId: Uuid): StateFlow<MessageQueueState> =
        sessionManager.getMessageQueueFlow(conversationId)

    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid) {
        sessionManager.get(conversationId)?.messageQueue?.remove(messageId)?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessionManager.get(conversationId)?.messageQueue?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessionManager.get(conversationId)?.messageQueue?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessionManager.snapshot()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.messageQueue.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeMessageQueue(conversationId: Uuid) {
        sessionManager.get(conversationId)?.messageQueue?.resume()
        dispatchNextQueuedMessage(conversationId)
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(content, answer)
            dispatchNextQueuedMessage(conversationId)
        }
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = sessionManager.getOrCreate(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!session.messageQueue.state.value.paused || session.messageQueue.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(session.state.value.currentMessages.none { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) { context.getString(R.string.chat_page_voice_tools_before_resume) }
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(listOf(UIMessagePart.Text(text)), reply = reply)
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    private fun dispatchNextQueuedMessage(conversationId: Uuid): Job? {
        val session = sessionManager.get(conversationId) ?: return null
        synchronized(session) {
            // A pending tool approval is still part of the current turn.
            if (session.getJob() != null || session.state.value.currentMessages.any { message ->
                    message.parts.any { it is UIMessagePart.Tool && it.isPending }
                }) return null
            val next = session.messageQueue.takeNext() ?: return null
            session.submittingMessage = next
            return sendQueuedMessage(session, next)
        }
    }

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        val content = queued.parts
        val answer = queued.answer
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = answer,
        ) {
            try {
                finishInterruptedPendingTools(conversationId)

                val currentConversation = session.state.value
                val settings = settingsStore.settingsFlow.first()
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val processedContent = preprocessUserInputParts(content, assistant)

                // 添加消息到列表
                val newConversation = currentConversation.copy(
                    messageNodes = currentConversation.messageNodes + UIMessage(
                        role = MessageRole.USER,
                        parts = processedContent,
                    ).toMessageNode(),
                )
                saveConversation(conversationId, newConversation)
                session.submittingMessage = null

                // 开始补全
                if (answer) {
                    handleMessageComplete(conversationId)
                }

                queued.reply?.completeWith(runCatching {
                    val messages = session.state.value.currentMessages
                    check(!session.messageQueue.state.value.paused) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(messages.none { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    val previousIds = currentConversation.currentMessages.map { it.id }.toSet()
                    messages.filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) queued.reply?.completeExceptionally(cause)
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        session.setJob(job)
        return job
    }

    private fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) = synchronized(sessionManager.getOrCreate(conversationId)) {
        val session = sessionManager.getOrCreate(conversationId)
        val previousJob = session.getJob()

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = message.role == MessageRole.USER || regenerateAssistantMsg,
        ) {
            try {
                previousJob?.join()
                val conversation = session.state.value

                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    val node = conversation.getMessageNodeByMessage(message)
                    val indexAt = conversation.messageNodes.indexOf(node)
                    val newConversation = conversation.copy(
                        messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
                    )
                    saveConversation(conversationId, newConversation)
                    handleMessageComplete(conversationId)
                } else {
                    if (regenerateAssistantMsg) {
                        val node = conversation.getMessageNodeByMessage(message)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        handleMessageComplete(conversationId, messageRange = 0..<nodeIndex)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
    ) = synchronized(sessionManager.getOrCreate(conversationId)) {
        val session = sessionManager.getOrCreate(conversationId)
        val previousJob = session.getJob()

        val hasOtherPendingTools = session.state.value.messageNodes.any { node ->
            node.currentMessage.parts.any { part ->
                part is UIMessagePart.Tool && part.isPending && part.toolCallId != toolCallId
            }
        }

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = !hasOtherPendingTools,
        ) {
            try {
                afterPreviousGeneration(previousJob) {
                    val conversation = session.state.value
                    // Ignore double taps and stale approvals for completed or inactive tools.
                    if (conversation.currentMessages.none { message ->
                            message.getTools().any { it.toolCallId == toolCallId && it.isPending }
                        }) return@afterPreviousGeneration
                    val newApprovalState = when {
                        answer != null -> ToolApprovalState.Answered(answer)
                        approved -> ToolApprovalState.Approved
                        else -> ToolApprovalState.Denied(reason)
                    }

                    // Update the tool approval state
                    val updatedNodes = conversation.messageNodes.map { node ->
                        node.copy(
                            messages = node.messages.map { msg ->
                                msg.copy(
                                    parts = msg.parts.map { part ->
                                        when {
                                            part is UIMessagePart.Tool && part.toolCallId == toolCallId -> {
                                                part.copy(approvalState = newApprovalState)
                                            }

                                            else -> part
                                        }
                                    }
                                )
                            }
                        )
                    }
                    val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                    saveConversation(conversationId, updatedConversation)

                    // Check if there are still pending tools
                    val hasPendingTools = updatedNodes.any { node ->
                        node.currentMessage.parts.any { part ->
                            part is UIMessagePart.Tool && part.isPending
                        }
                    }

                    // Only continue generation when all pending tools are handled
                    if (!hasPendingTools) {
                        handleMessageComplete(conversationId)
                    }

                    _generationDoneFlow.emit(conversationId)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        session.setJob(job, cancelPrevious = false)
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null
    ) {
        val settings = settingsStore.settingsFlow.first()
        val initialConversation = getConversationFlow(conversationId).value
        val assistant = settings.getAssistantById(initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            ?: throw IllegalStateException("No chat model selected")

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)

        runCatching {

            // reset suggestions
            updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                if (useExternalWebSearch || mcpManager.getAllAvailableTools().isNotEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable)
                    )
                }
            }

            // check invalid messages
            checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value

            val tools = try {
                chatToolFactory.createTools(
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    workspaceCwd = conversation.workspaceCwd,
                    conversationId = conversationId.toString(),
                    changeScanner = workspaceChangeScanner,
                )
            } catch (error: InvalidMcpServerNamesException) {
                sessionManager.get(conversationId)?.messageQueue?.pause()
                addError(
                    error = IllegalStateException(
                        context.getString(
                            R.string.error_mcp_invalid_server_name,
                            error.names.joinToString(", "),
                        )
                    ),
                    conversationId = conversationId,
                )
                return
            }

            // start generating
            val session = sessionManager.getOrCreate(conversationId)
            generationLoop.generateText(
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                messages = conversation.currentMessages.let {
                    if (messageRange != null) {
                        it.subList(messageRange.start, messageRange.endInclusive + 1)
                    } else {
                        it
                    }
                },
                assistant = assistant,
                conversationId = conversationId,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                memories = if (assistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemories()
                } else {
                    memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                },
                inputTransformers = buildList {
                    addAll(inputTransformers)
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                },
                outputTransformers = outputTransformers,
                tools = tools,
            ).onCompletion {
                // 可能被取消了，或者意外结束，兜底更新
                val updatedConversation = session.finishGeneration { conversation ->
                    saveConversation(conversationId, conversation)
                }

                // 请求日志：本条消息的每次请求明细 ＋「单次」显示值的计算方式与结果
                updatedConversation.currentMessages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT }
                    ?.let { message -> Logging.log(TAG, messageUsageReport(message)) }

                // 后台变更扫描结果回填: 模型输出回复期间 find 已在后台完成,
                // 这里把该工作区本轮的变更挂到本轮最后一条助手回复消息的 metadata 上
                try {
                    attachWorkspaceChanges(conversationId, assistant, updatedConversation)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "attachWorkspaceChanges failed", e)
                }

                // 生成结束：取消 Live Update 通知，后台时发送完成通知
                appEventBus.emit(
                    AppEvent.ChatGenerationEnded(
                        conversationId = conversationId,
                        senderName = senderName,
                        contentPreview = updatedConversation.currentMessages.lastOrNull()
                            ?.toText()?.take(50)?.trim() ?: "",
                    )
                )
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        val updatedConversation = getConversationFlow(conversationId).value
                            .updateCurrentMessages(chunk.messages)
                        updateConversation(conversationId, updatedConversation)

                        // 通知等边缘副作用由 ChatNotificationManager 消费；
                        // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                        chunk.messages.lastOrNull()?.let { lastMessage ->
                            appEventBus.tryEmit(
                                AppEvent.ChatGenerationUpdate(conversationId, lastMessage, senderName)
                            )
                        }
                    }
                }
            }
        }.onFailure {
            // 兜底取消 Live Update 通知（生成开始前失败时 onCompletion 不会执行）
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            if (it is CancellationException) throw it
            sessionManager.get(conversationId)?.messageQueue?.pause()

            it.printStackTrace()
            addError(it, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            val finalConversation = getConversationFlow(conversationId).value

            sessionManager.launchWithSession(conversationId) {
                generateTitle(conversationId, finalConversation)
            }
            sessionManager.launchWithSession(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }
        }
    }

    /**
     * 把后台变更扫描器积累的工作区变更，回填到本轮最后一条助手消息（回复本身）上。
     * metadata 不参与模型上下文，仅供 UI 展示文件变更药丸；随消息一起持久化。
     */
    private suspend fun attachWorkspaceChanges(
        conversationId: Uuid,
        assistant: Assistant,
        conversation: Conversation,
    ) {
        val workspaceId = assistant.workspaceId?.toString() ?: return
        val changes = workspaceChangeScanner.consume(conversationId.toString(), workspaceId)
        if (changes.isEmpty()) return

        // 只取「最后一条用户消息之后」的助手消息，避免把本轮变更挂到历史轮的回复上
        val allMessages = conversation.messageNodes.flatMap { it.messages }
        val lastUserIndex = allMessages.indexOfLast { it.role == MessageRole.USER }
        val turnMessages = if (lastUserIndex >= 0) allMessages.drop(lastUserIndex + 1) else allMessages
        val targetMessage = turnMessages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return

        val changesJson = JsonArray(changes.map { JsonPrimitive(it) })
        val updated = conversation.copy(
            messageNodes = conversation.messageNodes.map { node ->
                node.copy(
                    messages = node.messages.map { message ->
                        if (message.id != targetMessage.id) return@map message
                        val parts = message.parts.toMutableList()
                        val textIndex = parts.indexOfFirst { it is UIMessagePart.Text }
                        if (textIndex >= 0) {
                            val text = parts[textIndex] as UIMessagePart.Text
                            // 幂等: 已有变更 metadata 则不再覆盖
                            if (text.metadata?.get("workspaceChanges") != null) return@map message
                            parts[textIndex] = text.copy(
                                metadata = buildJsonObject {
                                    put("workspaceChanges", changesJson)
                                }
                            )
                            return@map message.copy(parts = parts)
                        }
                        // 兜底: 本轮回复没有文本（如生成中途停止在纯工具阶段），
                        // 挂到最后一条 workspace_shell 工具的输出上，避免变更丢失
                        val toolIndex = parts.indexOfLast {
                            it is UIMessagePart.Tool && it.toolName == "workspace_shell"
                        }
                        if (toolIndex < 0) return@map message
                        val tool = parts[toolIndex] as UIMessagePart.Tool
                        val output = tool.output.toMutableList()
                        val outTextIndex = output.indexOfFirst { it is UIMessagePart.Text }
                        if (outTextIndex < 0) return@map message
                        val outText = output[outTextIndex] as UIMessagePart.Text
                        if (outText.metadata?.get("workspaceChanges") != null) return@map message
                        output[outTextIndex] = outText.copy(
                            metadata = buildJsonObject {
                                put("workspaceChanges", changesJson)
                            }
                        )
                        message.copy(parts = parts.apply { this[toolIndex] = tool.copy(output = output) })
                    }
                )
            }
        )
        if (updated != conversation) {
            updateConversation(conversationId, updated)
        }
    }

    // ---- 检查无效消息 ----

    private fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // 移除无效 tool (未执行的 Tool)
        messagesNodes = messagesNodes.mapIndexed { _, node ->
            // Check for Tool type with non-executed tools
            val hasPendingTools = node.currentMessage.getTools().any { !it.isExecuted }

            if (hasPendingTools) {
                // Keep messages that are ready to resume, such as approved/denied/answered tools.
                val hasResumableTool = node.currentMessage.getTools().any {
                    !it.isExecuted && it.approvalState.canResumeToolExecution()
                }
                if (hasResumableTool) {
                    return@mapIndexed node
                }

                // If all tools are executed, it's valid
                val allToolsExecuted = node.currentMessage.getTools().all { it.isExecuted }
                if (allToolsExecuted && node.currentMessage.getTools().isNotEmpty()) {
                    return@mapIndexed node
                }

                // Remove messages that still have unresolved tool approvals.
                return@mapIndexed node.copy(
                    messages = node.messages.filter { it.id != node.currentMessage.id },
                    selectIndex = node.selectIndex - 1
                )
            }
            node
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        updateConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
                )
            )
        )
    }

    private suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        // 中断、取消：顺手清掉工具起点，界面的工具读秒立刻停（否则它会一直往上走）
        val updatedMessage = lastMessage.finishPendingTools(::cancelToolByUser).copy(toolStartedAt = null)
        if (updatedMessage == lastMessage) {
            return
        }

        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        saveConversation(conversationId, updatedConversation)
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return@withContext

        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.fastModelId)
                ?: throw IllegalStateException(context.getString(R.string.error_fast_model_not_found))
            val provider = model.findProvider(settings.providers)
                ?: throw IllegalStateException(context.getString(R.string.error_fast_model_provider_not_found))

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) })
                    ),
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            )

            // 生成完，conversation可能不是最新了，因此需要重新获取
            conversationRepo.getConversationById(conversation.id)?.let {
                saveConversation(
                    conversationId,
                    it.copy(title = result.message.toText().trim())
                )
            }
        }.onFailure {
            it.printStackTrace()
            addError(
                error = it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = ChatErrorSolution.CheckFastModelSettings,
            )
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            if (!settings.enableSuggestion) return@runCatching
            val model = settings.findModelById(settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching

            sessionManager.get(conversationId)?.let { session ->
                updateConversation(
                    conversationId,
                    session.state.value.copy(chatSuggestions = emptyList())
                )
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText(maxLength = 500) }),
                    )
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            )
            val suggestions =
                result.message.toText().split("\n").map { it.trim() }
                    .filter { it.isNotBlank() }

            val latestConversation = conversationRepo.getConversationById(conversationId)
                ?: sessionManager.get(conversationId)?.state?.value
                ?: conversation
            saveConversation(
                conversationId,
                latestConversation.copy(
                    chatSuggestions = suggestions.take(
                        10
                    )
                )
            )
        }.onFailure {
            it.printStackTrace()
        }
    }

    // ---- 压缩对话历史 ----

    /** 压缩时最新消息的估算判错：不写显示值、不改显示值，只在日志里说明未通过的原因。 */
    private fun logCompressEstimateFailure(failures: List<String>) {
        Logging.log(
            TAG,
            buildString {
                appendLine("compress 压缩时最新消息信息估算")
                appendLine()
                appendLine("校验未通过，因为：")
                failures.forEach { failure -> appendLine(failure) }
                appendLine()
                append("不改变显示值")
            },
        )
    }

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> = runCatching {
        val settings = settingsStore.settingsFlow.first()
        val model = settings.findModelById(settings.compressModelId)
            ?: settings.getCurrentChatModel()
            ?: throw IllegalStateException("No model available for compression")
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")

        val providerHandler = providerManager.getProviderByType(provider)

        val maxMessagesPerChunk = 256
        val allMessages = conversation.currentMessages

        // Split messages into those to compress and those to keep
        val messagesToCompress: List<UIMessage>
        val messagesToKeep: List<UIMessage>

        if (keepRecentMessages > 0 && allMessages.size > keepRecentMessages) {
            messagesToCompress = allMessages.dropLast(keepRecentMessages)
            messagesToKeep = allMessages.takeLast(keepRecentMessages)
        } else if (keepRecentMessages > 0) {
            // Not enough messages to compress while keeping recent ones
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        } else {
            messagesToCompress = allMessages
            messagesToKeep = emptyList()
        }

        fun splitMessages(messages: List<UIMessage>): List<List<UIMessage>> {
            if (messages.size <= maxMessagesPerChunk) return listOf(messages)
            val mid = messages.size / 2
            val left = splitMessages(messages.subList(0, mid))
            val right = splitMessages(messages.subList(mid, messages.size))
            return left + right
        }

        data class SummaryChunk(val text: String, val usage: TokenUsage?, val reasoningText: String = "")

        suspend fun compressMessages(messages: List<UIMessage>): SummaryChunk {
            val contentToCompress = messages.joinToString("\n\n") { it.summaryAsText(maxLength = 2000) }
            val prompt = settings.compressPrompt.applyPlaceholders(
                "content" to contentToCompress,
                "target_tokens" to targetTokens.toString(),
                "additional_context" to if (additionalPrompt.isNotBlank()) {
                    "Additional instructions from user: $additionalPrompt"
                } else "",
                "locale" to Locale.getDefault().displayName
            )

            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(UIMessage.user(prompt)),
                params = backgroundTextGenerationParams(model, conversationId),
            )

            val text = result.message.toText().trim().takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Failed to generate compressed summary")
            return SummaryChunk(
                text = text,
                usage = result.usage,
                reasoningText = result.message.parts
                    .filterIsInstance<UIMessagePart.Reasoning>()
                    .joinToString("\n") { it.reasoning },
            )
        }

        val compressedSummaries = coroutineScope {
            splitMessages(messagesToCompress)
                .map { chunk -> async { compressMessages(chunk) } }
                .awaitAll()
        }

        // 结转：被压缩掉那些消息的真实耗费之和，记到第一条摘要上，供累计口径使用
        // （取每条消息的多轮总耗费；压缩请求自身的耗费不进来，那是另一个模型）
        val summaryCarriedTokens = ContextSizeEstimator.carriedUsage(messagesToCompress)
        // 结转耗时：跟 token 一样只记在第一条摘要上，让累计里的时间与 token 覆盖同一段历史
        val summaryCarriedDuration = CarriedDuration(
            generationMs = messagesToCompress.sumOf { it.cumulativeGenerationDurationMs() },
            toolMs = messagesToCompress.sumOf { it.displayToolDurationMs() },
        ).takeIf { it.generationMs > 0 || it.toolMs > 0 }

        // 对账：压缩前的累计（所有消息的多轮总耗费之和）必须等于「结转 ＋ 保留段」得到的压缩后累计
        val before = allMessages.fold(TokenUsage()) { acc, message -> acc.sum(message.totalUsage()) ?: acc }
        val after = messagesToKeep.fold(summaryCarriedTokens ?: TokenUsage()) { acc, message ->
            acc.sum(message.totalUsage()) ?: acc
        }
        // 耗时也对账，口径与累计一致：有明细的取各轮之和，没有明细的老消息取消息总时长
        val beforeGenerationMs = allMessages.sumOf { message -> message.cumulativeGenerationDurationMs() }
        val beforeToolMs = allMessages.sumOf { message -> message.displayToolDurationMs() }
        val afterGenerationMs = messagesToKeep.sumOf { message -> message.cumulativeGenerationDurationMs() } +
            (summaryCarriedDuration?.generationMs ?: 0L)
        val afterToolMs = messagesToKeep.sumOf { message -> message.displayToolDurationMs() } +
            (summaryCarriedDuration?.toolMs ?: 0L)
        Logging.log(
            TAG,
            buildString {
                appendLine("compress 累计数据结转")
                appendLine()
                appendLine("> 被删 ${messagesToCompress.size} 条 → 保留 ${messagesToKeep.size} 条；结转记到第 1 条摘要")
                appendLine()
                appendLine("详细信息：")
                messagesToCompress.forEachIndexed { index, message ->
                    val usage = message.totalUsage()
                    // 耗时口径与累计一致：生成取各轮之和、没有明细时取消息总时长，工具取 displayToolDurationMs
                    val generationMs = message.cumulativeGenerationDurationMs()
                    val toolMs = message.displayToolDurationMs()
                    appendLine(
                        "▪ ${index + 1} ${message.role}: " + (
                            usage?.let {
                                "总输入=${it.promptTokens}, 总缓存=${it.cachedTokens}, 总输出=${it.completionTokens}"
                            } ?: "无用量"
                            ) + ", " +
                            if (generationMs > 0 || toolMs > 0) {
                                "总耗时=${(generationMs / 1000f).toFixed(1)}s" +
                                    if (toolMs > 0) "(+${(toolMs / 1000f).toFixed(1)}s)" else ""
                            } else {
                                "总耗时=-"
                            }
                    )
                }
                appendLine()
                appendLine(
                    "结转合计: 累计输入=${summaryCarriedTokens?.promptTokens ?: 0}, " +
                        "累计缓存=${summaryCarriedTokens?.cachedTokens ?: 0}, " +
                        "累计输出=${summaryCarriedTokens?.completionTokens ?: 0}, " +
                        (summaryCarriedDuration?.let {
                            "累计耗时=${(it.generationMs / 1000f).toFixed(1)}s" +
                                if (it.toolMs > 0) "(+${(it.toolMs / 1000f).toFixed(1)}s)" else ""
                        } ?: "累计耗时=-")
                )
                appendLine()
                val usageMatched = before == after
                val durationMatched = beforeGenerationMs == afterGenerationMs && beforeToolMs == afterToolMs
                append(
                    "> 对账: 压缩前累计（输入=${before.promptTokens}, 缓存=${before.cachedTokens}, " +
                        "输出=${before.completionTokens}, 耗时=${(beforeGenerationMs / 1000f).toFixed(1)}s" +
                        (if (beforeToolMs > 0) "(+${(beforeToolMs / 1000f).toFixed(1)}s)" else "") + "） vs " +
                        "压缩后累计（输入=${after.promptTokens}, 缓存=${after.cachedTokens}, " +
                        "输出=${after.completionTokens}, 耗时=${(afterGenerationMs / 1000f).toFixed(1)}s" +
                        (if (afterToolMs > 0) "(+${(afterToolMs / 1000f).toFixed(1)}s)" else "") + "） " +
                        if (usageMatched && durationMatched) "✓一致" else "✗不一致"
                )
                if (!usageMatched) {
                    if (before.promptTokens != after.promptTokens) {
                        appendLine()
                        append(
                            "> 对账 ✗不一致: 输入 压缩前=${before.promptTokens} / 压缩后=${after.promptTokens}，" +
                                "差 ${before.promptTokens - after.promptTokens}"
                        )
                    }
                    if (before.cachedTokens != after.cachedTokens) {
                        appendLine()
                        append(
                            "> 对账 ✗不一致: 缓存 压缩前=${before.cachedTokens} / 压缩后=${after.cachedTokens}，" +
                                "差 ${before.cachedTokens - after.cachedTokens}"
                        )
                    }
                    if (before.completionTokens != after.completionTokens) {
                        appendLine()
                        append(
                            "> 对账 ✗不一致: 输出 压缩前=${before.completionTokens} / 压缩后=${after.completionTokens}，" +
                                "差 ${before.completionTokens - after.completionTokens}"
                        )
                    }
                }
                if (beforeGenerationMs != afterGenerationMs) {
                    appendLine()
                    append(
                        "> 对账 ✗不一致: 生成耗时 压缩前=${(beforeGenerationMs / 1000f).toFixed(1)}s / " +
                            "压缩后=${(afterGenerationMs / 1000f).toFixed(1)}s，" +
                            "差 ${((beforeGenerationMs - afterGenerationMs) / 1000f).toFixed(1)}s"
                    )
                }
                if (beforeToolMs != afterToolMs) {
                    appendLine()
                    append(
                        "> 对账 ✗不一致: 工具耗时 压缩前=${(beforeToolMs / 1000f).toFixed(1)}s / " +
                            "压缩后=${(afterToolMs / 1000f).toFixed(1)}s，" +
                            "差 ${((beforeToolMs - afterToolMs) / 1000f).toFixed(1)}s"
                    )
                }
            },
        )

        // ---- 压缩时最新消息的信息估算：只改这一条的显示值，其余消息保持真实记录 ----
        // 输入 = 固定开销 ＋ 摘要 ＋ 前文对话；缓存 = 固定开销。取值一律 provider 计数接口优先，
        // 接口拿不到才退回本地词表；校验不过就不写显示值，只在日志里写明原因。
        val estimateTarget = allMessages.lastOrNull { message ->
            message.role == MessageRole.ASSISTANT && message.lastRequestUsage() != null
        }

        val compressedEstimate: CompressedUsageEstimate? = run estimate@{
            val target = estimateTarget
            val targetLastRequest = target?.lastRequestUsage()
            if (target == null || targetLastRequest == null) {
                logCompressEstimateFailure(listOf("压缩时最新消息不存在/不是助手消息"))
                return@estimate null
            }

            val assistant = settings.getAssistantById(conversation.assistantId)
                ?: settings.getCurrentAssistant()
            val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            val chatProviderSetting = chatModel?.findProvider(settings.providers)
            val chatHandler = chatProviderSetting?.let { providerManager.getProviderByType(it) }

            // 固定开销：系统提示词 ＋ 记忆 ＋ 工具 schema，与真实请求同源
            val countingTools = runCatching {
                chatToolFactory.createTools(
                    settings = settings,
                    assistant = assistant,
                    model = chatModel ?: model,
                    workspaceCwd = conversation.workspaceCwd,
                    conversationId = conversationId.toString(),
                    changeScanner = workspaceChangeScanner,
                )
            }.getOrElse { emptyList() }
            val countingMemories = runCatching {
                if (assistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemories()
                } else {
                    memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                }
            }.getOrElse { emptyList() }
            val systemText = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !conversation.customSystemPrompt.isNullOrBlank()) {
                        conversation.customSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) append(effectiveSystemPrompt)
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(memories = countingMemories))
                }
                countingTools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(chatModel ?: model, allMessages))
                }
            }

            /** 一次计数：provider 有官方接口就用它，失败或没有就退回本地词表；都拿不到按 0（不阻断压缩） */
            data class CountResult(val tokens: Int, val ruler: String, val fromProvider: Boolean = false)

            suspend fun countContent(text: String): CountResult {
                val handler = chatHandler
                val providerSetting = chatProviderSetting
                val countingModel = chatModel
                if (handler != null && text.isNotBlank()) {
                    runCatching {
                        val tokens = handler.countTokens(
                            providerSetting = providerSetting,
                            messages = listOf(UIMessage.user(text)),
                            params = backgroundTextGenerationParams(countingModel, conversationId),
                        )
                        return CountResult(tokens = tokens, ruler = "接口", fromProvider = true)
                    }
                }
                return CountResult(
                    tokens = runCatching { LocalTokenCounter.count(text) }.getOrDefault(0),
                    ruler = "本地词表",
                )
            }

            val fixedOverhead = countContent(
                systemText + countingTools.joinToString("\n") { tool ->
                    "${tool.name}\n${tool.description}\n${tool.parameters()}"
                }
            )
            // 摘要只数正文：那次请求返回的输出数不能用——它有时把思考也算进去，而思考不进上下文
            val summary = countContent(compressedSummaries.joinToString("\n\n") { chunk -> chunk.text })
            // 前文对话：压缩时最新消息之前的全部内容；摘要消息单列，不重复算
            val historyMessages = messagesToKeep.takeWhile { message -> message.id != target.id }
            val history = countContent(
                historyMessages.joinToString("\n\n") { message -> LocalTokenCounter.countableText(message) }
            )

            val estimate = ContextSizeEstimator.estimate(
                fixedOverheadTokens = fixedOverhead.tokens,
                summaryTokens = summary.tokens,
                historyTokens = history.tokens,
            )
            val failures = ContextSizeEstimator.validate(
                fixedOverheadTokens = fixedOverhead.tokens,
                summaryTokens = summary.tokens,
                historyTokens = history.tokens,
                estimate = estimate,
            )
            if (failures.isNotEmpty()) {
                logCompressEstimateFailure(failures)
                return@estimate null
            }

            val contextTokens = estimate.promptTokens + targetLastRequest.completionTokens

            /** 一条"当前最新消息在该阶段显示什么"的日志行；命中率用屏幕上显示的那个分母算（开了上下文开关就是上下文） */
            fun latestMessageLine(stage: String, inputTokens: Int, cachedTokens: Int): String {
                val outputTokens = targetLastRequest.completionTokens
                return if (settings.displaySetting.showCurrentContext) {
                    val shownContext = inputTokens + outputTokens
                    val percent = TokenUsage(promptTokens = shownContext, cachedTokens = cachedTokens).cachedPercent()
                    "当前最新消息，$stage：上下文 $shownContext，" +
                        "最后一次请求缓存 $cachedTokens，缓存命中率 ${percent ?: 0}%"
                } else {
                    val percent = TokenUsage(promptTokens = inputTokens, cachedTokens = cachedTokens).cachedPercent()
                    "当前最新消息，$stage：最后一次请求，输入 $inputTokens，" +
                        "缓存 $cachedTokens，缓存命中率 ${percent ?: 0}%"
                }
            }

            Logging.log(
                TAG,
                buildString {
                    appendLine("compress 压缩时最新消息信息估算")
                    appendLine()
                    appendLine(
                        latestMessageLine(
                            stage = "压缩前",
                            inputTokens = targetLastRequest.promptTokens,
                            cachedTokens = targetLastRequest.cachedTokens,
                        )
                    )
                    appendLine()
                    appendLine(
                        when {
                            listOf(fixedOverhead, summary, history).all { it.fromProvider } ->
                                "provider 接口可用，使用接口估算"
                            listOf(fixedOverhead, summary, history).none { it.fromProvider } ->
                                "接口不可用，使用本地分词器"
                            else -> "部分项接口不可用，退回本地分词器（固定开销=${fixedOverhead.ruler}、" +
                                "摘要=${summary.ruler}、前文对话=${history.ruler}）"
                        }
                    )
                    appendLine(
                        "▪ 输入 ${estimate.promptTokens} ＝ 固定开销 ${fixedOverhead.tokens} ＋ " +
                            "摘要 ${summary.tokens} ＋ 前文对话 ${history.tokens}"
                    )
                    appendLine(
                        "▪ 上下文 $contextTokens ＝ 输入 ${estimate.promptTokens} ＋ " +
                            "最后一次请求输出 ${targetLastRequest.completionTokens}"
                    )
                    appendLine("▪ 缓存 ${estimate.cachedTokens} = 固定开销 ${fixedOverhead.tokens}")
                    appendLine()
                    append(
                        latestMessageLine(
                            stage = "压缩后",
                            inputTokens = estimate.promptTokens,
                            cachedTokens = estimate.cachedTokens,
                        )
                    )
                },
            )
            estimate
        }

        // Create new conversation with compressed history as multiple user messages + kept messages
        val newMessageNodes = buildList {
            compressedSummaries.forEachIndexed { index, summary ->
                add(
                    UIMessage.user(summary.text)
                        .copy(
                            // 只在第一条摘要上记一次总额，避免重复累加；摘要消息不显示用量行
                            usage = summaryCarriedTokens.takeIf { index == 0 },
                            carriedDuration = summaryCarriedDuration.takeIf { index == 0 },
                            isContextSummary = true,
                        )
                        .toMessageNode()
                )
            }
            addAll(
                // 折算只写给压缩时那条最新消息，上一轮写过的那条要清掉，否则它会一直显示过期的估算值
                messagesToKeep.map { message ->
                    message.copy(
                        compressedEstimate = compressedEstimate.takeIf { message.id == estimateTarget?.id },
                    )
                }.map { it.toMessageNode() }
            )
        }
        val newConversation = conversation.copy(
            messageNodes = newMessageNodes,
            chatSuggestions = emptyList(),
        )

        saveConversation(conversationId, newConversation)
    }

    // ---- 对话状态更新 ----

    /**
     * 一次生成结束后的用量报告（写进请求日志）：逐条请求明细 ＋「单次」显示值的计算方式与结果。
     *
     * 取值与界面用的是同一套函数（[lastRequestUsage] / [totalCompletionTokens] /
     * [totalGenerationDurationMs] / [displayToolDurationMs]），避免日志与界面口径漂移。
     */
    private fun messageUsageReport(message: UIMessage): String = buildString {
        val entries = message.usageEntries
        if (entries.isEmpty()) {
            appendLine("> ${message.role}，无逐轮明细")
        } else {
            appendLine("> ${message.role}，请求数=${entries.size}")
        }
        appendLine()
        appendLine("详细信息：")
        entries.forEachIndexed { index, entry ->
            appendLine(
                "▪ 请求${index + 1}: 输入=${entry.tokens.promptTokens}, 缓存=${entry.tokens.cachedTokens}, " +
                    "输出=${entry.tokens.completionTokens}, 生成耗时=${(entry.durationMs / 1000f).toFixed(1)}s" +
                    (entry.toolDurationMs?.let { "（+工具耗时=${(it / 1000f).toFixed(1)}s）" } ?: "")
            )
        }
        val lastRequest = message.lastRequestUsage()
        val output = message.totalCompletionTokens()
        val requestInput = lastRequest?.promptTokens ?: 0
        val lastRequestOutput = lastRequest?.completionTokens ?: 0
        appendLine()
        appendLine("单次显示: ")
        appendLine(
            "▪ 输入=$requestInput（最后一次请求）；" +
                "上下文=$requestInput（最后一次请求输入）+$lastRequestOutput（最后一次请求输出）=" +
                "${requestInput + lastRequestOutput}"
        )
        appendLine("▪ 缓存=${lastRequest?.cachedTokens ?: 0}（最后一次请求）")
        appendLine(
            "▪ 输出=$output（" +
                (if (entries.isEmpty()) "唯一一次请求的输出" else "各轮输出之和") +
                "）"
        )
        val wallMs = message.finishedAt?.let { finished ->
            Duration.between(
                message.createdAt.toJavaLocalDateTime(),
                finished.toJavaLocalDateTime(),
            ).toMillis()
        } ?: 0L
        val generationMs = message.totalGenerationDurationMs().takeIf { it > 0 } ?: wallMs
        // 工具执行耗时：优先用各轮记录值（不含等人）；旧数据回退「总时长 − 生成」
        val toolMs = message.displayToolDurationMs()
        appendLine(
            "▪ 时间: 生成耗时=${(generationMs / 1000f).toFixed(1)}s" +
                (if (entries.size > 1) "（+工具耗时=${(toolMs / 1000f).toFixed(1)}s）" else "")
        )
        // 总时间 = 生成 ＋ 工具 ＋ 其它。最后一项是残差：生成与工具各自独立计时、各自截断到毫秒，
        // 审批、追问这些等待与测量误差无法分开测；残差允许为负。几毫秒就是误差，秒级以上一定有等待。
        val otherMs = wallMs - generationMs - toolMs
        appendLine()
        append(
            "> 时间核对: 总时间 ${(wallMs / 1000f).toFixed(1)}s = " +
                "生成耗时 ${(generationMs / 1000f).toFixed(1)}s + " +
                "工具耗时 ${(toolMs / 1000f).toFixed(1)}s + " +
                "其他 ${(otherMs / 1000f).toFixed(1)}s"
        )
    }

    private fun updateConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        val session = sessionManager.getOrCreate(conversationId)
        checkFilesDelete(conversation, session.state.value)
        session.updateConversation(conversation)
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        val current = getConversationFlow(conversationId).value
        updateConversation(conversationId, update(current))
    }

    private suspend fun updateConversationMetadata(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) {
        sessionManager.withSession(conversationId) { session ->
            session.initialize {
                conversationRepo.getConversationById(conversationId)
                    ?: throw NotFoundException("Conversation not found")
            }
            session.updateMetadata(update, persist)
        }
    }

    suspend fun toggleConversationPinned(conversationId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            update = { it.copy(isPinned = !it.isPinned) },
            persist = { conversationRepo.updatePinStatus(conversationId, it.isPinned) },
        )
    }

    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            // 文件夹属于助手，移动后清除原助手的文件夹归属。
            update = { it.copy(assistantId = assistantId, folderId = null) },
            persist = { conversationRepo.updateConversationAssistant(conversationId, it.assistantId) },
        )
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 若该会话当前有活跃 session（正在查看或后台生成），先同步内存态再落库：
     * 否则仅改数据库 folder_id，而内存里那份 Conversation 仍是旧 folderId，
     * 后续任意 saveConversation(id, state.value) 会用整对象把 folder_id 覆盖回旧值，导致移动丢失。
     * 先改内存可确保这段窗口内的整对象保存也带上新 folderId。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (sessionManager.get(conversationId) != null) {
            updateConversationState(conversationId) { it.copy(folderId = folderId) }
        }
        conversationRepo.updateConversationFolderId(conversationId, folderId)
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessionManager.snapshot().any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessionManager.snapshot()
            .filter { it.state.value.folderId == folderId }
            .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
        folderRepository.deleteFolder(folderId)
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val session = sessionManager.get(newConversation.id)
        val queuedFiles = (session?.messageQueue?.state?.value?.messages.orEmpty() +
                listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val newFiles = newConversation.files + queuedFiles
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return // 新会话且为空时不保存
        }

        val updatedConversation = conversation.copy()
        updateConversation(conversationId, updatedConversation)

        if (!exists) {
            conversationRepo.insertConversation(updatedConversation)
        } else {
            conversationRepo.updateConversation(updatedConversation)
        }

        // 删除消息或切换分支也可能解除工具审批阻塞，保存成功后重新检查队列。
        // 调度器仍会检查当前生成任务、待审批工具、暂停状态及编辑占位。
        dispatchNextQueuedMessage(conversationId)
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.settingsFlow.first()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                translationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // Save the conversation after translation is complete
                saveConversation(conversationId, getConversationFlow(conversationId).value)
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = translationText)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    /**
     * 翻译思维链
     *
     * 行为 A（默认，强制打包、不插分隔符）：全部译文给第一条思维链，
     * 其余短思维链收起并显示提示（展开后为空行）。
     * 行为 B（发送方式可选）：打包时多卡片间插入分隔符、流式按分隔符拆分写回各卡片；
     * 逐条时每条独立请求写回对应卡片。
     */
    fun translateReasoning(
        conversationId: Uuid,
        messageId: Uuid,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.settingsFlow.first()
                val currentConversation = getConversationFlow(conversationId).value

                val message = currentConversation.currentMessages.find { it.id == messageId }
                    ?: return@launch

                val reasoningParts = message.parts
                    .filterIsInstance<UIMessagePart.Reasoning>()
                if (reasoningParts.isEmpty()) return@launch
                val partCount = reasoningParts.size

                // 先设置空 translation 触发 UI 显示"翻译中"状态
                clearReasoningTranslationField(conversationId, messageId, "")

                when (settings.reasoningTranslateFallbackMode) {
                    // 行为 A：强制打包、不插分隔符，译文全部给第一条
                    ReasoningTranslateFallbackMode.FIRST -> {
                        val combinedText = reasoningParts.joinToString("\n\n") { it.reasoning }.trim()
                        if (combinedText.isBlank()) return@launch

                        translationHandler.translateText(
                            settings = settings,
                            sourceText = combinedText,
                            targetLanguage = targetLanguage,
                        ) { translatedText ->
                            updateReasoningTranslationField(conversationId, messageId, 0, translatedText)
                        }.collect { }

                        // 其余短思维链置为"无译文"状态（UI 显示收起+提示）
                        for (i in 1 until partCount) {
                            updateReasoningTranslationField(conversationId, messageId, i, null)
                        }
                    }

                    // 行为 B：发送方式可选
                    ReasoningTranslateFallbackMode.EVEN -> {
                        if (settings.reasoningTranslateSendSeparately) {
                            // 逐条发送：每条独立请求，译文写回对应卡片
                            reasoningParts.forEachIndexed { index, part ->
                                if (part.reasoning.isBlank()) return@forEachIndexed
                                translationHandler.translateText(
                                    settings = settings,
                                    sourceText = part.reasoning,
                                    targetLanguage = targetLanguage,
                                ) { translatedText ->
                                    updateReasoningTranslationField(conversationId, messageId, index, translatedText)
                                }.collect { }
                            }
                        } else if (partCount == 1) {
                            // 只有一条思维链：没有段落要拆，不传分隔符，
                            // 否则翻译模型会收到"文本可能含多段分隔标记"的提示
                            val part = reasoningParts[0]
                            if (part.reasoning.isNotBlank()) {
                                translationHandler.translateText(
                                    settings = settings,
                                    sourceText = part.reasoning,
                                    targetLanguage = targetLanguage,
                                ) { translatedText ->
                                    updateReasoningTranslationField(conversationId, messageId, 0, translatedText)
                                }.collect { }
                            }
                        } else {
                            // 打包发送：分隔符合并，一次请求，流式按分隔符拆分。
                            // 存储的分隔符不带首尾空行（设置页只让用户填中间标记），
                            // 发送时统一包装成 "\n\n<标记>\n\n" 与正文隔离。
                            val rawSeparator = settings.reasoningTranslateSeparator
                                .ifBlank { DEFAULT_REASONING_TRANSLATE_SEPARATOR.trim('\n') }
                            val separator = "\n\n${rawSeparator.trim('\n')}\n\n"
                            val combinedText = reasoningParts.joinToString(separator) { it.reasoning }.trim()
                            if (combinedText.isBlank()) return@launch

                            val buffer = StringBuilder()
                            var lastSegments: List<String> = emptyList()
                            var lastPending = ""

                            translationHandler.translateText(
                                settings = settings,
                                sourceText = combinedText,
                                targetLanguage = targetLanguage,
                                separator = separator,
                            ) { translatedText ->
                                // 每次回调传入累计全文（onStreamUpdate 语义为累计）。
                                // 每次都从累计全文重新切分，绝不复用跨回调的 segments 累积列表，
                                // 否则段落会被重复提取（重复 bug 根因）。
                                buffer.setLength(0)
                                buffer.append(translatedText)
                                val freshSegments = mutableListOf<String>()
                                extractReasoningSegments(buffer, separator, freshSegments)
                                // 流式更新：已拆出的段落写回对应 part，未完成段实时写回当前 part
                                lastSegments = freshSegments
                                lastPending = buffer.toString()
                                updateReasoningTranslationFields(
                                    conversationId = conversationId,
                                    messageId = messageId,
                                    segments = freshSegments,
                                    pending = lastPending,
                                )
                            }.collect { }

                            // 翻译结束：仍未拿到译文的段落置为 null（回落显示原文），不要一直停在"翻译中"
                            updateReasoningTranslationFields(
                                conversationId = conversationId,
                                messageId = messageId,
                                segments = lastSegments,
                                pending = lastPending,
                                inProgress = false,
                            )
                        }
                    }
                }

                saveConversation(conversationId, getConversationFlow(conversationId).value)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 出错时清空翻译字段
                clearReasoningTranslationField(conversationId, messageId, null)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    /**
     * 清空思维链翻译字段（只清思维链译文，不动整条消息的 translation）
     */
    fun clearReasoningTranslation(conversationId: Uuid, messageId: Uuid) {
        clearReasoningTranslationField(conversationId, messageId, null)
    }

    /**
     * 从流式缓冲区中提取分隔符之间的完整段落。
     * 缓冲区尾部可能残留不完整的分隔符前缀或半截段落，保留等待后续增量。
     */
    private fun extractReasoningSegments(
        buffer: StringBuilder,
        separator: String,
        segments: MutableList<String>,
    ) {
        while (true) {
            val idx = buffer.indexOf(separator)
            if (idx < 0) break
            val segment = buffer.substring(0, idx).trim()
            if (segment.isNotEmpty()) {
                segments.add(segment)
            }
            buffer.delete(0, idx + separator.length)
        }
    }

    /**
     * 更新思维链翻译字段（全部 part 统一值）
     */
    private fun clearReasoningTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String?
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        val updatedParts = msg.parts.map { part ->
                            if (part is UIMessagePart.Reasoning) {
                                part.copy(translation = translationText)
                            } else part
                        }
                        msg.copy(parts = updatedParts)
                    } else msg
                }
                node.copy(messages = updatedMessages)
            } else node
        }
        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    /**
     * 更新思维链翻译字段（按 part 下标）
     */
    private fun updateReasoningTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        reasoningIndex: Int,
        translationText: String?
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        var index = 0
                        val updatedParts = msg.parts.map { part ->
                            if (part is UIMessagePart.Reasoning) {
                                val current = index
                                index++
                                if (current == reasoningIndex) {
                                    part.copy(translation = translationText)
                                } else part
                            } else part
                        }
                        msg.copy(parts = updatedParts)
                    } else msg
                }
                node.copy(messages = updatedMessages)
            } else node
        }
        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    /**
     * 按顺序更新思维链翻译字段。
     * [segments] 为已完整拆出的段落（segments[i] → 第 i 个 Reasoning part）；
     * [pending] 为流式中尚未完成的当前段，实时写回第 segments.size 个 part，
     * 使单段/流式中译文也能实时刷新。
     */
    private fun updateReasoningTranslationFields(
        conversationId: Uuid,
        messageId: Uuid,
        segments: List<String>,
        pending: String = "",
        inProgress: Boolean = true,
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        var reasoningIndex = 0
                        val updatedParts = msg.parts.map { part ->
                            if (part is UIMessagePart.Reasoning) {
                                val index = reasoningIndex++
                                val translation = if (index < segments.size) {
                                    segments[index]
                                } else if (index == segments.size && pending.isNotBlank()) {
                                    pending
                                } else {
                                    // 翻译进行中：还没轮到的段落保持 ""（UI 显示"翻译中"），不要退回原文
                                    if (inProgress) "" else null
                                }
                                part.copy(translation = translation)
                            } else part
                        }
                        msg.copy(parts = updatedParts)
                    } else msg
                }
                node.copy(messages = updatedMessages)
            } else node
        }
        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val processedParts = preprocessUserInputParts(parts, assistant)
        var edited = false

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (!node.messages.any { it.id == messageId }) {
                return@map node
            }
            edited = true

            node.copy(
                messages = node.messages + UIMessage(
                    role = node.role,
                    parts = processedParts,
                ),
                selectIndex = node.messages.size
            )
        }

        if (!edited) return

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val copiedNodes = currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                part.copyWithForkedFileUrl()
                            }
                        )
                    }
                )
            }

        val existingTitles = conversationRepo
            .getConversationsOfAssistant(currentConversation.assistantId)
            .first()
            .mapTo(mutableSetOf()) { it.title }
        val forkConversation = createForkConversation(currentConversation, copiedNodes, existingTitles)

        saveConversation(forkConversation.id, forkConversation)
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.id == nodeId) {
                node.copy(selectIndex = selectIndex)
            } else {
                node
            }
        }

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)

        if (updatedConversation == null) {
            if (failIfMissing) {
                throw NotFoundException("Message not found")
            }
            return
        }

        saveConversation(conversationId, updatedConversation)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        return conversation.copy(messageNodes = updatedNodes)
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            return copied?.toString() ?: url
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = null)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(conversationId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        val jobs = synchronized(session) {
            session.messageQueue.pause()
            session.cancelJobs()
        }
        if (jobs.isEmpty()) return
        jobs.forEach { it.join() }
        finishInterruptedPendingTools(conversationId)
    }
}