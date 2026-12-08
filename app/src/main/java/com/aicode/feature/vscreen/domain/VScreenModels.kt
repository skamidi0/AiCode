package com.aicode.feature.vscreen.domain

/** 虚拟屏后端选择策略；首期 UI 只保存偏好，实际后端绑定在会话管理器中完成。 */
enum class VScreenBackendPreference {
    AUTO,
    SHIZUKU,
    ROOT;

    companion object {
        fun fromName(name: String?): VScreenBackendPreference =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
    }
}

/** 虚拟屏会话生命周期状态。 */
enum class VScreenSessionState {
    INACTIVE,
    PROBING,
    AUTHORIZING,
    STARTING,
    RUNNING,
    TAKEOVER,
    STOPPING,
    ERROR
}

/** 当前谁持有副屏输入控制权。 */
enum class VScreenControlLease {
    NONE,
    AGENT,
    USER
}

/** 安装/卸载任务状态；审批未完成前不得进入安装或卸载命令通道。 */
enum class VScreenPackageTaskStatus {
    PENDING,
    APPROVAL_REQUIRED,
    INSTALLING,
    UNINSTALLING,
    SUCCEEDED,
    FAILED,
    REJECTED,
    CANCELLED
}

/** 包管理动作类型，用于审批摘要和审计日志。 */
enum class VScreenPackageAction {
    INSTALL_APK,
    UNINSTALL_PACKAGE
}

/**
 * 一次高危包管理任务的不可变记录。
 *
 * [approved] 为 false 时，实现层不得启动系统安装/卸载器，也不得执行 `pm install` / `pm uninstall`。
 */
data class VScreenPackageTask(
    val taskId: String,
    val action: VScreenPackageAction,
    val packageName: String,
    val packageLabel: String,
    val source: String,
    val backend: String,
    val status: VScreenPackageTaskStatus,
    val approved: Boolean,
    val reason: String,
    val createdAt: Long,
    val finishedAt: Long? = null,
    val errorMessage: String? = null
) {
    val isHighRisk: Boolean = true
}

/** 虚拟屏预览悬浮窗的持久化外观与位置。 */
data class VScreenOverlayAppearance(
    val widthDp: Int = DEFAULT_PREVIEW_WIDTH_DP,
    val heightDp: Int = DEFAULT_PREVIEW_HEIGHT_DP,
    val opacity: Float = DEFAULT_OPACITY,
    val autoCollapse: Boolean = true,
    val backgroundOnly: Boolean = false,
    val overlayX: Int = -1,
    val overlayY: Int = -1
) {
    companion object {
        const val MIN_PREVIEW_WIDTH_DP = 160
        const val MAX_PREVIEW_WIDTH_DP = 360
        const val MIN_PREVIEW_HEIGHT_DP = 220
        const val MAX_PREVIEW_HEIGHT_DP = 520
        const val MIN_OPACITY = 0.35f
        const val MAX_OPACITY = 1.0f
        const val DEFAULT_PREVIEW_WIDTH_DP = 220
        const val DEFAULT_PREVIEW_HEIGHT_DP = 360
        const val DEFAULT_OPACITY = 0.85f
    }
}

/** 受保护包名：不允许通过虚拟屏卸载，也不允许加入可操作白名单。 */
object VScreenProtectedPackages {
    private val defaultProtected = setOf(
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.providers.telephony",
        "com.android.providers.contacts",
        "com.android.providers.mms",
        "com.android.mms",
        "com.android.launcher",
        "com.android.launcher3",
        "com.google.android.packageinstaller",
        "com.skimd",
        "com.skimd.debug",
        "com.aicode",
        "com.aicode.debug",

        // 第三方支付与钱包
        "com.eg.android.AlipayGphone",
        "com.tencent.mm",
        "com.unionpay",
        "com.unionpay.tsmservice",
        "com.chinatelecom.bestpayclient",
        "com.jd.jrapp",
        "cn.gov.pbc.dcep",
        "com.paypal.android.p2pmobile",
        "com.samsung.android.spay",

        // 银行与网络银行
        "com.mybank.android.phone",
        "com.webank.wemoney",
        "com.icbc",
        "com.chinamworld.main",
        "com.android.bankabc",
        "com.chinamworld.bocmbci",
        "com.bankcomm.Bankcomm",
        "cmb.pb",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "com.yitong.mbank.psbc",
        "cn.com.spdb.mobilebank.per",
        "com.cmbc.newmbank",
        "com.ecitic.bank.mobile",
        "com.cebbank.mobile.cemb",
        "com.pingan.paces.ccms",
        "com.cgbchina.xpt",
        "com.bankofbeijing.mobilebanking",
        "com.boc.bocsoft.phone.enterprise",
        "com.bochk.app.aos",
        "com.zhongan.ibank",

        // 券商与证券交易
        "com.hexin.plat.android",
        "com.eastmoney.android.berlin",
        "com.lphtsccft",
        "com.xueqiu.android",
        "cn.futu.trader",
        "com.tigerbrokers.stock"
    )

    private val protectedPrefixes = listOf(
        "com.skimd",
        "com.aicode",
        "com.android.phone",
        "com.android.mms",
        "com.android.providers.telephony",
        "com.android.providers.contacts",
        "com.android.providers.mms"
    )

    private val protectedKeywords = listOf(
        "bank", "banking", "pay", "payment", "wallet", "unionpay",
        "icbc", "cmb", "cmbc", "spdb", "psbc", "boc", "securities",
        "stock", "trader", "finance", "wealth"
    )

    fun isProtected(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return true
        val pkg = packageName.trim().lowercase()
        if (pkg in defaultProtected) return true
        if (protectedPrefixes.any { pkg.startsWith(it) }) return true
        return protectedKeywords.any { keyword -> pkg.contains(keyword, ignoreCase = true) }
    }
}
