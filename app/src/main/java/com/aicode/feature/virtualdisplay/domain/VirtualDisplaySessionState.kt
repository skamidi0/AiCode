package com.aicode.feature.virtualdisplay.domain

import android.view.Display

/**
 * 虚拟屏会话身份状态。
 *
 * 创建、激活、失效都携带同一个 [Token]；旧会话回调不能继续影响新会话。
 * 该类只做进程内状态保护，不持有系统 Display 或 Surface。
 */
class VirtualDisplaySessionState {
    class Token internal constructor()

    data class Active(val token: Token, val displayId: Int)

    private var token: Token? = null
    var active: Active? = null
        private set

    /** 开始一个新会话；同一时刻只允许一个未失效会话。 */
    fun begin(): Token {
        check(token == null) { "virtual display session already active" }
        return Token().also { token = it }
    }

    /** 把 Token 绑定到系统 displayId；Token 不匹配时拒绝激活。 */
    fun activate(expected: Token, displayId: Int): Boolean {
        require(displayId > Display.INVALID_DISPLAY)
        if (token !== expected) return false
        active = Active(expected, displayId)
        return true
    }

    fun isCurrent(expected: Token): Boolean = token === expected

    /** 失效当前会话；传入旧 Token 时不影响新会话。 */
    fun invalidate(expected: Token? = token): Boolean {
        if (expected == null || token !== expected) return false
        token = null
        active = null
        return true
    }
}
