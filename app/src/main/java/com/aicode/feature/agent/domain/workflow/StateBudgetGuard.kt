package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.AgentMessage.AssistantMessage
import com.aicode.feature.agent.domain.model.AgentMessage.ToolResultMessage
import com.aicode.feature.agent.domain.model.AgentMessage.UserMessage
import com.aicode.feature.agent.domain.model.id
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * 运行状态字符预算的本地、确定性、可恢复裁剪器（二期 AXML 之外的 Agent 稳定性增量）。
 *
 * 背景：G7 预算护栏原本在 `stateChars > 200_000` 时直接终止整轮，且统计口径只累加
 * `ToolResultMessage.result`（UI/Room 全量），没有使用实际喂给模型的 `modelResult`，
 * 也没有在“可本地压缩”时尝试保留当前任务上下文。
 *
 * 本裁剪器**不新增/删除消息、不改消息 id 与工具调用配对、不改 Room schema**：
 * - 仅对“当前轮之前”的旧 [ToolResultMessage] 的**喂模型字段** [ToolResultMessage.modelResult]
 *   做头尾保留裁剪；持久化/UI 仍使用的全量 `result` 原样保留。
 * - 仅裁剪旧 [AssistantMessage.reasoning]（DeepSeek 思考文本）；
 *   `content`、`toolCalls`、`signature`、`thinkingBlocksJson` 原样保留（Anthropic 回传必需）。
 * - 被裁剪的原文先写入 [BudgetBackupSink]（生产为 filesDir 下的归档文件），
 *   裁剪标记为结构化单行，包含原始字符数与备份引用，避免静默丢状态。
 *
 * 不可压缩 / 备份失败 / 裁剪后仍超限时返回 [BudgetTrimResult.HardLimit]，
 * 由工作流映射为稳定错误码 [com.aicode.feature.agent.domain.audit.StopReason.BUDGET_STATE_HARD_LIMIT_CODE]，
 * 而不是假装压缩成功或直接产出半截结果。
 */
object StateBudgetGuard {

    /** 软上限：与历史 `MAX_STATE_CHARS` 对齐，超过后先尝试本地裁剪。 */
    const val SOFT_STATE_CHARS: Int = 200_000

    /**
     * 硬上限（预留）：即便完成安全裁剪仍超过该值时，判定为“本地不可恢复”，
     * 需用户导出/备份后新开会话。当前 G7 以 [SOFT_STATE_CHARS] 为触发线。
     */
    const val HARD_STATE_CHARS: Int = 400_000

    const val TOOL_RESULT_KEEP_HEAD: Int = 4_000
    const val TOOL_RESULT_KEEP_TAIL: Int = 4_000
    const val REASONING_KEEP_HEAD: Int = 1_200
    const val REASONING_KEEP_TAIL: Int = 800

    /** 裁剪标记版本，便于后续解析/迁移。 */
    const val MARKER_VERSION: Int = 1

    private const val KIND_TOOL_RESULT = "tool_result"
    private const val KIND_REASONING = "reasoning"
    private const val KIND_FULL_STATE = "full_state"

    private val archiveJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /** 全量旧 head 归档结果；路径/字节数供硬停错误和导出指引使用。 */
    data class FullStateArchive(
        val path: String,
        val bytes: Long,
        val chars: Int,
        val messageCount: Int,
        val categoryChars: Map<String, Int>,
        val manifestPath: String? = null,
    )

    /** 备份/归档抽象：测试用内存实现，生产用 [FileBudgetBackupSink]。 */
    interface BudgetBackupSink {
        /** 归档一段原文，返回可恢复引用（绝对路径或归档 key）；失败抛异常或返回 null。 */
        fun archive(messageId: String, kind: String, fullText: String): String?

        /** 归档完整旧消息 head；不支持的 sink 返回 null，由调用方安全硬停。 */
        fun archiveFullState(
            payload: String,
            metadata: Map<String, String>
        ): FullStateArchive? = null
    }

    /** 内存备份 sink，用于纯 JVM 单测。 */
    class InMemoryBudgetBackupSink : BudgetBackupSink {
        val archive: MutableMap<String, String> = LinkedHashMap()
        val fullArchives: MutableList<FullStateArchive> = mutableListOf()
        val fullPayloads: MutableMap<String, String> = LinkedHashMap()

        override fun archive(messageId: String, kind: String, fullText: String): String {
            val key = "$messageId.$kind"
            archive[key] = fullText
            return key
        }

        override fun archiveFullState(
            payload: String,
            metadata: Map<String, String>
        ): FullStateArchive {
            val key = "full-state-${UUID.randomUUID()}.json"
            fullPayloads[key] = payload
            val result = FullStateArchive(
                path = key,
                bytes = payload.toByteArray(Charsets.UTF_8).size.toLong(),
                chars = payload.length,
                messageCount = metadata["messageCount"]?.toIntOrNull() ?: 0,
                categoryChars = emptyMap(),
                manifestPath = key
            )
            fullArchives += result
            return result
        }
    }

    /**
     * 生产文件归档：`dir/<safeMessageId>.<kind>.txt`，并追加 `manifest.jsonl`。
     * 任何 IO 异常都向上抛出，由调用方决定“备份失败即不做有损裁剪”。
     */
    class FileBudgetBackupSink(val dir: File) : BudgetBackupSink {
        init {
            dir.mkdirs()
        }

        override fun archive(messageId: String, kind: String, fullText: String): String {
            val safeId = messageId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val file = File(dir, "$safeId.$kind.txt")
            file.writeText(fullText, Charsets.UTF_8)
            val ref = file.absolutePath
            appendManifest(
                messageId = safeId,
                kind = kind,
                chars = fullText.length,
                ref = ref,
                extra = null
            )
            return ref
        }

        override fun archiveFullState(
            payload: String,
            metadata: Map<String, String>
        ): FullStateArchive {
            val file = File(dir, "full-state-${System.currentTimeMillis()}-${UUID.randomUUID()}.json")
            file.writeText(payload, Charsets.UTF_8)
            val bytes = file.length()
            val categoryChars = metadata["categoryCharsJson"]
                ?.let { runCatching { archiveJson.decodeFromString<Map<String, Int>>(it) }.getOrNull() }
                .orEmpty()
            appendManifest(
                messageId = file.nameWithoutExtension,
                kind = KIND_FULL_STATE,
                chars = payload.length,
                ref = file.absolutePath,
                extra = buildString {
                    append(",\"bytes\":").append(bytes)
                    append(",\"messageCount\":").append(metadata["messageCount"]?.toIntOrNull() ?: 0)
                    append(",\"categoryChars\":").append(metadata["categoryCharsJson"] ?: "{}")
                }
            )
            return FullStateArchive(
                path = file.absolutePath,
                bytes = bytes,
                chars = payload.length,
                messageCount = metadata["messageCount"]?.toIntOrNull() ?: 0,
                categoryChars = categoryChars,
                manifestPath = File(dir, "manifest.jsonl").absolutePath
            )
        }

        private fun appendManifest(
            messageId: String,
            kind: String,
            chars: Int,
            ref: String,
            extra: String?
        ) {
            File(dir, "manifest.jsonl").appendText(
                buildString {
                    append("{\"messageId\":\"").append(messageId)
                    append("\",\"kind\":\"").append(kind)
                    append("\",\"chars\":").append(chars)
                    append(",\"ref\":\"").append(ref.replace("\\", "\\\\").replace("\"", "\\\""))
                    append('"')
                    if (extra != null) append(extra)
                    append("}\n")
                },
                Charsets.UTF_8
            )
        }
    }

    /** 预算指标。[modelFacingChars] 是实际喂给模型的口径；[persistedChars] 是 UI/Room 全量口径。 */
    data class BudgetMetrics(
        val messageCount: Int,
        val modelFacingChars: Int,
        val persistedChars: Int,
        val toolCallArgumentChars: Int,
        val userChars: Int = 0,
        val assistantContentChars: Int = 0,
        val assistantReasoningChars: Int = 0,
        val assistantSignatureChars: Int = 0,
        val assistantThinkingChars: Int = 0,
        val toolResultModelChars: Int = 0,
    ) {
        val categoryChars: Map<String, Int>
            get() = linkedMapOf(
                "user" to userChars,
                "assistant_content" to assistantContentChars,
                "assistant_reasoning" to assistantReasoningChars,
                "assistant_signature" to assistantSignatureChars,
                "assistant_thinking" to assistantThinkingChars,
                "tool_arguments" to toolCallArgumentChars,
                "tool_result_model" to toolResultModelChars,
            )
    }

    /** 一次裁剪的归档记录。 */
    data class ArchivedRef(
        val messageId: String,
        val kind: String,
        val originalChars: Int,
        val backupRef: String,
    )

    sealed class BudgetTrimResult {
        /** 未超软上限，无需裁剪。 */
        data class AlreadyWithin(val metrics: BudgetMetrics) : BudgetTrimResult()

        /** 成功裁剪且裁剪后模型口径回到软上限内，可继续当前轮。 */
        data class Compacted(
            val messages: List<AgentMessage>,
            val beforeModelChars: Int,
            val afterModelChars: Int,
            val archived: List<ArchivedRef>,
        ) : BudgetTrimResult()

        /** 旧 head 已全量归档并替换为结构化交接摘要，可继续当前轮。 */
        data class FullArchiveCompacted(
            val messages: List<AgentMessage>,
            val beforeModelChars: Int,
            val afterModelChars: Int,
            val archive: FullStateArchive,
        ) : BudgetTrimResult()

        /**
         * 无法安全压缩到软上限内。
         * @param reason 机器可读原因：`NO_COMPRESSIBLE_PAYLOAD` / `BACKUP_UNAVAILABLE` /
         * `STILL_OVER_SOFT_LIMIT` / `ACTIVE_TURN_PROTECTED` /
         * `FULL_ARCHIVE_STILL_OVER_SOFT_LIMIT` / `FULL_ARCHIVE_UNSAFE`。
         */
        data class HardLimit(
            val metrics: BudgetMetrics,
            val reason: String,
            val archived: List<ArchivedRef>,
            val backupDir: String?,
            val fullArchive: FullStateArchive? = null,
            val beforeModelChars: Int = metrics.modelFacingChars,
        ) : BudgetTrimResult()
    }

    /**
     * 计算预算指标。
     *
     * 口径（修复前→后）：
     * - 旧 `estimateStateChars` 对 `ToolResultMessage` 只数持久化全量 `result`，
     *   但实际请求在存在 `modelResult` 时使用精简字段，导致预算虚高、误杀。
     * - 现 [modelFacingChars] 对工具结果使用 `modelResult ?: result`，并补齐
     *   `signature` / `thinkingBlocksJson` / 工具调用参数等实际回传字段；
     *   [persistedChars] 单独统计 UI/Room 全量文本。两个指标**分别计算、不相加**，
     *   避免把同一工具结果在两个口径里双算。
     * - 不含图片二进制、消息 id/role 等结构化开销与 JSON 转义膨胀（这些只会让真实
     *   序列化更大），因此本值是偏保守的下界；序列化侧的精确大小由持久化/请求层另行统计。
     */
    fun metrics(messages: List<AgentMessage>): BudgetMetrics {
        var modelFacing = 0
        var persisted = 0
        var toolArgs = 0
        var userChars = 0
        var assistantContent = 0
        var assistantReasoning = 0
        var assistantSignature = 0
        var assistantThinking = 0
        var toolResultModel = 0
        messages.forEach { msg ->
            when (msg) {
                is UserMessage -> {
                    userChars += msg.content.length
                    modelFacing += msg.content.length
                    persisted += msg.content.length
                }
                is AssistantMessage -> {
                    val argsLen = msg.toolCalls.sumOf { it.name.length + it.arguments.toString().length }
                    toolArgs += argsLen
                    assistantContent += msg.content.length
                    assistantReasoning += msg.reasoning.length
                    assistantSignature += msg.signature.length
                    assistantThinking += msg.thinkingBlocksJson.length
                    modelFacing += msg.content.length + msg.reasoning.length +
                        msg.signature.length + msg.thinkingBlocksJson.length + argsLen
                    persisted += msg.content.length + msg.reasoning.length +
                        msg.signature.length + msg.thinkingBlocksJson.length + argsLen
                }
                is ToolResultMessage -> {
                    // 喂模型口径优先 modelResult；持久化/UI 口径始终是全量 result。
                    val feedLen = (msg.modelResult ?: msg.result).length
                    toolResultModel += feedLen
                    modelFacing += feedLen
                    persisted += msg.result.length
                }
            }
        }
        return BudgetMetrics(
            messageCount = messages.size,
            modelFacingChars = modelFacing,
            persistedChars = persisted,
            toolCallArgumentChars = toolArgs,
            userChars = userChars,
            assistantContentChars = assistantContent,
            assistantReasoningChars = assistantReasoning,
            assistantSignatureChars = assistantSignature,
            assistantThinkingChars = assistantThinking,
            toolResultModelChars = toolResultModel,
        )
    }

    /**
     * 在 [softCeiling] 超限时尝试本地裁剪。
     *
     * @param protectedFrom 起始保护下标（含），该下标之后的“当前轮”消息不裁剪；
     *        默认取最后一条用户消息，没有用户消息时取最后一个带工具调用的 Assistant。
     * @param sink 原文归档 sink；任何归档失败都会中止本次有损裁剪并返回 [BudgetTrimResult.HardLimit]。
     */
    fun trimForBudget(
        messages: List<AgentMessage>,
        sink: BudgetBackupSink,
        softCeiling: Int = SOFT_STATE_CHARS,
        protectedFrom: Int = computeProtectedFrom(messages),
        toolKeepHead: Int = TOOL_RESULT_KEEP_HEAD,
        toolKeepTail: Int = TOOL_RESULT_KEEP_TAIL,
        reasoningKeepHead: Int = REASONING_KEEP_HEAD,
        reasoningKeepTail: Int = REASONING_KEEP_TAIL,
    ): BudgetTrimResult {
        val before = metrics(messages)
        if (before.modelFacingChars <= softCeiling) {
            return BudgetTrimResult.AlreadyWithin(before)
        }

        // 先在不修改原列表的前提下完成归档与新列表构造；任一归档失败则整体放弃。
        val archived = ArrayList<ArchivedRef>()
        val replacements = HashMap<String, AgentMessage>()
        var hasCompressible = false
        var archiveFailed: String? = null

        for (i in 0 until protectedFrom) {
            val msg = messages[i]
            when (msg) {
                is ToolResultMessage -> {
                    val feed = msg.modelResult ?: msg.result
                    val threshold = toolKeepHead + toolKeepTail + MARKER_RESERVE_CHARS
                    if (feed.length <= threshold) continue
                    val fullForBackup = msg.result
                    val ref = try {
                        sink.archive(msg.id, KIND_TOOL_RESULT, fullForBackup)
                    } catch (t: Throwable) {
                        archiveFailed = t.message ?: "archive_failed"
                        null
                    }
                    if (ref == null) {
                        archiveFailed = archiveFailed ?: "archive_returned_null"
                        break
                    }
                    archived += ArchivedRef(msg.id, KIND_TOOL_RESULT, fullForBackup.length, ref)
                    val marker = buildToolMarker(feed, feed.length, ref, toolKeepHead, toolKeepTail)
                    replacements[msg.id] = msg.copy(modelResult = marker)
                    hasCompressible = true
                }
                is AssistantMessage -> {
                    val threshold = reasoningKeepHead + reasoningKeepTail + MARKER_RESERVE_CHARS
                    if (msg.reasoning.length <= threshold) continue
                    val ref = try {
                        sink.archive(msg.id, KIND_REASONING, msg.reasoning)
                    } catch (t: Throwable) {
                        archiveFailed = t.message ?: "archive_failed"
                        null
                    }
                    if (ref == null) {
                        archiveFailed = archiveFailed ?: "archive_returned_null"
                        break
                    }
                    archived += ArchivedRef(msg.id, KIND_REASONING, msg.reasoning.length, ref)
                    replacements[msg.id] =
                        msg.copy(reasoning = buildReasoningMarker(msg.reasoning, ref, reasoningKeepHead, reasoningKeepTail))
                    hasCompressible = true
                }
                is UserMessage -> Unit
            }
        }

        if (archiveFailed != null) {
            // 已成功归档的文件仍保留在磁盘/manifest 中；但本次不做任何内存替换，避免出现无法恢复的裁剪。
            return BudgetTrimResult.HardLimit(
                metrics = before,
                reason = "BACKUP_UNAVAILABLE:$archiveFailed",
                archived = archived,
                backupDir = (sink as? FileBudgetBackupSink)?.dir?.absolutePath,
                beforeModelChars = before.modelFacingChars,
            )
        }

        if (!hasCompressible) {
            return BudgetTrimResult.HardLimit(
                metrics = before,
                reason = if (protectedFrom <= 0) "ACTIVE_TURN_PROTECTED" else "NO_COMPRESSIBLE_PAYLOAD",
                archived = emptyList(),
                backupDir = (sink as? FileBudgetBackupSink)?.dir?.absolutePath,
                beforeModelChars = before.modelFacingChars,
            )
        }

        val next = messages.map { replacements[it.id] ?: it }
        val after = metrics(next)
        return if (after.modelFacingChars <= softCeiling) {
            BudgetTrimResult.Compacted(next, before.modelFacingChars, after.modelFacingChars, archived)
        } else {
            BudgetTrimResult.HardLimit(
                metrics = after,
                reason = "STILL_OVER_SOFT_LIMIT",
                archived = archived,
                backupDir = (sink as? FileBudgetBackupSink)?.dir?.absolutePath,
                beforeModelChars = before.modelFacingChars,
            )
        }
    }

    /**
     * 语义压缩也失败/无收益时的确定性全量归档兜底。
     *
     * 只归档并替换 [computeProtectedFrom] 之前的旧 head；保护边界之后的当前用户请求、
     * assistant toolCalls 与 tool results 原样保留，因此不会制造孤立 tool call/result。
     * 这里只修改本次模型请求使用的内存消息列表，不删除 Room 持久化原文。
     */
    fun archiveOldHeadForBudget(
        messages: List<AgentMessage>,
        sink: BudgetBackupSink,
        softCeiling: Int = SOFT_STATE_CHARS,
        protectedFrom: Int = computeProtectedFrom(messages),
    ): BudgetTrimResult {
        val before = metrics(messages)
        if (before.modelFacingChars <= softCeiling) {
            return BudgetTrimResult.AlreadyWithin(before)
        }
        if (protectedFrom <= 0) {
            return BudgetTrimResult.HardLimit(
                metrics = before,
                reason = "ACTIVE_TURN_PROTECTED_NO_OLD_HEAD",
                archived = emptyList(),
                backupDir = (sink as? FileBudgetBackupSink)?.dir?.absolutePath,
                beforeModelChars = before.modelFacingChars,
            )
        }

        val oldHead = messages.take(protectedFrom)
        val payload = try {
            archiveJson.encodeToString(oldHead)
        } catch (t: Throwable) {
            return BudgetTrimResult.HardLimit(
                metrics = before,
                reason = "FULL_ARCHIVE_SERIALIZE_FAILED:${t.message ?: "unknown"}",
                archived = emptyList(),
                backupDir = (sink as? FileBudgetBackupSink)?.dir?.absolutePath,
                beforeModelChars = before.modelFacingChars,
            )
        }
        val categoryJson = runCatching {
            archiveJson.encodeToString(before.categoryChars)
        }.getOrDefault("{}")
        val archive = try {
            sink.archiveFullState(
                payload,
                mapOf(
                    "messageCount" to oldHead.size.toString(),
                    "categoryCharsJson" to categoryJson,
                    "originalModelChars" to before.modelFacingChars.toString(),
                )
            )
        } catch (t: Throwable) {
            null
        }
        if (archive == null) {
            return BudgetTrimResult.HardLimit(
                metrics = before,
                reason = "FULL_ARCHIVE_BACKUP_UNAVAILABLE",
                archived = emptyList(),
                backupDir = (sink as? FileBudgetBackupSink)?.dir?.absolutePath,
                beforeModelChars = before.modelFacingChars,
            )
        }

        val summary = buildFullStateSummary(before, archive)
        val nextMessages = listOf(UserMessage(content = summary)) + messages.drop(protectedFrom)
        val after = metrics(nextMessages)
        val backupDir = (sink as? FileBudgetBackupSink)?.dir?.absolutePath
        return if (after.modelFacingChars <= softCeiling) {
            BudgetTrimResult.FullArchiveCompacted(
                messages = nextMessages,
                beforeModelChars = before.modelFacingChars,
                afterModelChars = after.modelFacingChars,
                archive = archive,
            )
        } else {
            BudgetTrimResult.HardLimit(
                metrics = after,
                reason = "FULL_ARCHIVE_STILL_OVER_SOFT_LIMIT",
                archived = emptyList(),
                backupDir = backupDir,
                fullArchive = archive,
                beforeModelChars = before.modelFacingChars,
            )
        }
    }

    internal fun buildFullStateSummary(
        before: BudgetMetrics,
        archive: FullStateArchive,
    ): String = buildString {
        append("【全量状态归档 v").append(MARKER_VERSION).append("】")
        append("早期对话 head 已完整序列化归档，当前轮工具调用/结果与 Room 原文均未删除。")
        append("archivePath=").append(archive.path)
        append("; bytes=").append(archive.bytes)
        append("; archivedChars=").append(archive.chars)
        append("; messages=").append(archive.messageCount)
        append("; manifest=").append(archive.manifestPath ?: archive.path)
        append("; categoryChars={")
        append(
            before.categoryChars.entries.joinToString(",") { (k, v) -> "$k=$v" }
        )
        append("}。")
        append("如需恢复早期上下文，请从 archivePath 读取完整 JSON；本摘要仅用于后续模型请求。")
    }

    /** 保护当前轮：最后一条用户消息；若没有则保护最后一个带工具调用的 Assistant（活跃工具单元）。 */
    fun computeProtectedFrom(messages: List<AgentMessage>): Int {
        val lastUser = messages.indexOfLast { it is UserMessage }
        if (lastUser >= 0) return lastUser
        val lastToolAssistant = messages.indexOfLast {
            it is AssistantMessage && it.toolCalls.isNotEmpty()
        }
        return if (lastToolAssistant >= 0) lastToolAssistant else messages.size
    }

    /** marker 结构化头部/说明的预留字符数（阈值判断用），避免“刚好等于窗口”的边界抖动。 */
    internal const val MARKER_RESERVE_CHARS: Int = 512

    internal fun buildToolMarker(
        feed: String,
        originalChars: Int,
        backupRef: String,
        keepHead: Int = TOOL_RESULT_KEEP_HEAD,
        keepTail: Int = TOOL_RESULT_KEEP_TAIL,
    ): String {
        val head = feed.take(keepHead)
        val tail = feed.takeLast(keepTail)
        val omitted = (originalChars - head.length - tail.length).coerceAtLeast(0)
        return buildString {
            append("【预算裁剪 v").append(MARKER_VERSION)
            append(" kind=").append(KIND_TOOL_RESULT)
            append(" originalChars=").append(originalChars)
            append(" omittedChars=").append(omitted)
            append(" backupRef=\"").append(backupRef).append("\"】")
            append("该工具结果原文已归档，以下仅保留首尾片段；如需完整内容请从 backupRef 恢复或重新执行该工具。\n")
            append("---- head ----\n").append(head)
            append("\n...[中间 ").append(omitted).append(" 字符已归档]...\n")
            append("---- tail ----\n").append(tail)
        }
    }

    internal fun buildReasoningMarker(
        reasoning: String,
        backupRef: String,
        keepHead: Int = REASONING_KEEP_HEAD,
        keepTail: Int = REASONING_KEEP_TAIL,
    ): String {
        val head = reasoning.take(keepHead)
        val tail = reasoning.takeLast(keepTail)
        val omitted = (reasoning.length - head.length - tail.length).coerceAtLeast(0)
        return buildString {
            append("【预算裁剪 v").append(MARKER_VERSION)
            append(" kind=").append(KIND_REASONING)
            append(" originalChars=").append(reasoning.length)
            append(" omittedChars=").append(omitted)
            append(" backupRef=\"").append(backupRef).append("\"】")
            append("早期思考过程已归档（不影响工具调用与最终答复）；如需原文请从 backupRef 恢复。\n")
            append(head)
            append("\n...[中间 ").append(omitted).append(" 字符已归档]...\n")
            append(tail)
        }
    }
}
