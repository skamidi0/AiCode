package com.aicode.feature.yucapture.domain

import android.content.Context
import android.content.Intent
import android.net.Uri

interface YuCapturePackageProbe {
    fun isInstalled(): Boolean
    fun openCompanion(): Boolean
    fun openInstallGuide(): Boolean
}

class AndroidYuCapturePackageProbe(private val context: Context) : YuCapturePackageProbe {
    override fun isInstalled(): Boolean = try {
        context.packageManager.getLaunchIntentForPackage(YUCAPTURE_PACKAGE_NAME) != null
    } catch (_: Exception) {
        false
    }

    override fun openCompanion(): Boolean = try {
        val intent = context.packageManager.getLaunchIntentForPackage(YUCAPTURE_PACKAGE_NAME)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    override fun openInstallGuide(): Boolean = try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(YUCAPTURE_RELEASE_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }
}
