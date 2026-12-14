package com.aicode.feature.virtualdisplay.domain

import android.app.TaskInfo
import android.view.Display
import java.lang.reflect.InvocationTargetException

/**
 * 虚拟屏任务选择与迁回主屏的纯规则；反射调用 ActivityTaskManager 时只做降级错误码。
 *
 * 任务候选选择严格限定在目标虚拟屏上，避免把主屏同名旧任务误迁走。
 */
object VirtualDisplayTaskMover {
    data class TaskCandidate(
        val taskId: Int,
        val displayId: Int,
        val packageName: String,
        val visible: Boolean = true,
        val hasRunningActivity: Boolean = true,
    )

    data class MoveResult(
        val ok: Boolean,
        val code: String,
        val taskId: Int = -1,
        val source: String = "",
        val errorType: String = ""
    )

    fun selectTaskForMainHandoff(
        candidates: List<TaskCandidate>,
        virtualDisplayId: Int,
        expectedPackage: String
    ): TaskCandidate? {
        if (!VirtualDisplayRoutingPolicy.isVirtualDisplay(virtualDisplayId)) return null
        val normalizedPackage = expectedPackage.trim()
        val onVirtualDisplay = candidates.filter {
            it.taskId > 0 && it.displayId == virtualDisplayId && it.hasRunningActivity
        }
        if (onVirtualDisplay.isEmpty()) return null
        if (normalizedPackage.isNotEmpty()) {
            onVirtualDisplay.firstOrNull { it.visible && it.packageName == normalizedPackage }?.let { return it }
        }
        onVirtualDisplay.firstOrNull { it.visible }?.let { return it }
        if (normalizedPackage.isNotEmpty()) {
            onVirtualDisplay.firstOrNull { it.packageName == normalizedPackage }?.let { return it }
        }
        return onVirtualDisplay.first()
    }

    fun moveVirtualTaskToMainDisplay(
        atmService: Any?,
        virtualDisplayId: Int,
        expectedPackage: String,
        focusAfterMove: Boolean = false
    ): MoveResult {
        if (!VirtualDisplayRoutingPolicy.isVirtualDisplay(virtualDisplayId)) {
            return MoveResult(ok = false, code = "INVALID_DISPLAY_ID")
        }
        if (atmService == null) return MoveResult(ok = false, code = "ATM_UNAVAILABLE")

        val (candidates, source, queryErrorType) = queryCandidates(atmService, virtualDisplayId)
        val selected = selectTaskForMainHandoff(candidates, virtualDisplayId, expectedPackage)
            ?: return MoveResult(
                ok = false,
                code = if (queryErrorType.isNotBlank() && candidates.isEmpty()) "TASK_QUERY_FAILED" else "TASK_NOT_FOUND",
                source = source,
                errorType = queryErrorType
            )

        val moveMethod = atmService.javaClass.methods.firstOrNull {
            it.name == "moveRootTaskToDisplay" &&
                it.parameterCount == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: return MoveResult(
            ok = false,
            code = "MOVE_METHOD_NOT_FOUND",
            taskId = selected.taskId,
            source = source
        )

        try {
            moveMethod.invoke(atmService, selected.taskId, Display.DEFAULT_DISPLAY)
        } catch (exception: Exception) {
            val cause = unwrapCause(exception)
            return MoveResult(
                ok = false,
                code = "MOVE_EXCEPTION",
                taskId = selected.taskId,
                source = source,
                errorType = cause.javaClass.simpleName
            )
        }

        if (focusAfterMove) {
            runCatching {
                atmService.javaClass.methods.firstOrNull {
                    it.name == "setFocusedRootTask" &&
                        it.parameterCount == 1 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType
                }?.invoke(atmService, selected.taskId)
            }
        }
        return MoveResult(ok = true, code = "OK", taskId = selected.taskId, source = source)
    }

    private data class QueryOutcome(
        val candidates: List<TaskCandidate>,
        val source: String,
        val errorType: String = ""
    )

    private fun queryCandidates(atmService: Any, virtualDisplayId: Int): QueryOutcome {
        val methods = atmService.javaClass.methods
        var lastErrorType = ""
        val rootTasksMethod = methods.firstOrNull {
            it.name == "getAllRootTaskInfosOnDisplay" &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (rootTasksMethod != null) {
            try {
                val rawList = rootTasksMethod.invoke(atmService, virtualDisplayId) as? List<*>
                if (!rawList.isNullOrEmpty()) {
                    val candidates = rawList.mapNotNull {
                        extractCandidate(it, fallbackDisplayId = virtualDisplayId, resolveParentRootTask = false)
                    }
                    if (candidates.isNotEmpty()) return QueryOutcome(candidates, source = "root_tasks")
                }
            } catch (exception: Exception) {
                lastErrorType = unwrapCause(exception).javaClass.simpleName
            }
        }

        val getTasksMethod = methods.firstOrNull {
            it.name == "getTasks" && it.parameterCount == 4
        } ?: methods.firstOrNull {
            it.name == "getTasks" && it.parameterCount == 3
        } ?: methods.firstOrNull {
            it.name == "getTasks" && it.parameterCount == 1
        }
        if (getTasksMethod != null) {
            try {
                val rawList = when (getTasksMethod.parameterCount) {
                    4 -> getTasksMethod.invoke(atmService, 50, false, false, virtualDisplayId)
                    3 -> getTasksMethod.invoke(atmService, 50, false, false)
                    1 -> getTasksMethod.invoke(atmService, 50)
                    else -> null
                } as? List<*>
                if (rawList != null) {
                    val candidates = rawList.mapNotNull {
                        extractCandidate(it, fallbackDisplayId = Display.INVALID_DISPLAY, resolveParentRootTask = true)
                    }
                    return QueryOutcome(candidates, source = "running_tasks", errorType = lastErrorType)
                }
            } catch (exception: Exception) {
                lastErrorType = unwrapCause(exception).javaClass.simpleName
            }
        }
        return QueryOutcome(emptyList(), source = "", errorType = lastErrorType)
    }

    private fun extractCandidate(
        raw: Any?,
        fallbackDisplayId: Int,
        resolveParentRootTask: Boolean
    ): TaskCandidate? {
        if (raw == null) return null
        val leafTaskId = (raw as? TaskInfo)?.taskId ?: readIntField(raw, "taskId") ?: return null
        val parentTaskId = if (resolveParentRootTask) readIntField(raw, "parentTaskId") ?: -1 else -1
        val effectiveTaskId = if (parentTaskId > 0) parentTaskId else leafTaskId
        val displayId = readIntField(raw, "displayId") ?: fallbackDisplayId
        val packageName = extractPackageName(raw)
        val visible = readBooleanField(raw, "visible")
            ?: readBooleanField(raw, "isVisible")
            ?: readBooleanField(raw, "isVisibleRequested")
            ?: true
        val isRunning = readBooleanField(raw, "isRunning")
        val hasActivityComponent = if (raw is TaskInfo) {
            raw.topActivity != null || raw.baseActivity != null ||
                raw.baseIntent.component != null || !raw.baseIntent.`package`.isNullOrBlank()
        } else {
            packageName.isNotEmpty()
        }
        val hasRunningActivity = when (isRunning) {
            true -> hasActivityComponent
            false -> false
            null -> hasActivityComponent
        }
        return TaskCandidate(
            taskId = effectiveTaskId,
            displayId = displayId,
            packageName = packageName,
            visible = visible,
            hasRunningActivity = hasRunningActivity
        )
    }

    private fun extractPackageName(raw: Any): String {
        if (raw is TaskInfo) {
            return raw.topActivity?.packageName
                ?: raw.baseActivity?.packageName
                ?: raw.baseIntent.component?.packageName
                ?: raw.baseIntent.`package`
                ?: ""
        }
        return readStringField(raw, "packageName")
            ?: readComponentPackage(raw, "topActivity")
            ?: readComponentPackage(raw, "baseActivity")
            ?: ""
    }

    private fun readComponentPackage(target: Any, fieldName: String): String? {
        val component = readFieldValue(target, fieldName) ?: return null
        return runCatching { component.javaClass.getMethod("getPackageName").invoke(component) as? String }.getOrNull()
    }

    private fun readIntField(target: Any, fieldName: String): Int? = readFieldValue(target, fieldName) as? Int
    private fun readBooleanField(target: Any, fieldName: String): Boolean? = readFieldValue(target, fieldName) as? Boolean
    private fun readStringField(target: Any, fieldName: String): String? = readFieldValue(target, fieldName) as? String

    private fun readFieldValue(target: Any, fieldName: String): Any? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null && clazz != Any::class.java) {
            val field = runCatching { clazz.getDeclaredField(fieldName) }.getOrNull() ?: runCatching {
                clazz.getField(fieldName)
            }.getOrNull()
            if (field != null) {
                return runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun unwrapCause(exception: Exception): Throwable =
        (exception as? InvocationTargetException)?.cause ?: exception
}
