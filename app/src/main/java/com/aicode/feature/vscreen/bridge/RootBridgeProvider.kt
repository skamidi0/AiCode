package com.aicode.feature.vscreen.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * 特权常驻进程把服务 Binder 回传给宿主 App 的唯一入口。
 *
 * Provider 必须 exported：shell / root 只能通过系统外部 Provider 访问看到它。仅放行 uid 0（root）
 * 与 2000（shell）；普通应用不可能是这两个 uid，无法伪造一个自己的服务 Binder。Provider 不持有数据，
 * query / insert / update / delete 均为空实现。
 *
 * Binder 回调由 [BridgeHost.onBinder] 静态注册（本 Provider 实例由系统创建，不经过 Hilt 构造）。
 */
class RootBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val caller = Binder.getCallingUid() % 100_000
        if (caller != 0 && caller != 2000) {
            throw SecurityException("uid $caller may not call vscreen bridge provider")
        }
        if (method != BridgeMain.METHOD || extras == null) return null
        val binder = extras.getBinder(BridgeMain.KEY_BINDER) ?: return null
        BridgeHost.onBinder(
            binder,
            extras.getInt(BridgeMain.KEY_UID, caller),
            extras.getInt(BridgeMain.KEY_PROTOCOL, 0)
        )
        return Bundle()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
