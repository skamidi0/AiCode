package com.aicode.feature.vscreen.backend

/**
 * 定向输入注入器；按会话绑定，只向目标虚拟显示投递事件。
 *
 * Phase 1 进程内后端不具备特权注入能力，默认实现返回能力不可用；真实 Root / Shizuku
 * 常驻 Bridge 落地后再替换为本接口的实现。
 */
interface VScreenInputInjector {

    /** 注入器当前实际可用的能力集合。 */
    val capabilities: Set<VScreenCapability>

    /** 单点触摸；坐标为副屏逻辑坐标系。 */
    fun tap(x: Int, y: Int): BackendResult

    /** 滑动 / 拖拽；[durationMs] 为按下到抬起的总时长。 */
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): BackendResult

    /** 长按。 */
    fun longPress(x: Int, y: Int, durationMs: Int): BackendResult

    /** 全局按键；[keycode] 对应 [android.view.KeyEvent] 常量。 */
    fun keyEvent(keycode: Int): BackendResult

    /**
     * 向目标副屏注入文本。[replace] 为 true 时先尽力清空既有输入，再写入字符事件；
     * 字符由虚拟键盘字符表映射为按键事件，无法映射的字符按失败处理。
     */
    fun inputText(text: String, replace: Boolean): BackendResult
}

/** 不可用注入器：所有方法统一返回能力缺失，避免上层误判输入已下发。 */
class UnavailableInputInjector(
    override val capabilities: Set<VScreenCapability> = emptySet()
) : VScreenInputInjector {

    override fun tap(x: Int, y: Int): BackendResult = unavailable()
    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): BackendResult = unavailable()
    override fun longPress(x: Int, y: Int, durationMs: Int): BackendResult = unavailable()
    override fun keyEvent(keycode: Int): BackendResult = unavailable()
    override fun inputText(text: String, replace: Boolean): BackendResult = unavailable()

    private fun unavailable(): BackendResult =
        BackendResult.Fail(
            code = BackendResult.CODE_CAPABILITY_UNAVAILABLE,
            message = "当前后端不提供定向输入注入能力。"
        )
}
