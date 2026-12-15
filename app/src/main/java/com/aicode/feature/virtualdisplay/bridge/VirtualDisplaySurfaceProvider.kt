package com.aicode.feature.virtualdisplay.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.view.Surface

/**
 * 特权子进程取回 Surface 的 Binder 入口。
 *
 * Provider 只做 token → [Surface] 查表回传；Surface 是 Parcelable，跨进程由 SurfaceFlinger 持有同一
 * SurfaceControl，ImageReader 在主进程仍可读到提交到该 Surface 的帧。Provider 不暴露任何普通应用可
 * 创建 Display 的能力。
 */
class VirtualDisplaySurfaceProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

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

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_PROVIDE_SURFACE) return null
        val token = extras?.getString(EXTRA_TOKEN) ?: return null
        val surface = VirtualDisplaySurfaceRegistry.consume(token) ?: return null
        return Bundle().apply {
            putParcelable(EXTRA_SURFACE, surface)
        }
    }

    companion object {
        const val METHOD_PROVIDE_SURFACE = "provide_surface"
        const val EXTRA_TOKEN = "surface_token"
        const val EXTRA_SURFACE = "surface"
    }
}
