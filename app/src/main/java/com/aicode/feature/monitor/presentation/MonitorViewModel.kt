package com.aicode.feature.monitor.presentation

import android.content.Context
import android.util.Base64
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.tool.browser.BrowserManager
import com.aicode.feature.agent.presentation.AgentUIState
import com.aicode.feature.agent.presentation.RunningToolOutput
import com.aicode.feature.agent.presentation.run.AgentRunManager
import com.aicode.feature.loghunter.data.Env
import com.aicode.feature.loghunter.data.RootShell as LogHunterRootShell
import com.aicode.feature.loghunter.data.StatusStore
import com.aicode.feature.phonecontrol.data.PhoneControlSettingsRepository
import com.aicode.feature.phonecontrol.domain.A11yKeeper
import com.aicode.feature.phonecontrol.domain.PhoneControlStatus
import com.aicode.feature.phonecontrol.domain.PhoneScreenSnapshot
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import javax.inject.Inject

/**
 * 监控台聚合 ViewModel。
 *
 * 数据源全部复用现有运行态，不新建后端事件总线：
 * - [AgentRunManager]：Agent 会话状态、正在运行 / 准备中的工具；
 * - [PhoneControlStatus]：无障碍手机控制的当前动作与最近步骤；
 * - [PhoneControlSettingsRepository]：最近操作记录；
 * - [BrowserManager]：内置浏览器 WebView 截图（后台浏览器任务的真实画面预览）；
 * - [LogHunterRootShell] / [Env] / [StatusStore]：Root 与 Hook 通道的实际连接状态；
 * - [ToolRegistry]：内置工具静态目录（二级页）。
 *
 * 后端未上报的字段保持 null / 空列表，UI 据此显示占位提示；无可用截图时预览区显示
 * 「暂无画面」，不用无障碍节点文本树填充。
 */
@HiltViewModel
class MonitorViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val agentRunManager: AgentRunManager,
    private val phoneStatus: PhoneControlStatus,
    private val phoneSettings: PhoneControlSettingsRepository,
    private val shizukuManager: ShizukuManager,
    private val toolRegistry: ToolRegistry,
    private val browserManager: BrowserManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(MonitorUiState())
    val uiState: StateFlow<MonitorUiState> = _uiState.asStateFlow()

    /** 画面截图快照（浏览器 WebView 截图；无截图时 file 为 null）。 */
    private val _snapshot = MutableStateFlow(MonitorSnapshot())
    val snapshot: StateFlow<MonitorSnapshot> = _snapshot.asStateFlow()

    /** 内置工具静态目录（二级页）。 */
    val catalogTools: StateFlow<List<MonitorToolCatalogItem>> = flow {
        emit(
            withContext(Dispatchers.IO) {
                toolRegistry.getToolDirectory().map { tool ->
                    MonitorToolCatalogItem(
                        name = tool.name,
                        description = tool.description,
                        group = tool.metadata.group,
                        summary = tool.metadata.summary
                    )
                }
            }
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        emptyList()
    )

    /** 步骤标题 → 首次观测到的时间戳，用于计算真实观测耗时。 */
    private val stepStartedAt = LinkedHashMap<String, Long>()

    /** 已结束工具调用缓冲（最近最多 30 条），供「已调用工具」记录回看。 */
    private val finishedToolCalls = LinkedHashMap<String, MonitorToolCall>()

    private val stepEntryIds = LinkedHashMap<String, String>()
    private val toolEntryIds = LinkedHashMap<String, String>()

    /** 截图刷新节流时间戳，避免每次 ticker 都重绘 WebView。 */
    private var lastSnapshotAt = 0L

    init {
        // 后台探测 Root 与 Hook 通道；RootShell 内部起线程执行 su，Env.refresh 在 IO 枚举环境。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { Env.refresh(context) }
            LogHunterRootShell.check()
        }
        // 周期性复测：用户授权 su / 模块被框架加载后，下一轮即可反映到监控台。
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                delay(REFRESH_INTERVAL_MS)
                runCatching { Env.refresh(context) }
                LogHunterRootShell.check()
            }
        }
        startSnapshotCollector()
        collectState()
    }

    private fun collectState() {
        val ticker = flow {
            while (true) {
                emit(Unit)
                delay(1_000L)
            }
        }
        viewModelScope.launch {
            val flows = listOf(
                agentRunManager.agentStates,
                phoneStatus.state,
                agentRunManager.runningTools,
                agentRunManager.preparingTools,
                phoneSettings.recentActionsFlow,
                ticker
            )
            combine(*flows.toTypedArray()) { values ->
                @Suppress("UNCHECKED_CAST")
                val agentStates = values[0] as Map<String, AgentUIState>
                val phone = values[1] as PhoneControlStatus.State
                val runningTools = values[2] as Map<String, Map<String, RunningToolOutput>>
                val preparingTools = values[3] as Map<String, String>
                val recentActions = values[4] as List<String>
                aggregate(agentStates, phone, runningTools, preparingTools, recentActions)
            }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MonitorUiState())
                .collect { _uiState.value = it }
        }
    }

    private fun aggregate(
        agentStates: Map<String, AgentUIState>,
        phone: PhoneControlStatus.State,
        runningTools: Map<String, Map<String, RunningToolOutput>>,
        preparingTools: Map<String, String>,
        recentActions: List<String>
    ): MonitorUiState {
        val now = System.currentTimeMillis()

        val stage = resolveStage(agentStates, phone)
        val agentError = agentStates.values.firstOrNull { it is AgentUIState.Error } as? AgentUIState.Error

        val activeToolName = runningTools.values.flatMap { it.values }.firstOrNull()?.toolName
            ?: preparingTools.values.firstOrNull()
        val taskTitle = phone.currentAction?.takeIf { it.isNotBlank() }
            ?: activeToolName?.takeIf { it.isNotBlank() }
            ?: ""

        val stepEntries = buildStepEntries(phone, recentActions, now)
        val toolEntries = buildToolEntries(runningTools, preparingTools, now)
        val flow = (stepEntries + toolEntries).sortedBy { it.startedAt }

        val activeCalls = runningTools.values.flatMap { it.values }.map { output ->
            MonitorToolCall(
                id = output.messageId,
                toolName = output.toolName.ifBlank { "tool" },
                args = output.toolArgs,
                startedAt = stepStartedAt.getOrPut(output.messageId) { now }
            )
        }
        val toolCalls = (finishedToolCalls.values.toList() + activeCalls)
            .distinctBy { it.id }
            .sortedByDescending { it.startedAt }
            .take(30)

        val prev = _uiState.value
        val startedAt = if (stage == MonitorStage.IDLE) null else prev.startedAt ?: now
        val lastActionAt = when {
            phone.currentAction != null -> now
            activeCalls.isNotEmpty() -> now
            flow.any { it.status == MonitorEntryStatus.RUNNING } -> now
            else -> prev.lastActionAt
        }

        val env = buildEnv()
        val logFiles = runCatching { FileLogger.listLogFiles() }.getOrDefault(emptyList())

        return prev.copy(
            stage = stage,
            targetPackage = env.targetPackage,
            targetAppLabel = env.targetAppLabel,
            taskTitle = taskTitle,
            startedAt = startedAt,
            lastActionAt = lastActionAt,
            paused = prev.paused,
            errorMessage = agentError?.message ?: phone.resultSummary?.takeIf { phone.success == false },
            flow = flow.take(40),
            toolCalls = toolCalls,
            env = env,
            snapshot = _snapshot.value,
            logFiles = logFiles
        )
    }

    private fun resolveStage(
        agentStates: Map<String, AgentUIState>,
        phone: PhoneControlStatus.State
    ): MonitorStage {
        if (phone.active) {
            val action = phone.currentAction.orEmpty()
            return when {
                containsAny(action, "open_app", "打开应用", "launch", "open app") -> MonitorStage.LAUNCHING_APP
                containsAny(action, "read_screen", "读屏", "read screen") -> MonitorStage.WAITING_PAGE
                containsAny(action, "click", "tap", "swipe", "long_press", "点击", "滑动", "按压") -> MonitorStage.CLICKING
                containsAny(action, "input", "输入", "type text") -> MonitorStage.INPUTTING
                else -> MonitorStage.WAITING_RESULT
            }
        }
        return when {
            agentStates.values.any { it is AgentUIState.Error } -> MonitorStage.ERROR
            agentStates.values.any { it is AgentUIState.Loading || it is AgentUIState.Streaming } -> MonitorStage.WAITING_RESULT
            else -> MonitorStage.IDLE
        }
    }

    private fun buildStepEntries(
        phone: PhoneControlStatus.State,
        recentActions: List<String>,
        now: Long
    ): List<MonitorFlowEntry> {
        val current = phone.recentSteps.toSet()
        stepStartedAt.keys.retainAll(current)
        stepEntryIds.keys.retainAll(current)

        val persisted = recentActions.filter { it !in current }
        val ordered = phone.recentSteps + persisted
        return ordered.reversed().mapIndexed { index, step ->
            val started = stepStartedAt.getOrPut(step) { now }
            val id = stepEntryIds.getOrPut(step) { "step-${step.hashCode()}" }
            val running = phone.active && step == phone.recentSteps.firstOrNull()
            MonitorFlowEntry(
                id = id,
                kind = kindForAction(step),
                title = step,
                status = if (running) MonitorEntryStatus.RUNNING else MonitorEntryStatus.SUCCESS,
                startedAt = started,
                finishedAt = if (running) null else now,
                logTag = step
            )
        }
    }

    private fun buildToolEntries(
        runningTools: Map<String, Map<String, RunningToolOutput>>,
        preparingTools: Map<String, String>,
        now: Long
    ): List<MonitorFlowEntry> {
        runningTools.values.flatMap { it.values }.forEach { output ->
            val existing = finishedToolCalls[output.messageId]
            if (existing == null) {
                finishedToolCalls[output.messageId] = MonitorToolCall(
                    id = output.messageId,
                    toolName = output.toolName.ifBlank { "tool" },
                    args = output.toolArgs,
                    startedAt = now
                )
            }
        }
        while (finishedToolCalls.size > 30) {
            finishedToolCalls.remove(finishedToolCalls.keys.first())
        }

        val active = runningTools.values.flatMap { it.values }.map { output ->
            val started = stepStartedAt.getOrPut(output.messageId) { now }
            val id = toolEntryIds.getOrPut(output.messageId) { "tool-${output.messageId}" }
            MonitorFlowEntry(
                id = id,
                kind = "tool",
                title = output.toolName.ifBlank { "tool" },
                detail = output.toolArgs,
                status = MonitorEntryStatus.RUNNING,
                startedAt = started,
                logTag = output.toolName
            )
        }
        val preparing = preparingTools.values.map { name ->
            MonitorFlowEntry(
                id = "preparing-$name",
                kind = "tool",
                title = name,
                status = MonitorEntryStatus.PENDING,
                startedAt = now
            )
        }
        return active + preparing
    }

    private fun buildEnv(): MonitorEnvState {
        val a11yEnabled = A11yKeeper.isServiceEnabled(context)

        val rootChecked = LogHunterRootShell.checked
        val rootAvailable = LogHunterRootShell.available
        val rootDetail = when {
            !rootChecked -> "正在检测 Root 状态…"
            rootAvailable -> ""
            LogHunterRootShell.isRootedLikely() -> "疑似已 Root，但尚未授权本应用 su"
            else -> LogHunterRootShell.lastOutput.ifBlank { "未发现 su，或未获取 Root 权限" }
        }

        val envInfo = Env.peek()
        val aliveCount = StatusStore.all(context).count { (_, json) -> StatusStore.alive(json) }
        val hookState = when {
            aliveCount > 0 -> "alive"
            envInfo?.state == "alive" -> "alive"
            envInfo?.state == "unknown" -> "unknown"
            else -> "none"
        }
        val hookDetail = buildString {
            envInfo?.detail?.takeIf { it.isNotBlank() }?.let { append(it) }
            if (aliveCount > 0) {
                if (isNotEmpty()) append("\n")
                append("已连接 $aliveCount 个目标进程")
            }
        }

        val packageName = PhoneScreenSnapshot.packageName
        val appLabel = packageName?.let { resolveAppLabel(it) }
        return MonitorEnvState(
            accessibilityEnabled = a11yEnabled,
            shizukuState = shizukuManager.state.value,
            rootChecked = rootChecked,
            rootAvailable = rootAvailable,
            rootDetail = rootDetail,
            hookState = hookState,
            hookDetail = hookDetail,
            hookAliveCount = aliveCount,
            targetPackage = packageName,
            targetAppLabel = appLabel,
            snapshotNodeCount = PhoneScreenSnapshot.nodes().size,
            snapshotUpdatedAt = PhoneScreenSnapshot.updatedAt
        )
    }

    /** 后台浏览器 WebView 截图：有标签页时节流抓取，写入缓存文件供预览区展示。 */
    private fun startSnapshotCollector() {
        viewModelScope.launch {
            browserManager.state.collect { browserState ->
                val now = System.currentTimeMillis()
                if (browserState.tabs.isEmpty()) {
                    _snapshot.value = MonitorSnapshot()
                    return@collect
                }
                if (now - lastSnapshotAt < SNAPSHOT_THROTTLE_MS) return@collect
                lastSnapshotAt = now

                val image: AgentImage? = runCatching { browserManager.screenshot() }.getOrNull()
                val bytes = image?.base64Data?.takeIf { it.isNotBlank() }?.let {
                    runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull()
                }
                if (bytes == null || bytes.isEmpty()) {
                    _snapshot.value = MonitorSnapshot()
                    return@collect
                }
                val shot = runCatching {
                    val dir = File(context.cacheDir, "monitor").apply { mkdirs() }
                    File(dir, "latest-shot.jpg").also { file ->
                        file.outputStream().use { it.write(bytes) }
                    }
                }.getOrNull()
                _snapshot.value = if (shot != null) {
                    MonitorSnapshot(file = shot, updatedAt = now, source = "browser")
                } else {
                    MonitorSnapshot()
                }
            }
        }
    }

    private fun resolveAppLabel(packageName: String): String? = runCatching {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(info).toString()
    }.getOrNull()

    private fun kindForAction(action: String): String = when {
        containsAny(action, "open_app", "打开应用", "launch") -> "open_app"
        containsAny(action, "read_screen", "读屏", "read screen") -> "wait_page"
        containsAny(action, "click", "tap", "点击") -> "click"
        containsAny(action, "input", "输入", "type") -> "input"
        containsAny(action, "swipe", "滑动") -> "click"
        else -> "wait_nav"
    }

    private fun containsAny(text: String, vararg keywords: String): Boolean =
        keywords.any { keyword -> text.contains(keyword, ignoreCase = true) }

    // ── 底部控制 ──

    /** 暂停 / 继续：委托给当前活动会话的 goal 暂停；无活动会话时仅切换本地展示态。 */
    fun togglePause() {
        val newPaused = !_uiState.value.paused
        val activeIds = agentRunManager.activeSessionIds()
        if (activeIds.isNotEmpty()) {
            activeIds.forEach { agentRunManager.setGoalPaused(it, newPaused) }
        }
        _uiState.value = _uiState.value.copy(paused = newPaused)
    }

    /** 停止全部正在运行的 Agent 会话。 */
    fun stopAgentRun() {
        agentRunManager.stopAllAgents()
        _uiState.value = _uiState.value.copy(paused = false)
    }

    /** 把目标应用拉到前台；无目标包名或无启动 Intent 时返回 false。 */
    fun openTargetApp(): Boolean {
        val pkg = PhoneScreenSnapshot.packageName ?: return false
        val pm = context.packageManager
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 20_000L
        private const val SNAPSHOT_THROTTLE_MS = 2_500L
    }
}
