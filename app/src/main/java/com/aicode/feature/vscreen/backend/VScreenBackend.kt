package com.aicode.feature.vscreen.backend

/**
 * 虚拟屏后端抽象。
 *
 * 分层约定（报告 §4.1）：工具层只调用本接口与 domain 规则；后端负责 Display、帧捕获、
 * 任务查询与输入注入。Phase 1 只落地进程内骨架；Shizuku / Root 的常驻 AIDL / Bridge
 * 通道不在本期实现，其实现类对特权方法返回能力不可用，不得伪造特权能力。
 */
interface VScreenBackend {

    /** 后端类型标识。 */
    val type: VScreenBackendType

    /** 探测后端可用性与能力集合；不创建会话，可重复调用。 */
    fun probe(): BackendCapabilities

    /** 按配置创建虚拟显示并建立会话；失败时不得遗留后台任务。 */
    fun createSession(config: VScreenSessionConfig): CreateSessionResult

    /** 关闭指定会话，释放其虚拟显示与帧资源。 */
    fun closeSession(sessionId: String)

    /** 启动应用到当前会话的虚拟显示；实现内必须做落点校验，回到主屏不得判成功。 */
    fun launchApp(sessionId: String, packageName: String, uri: String?): LaunchAppResult

    /** 查询当前会话虚拟显示上的任务列表。 */
    fun queryTasks(sessionId: String): List<VScreenTaskInfo>

    /** 取最新一帧；无可用帧时返回 null。 */
    fun captureFrame(sessionId: String): VScreenFrameSnapshot?

    /** 会话对应的输入注入器；后端不支持注入时返回 null。 */
    fun inputInjector(sessionId: String): VScreenInputInjector?

    /** 释放后端持有的全部资源（进程退出、设置总开关关闭等路径调用）。 */
    fun release()
}
