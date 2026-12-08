package com.aicode.feature.vscreen.backend

/**
 * Shell 命令内部生成器：只接收结构化字段，输出 `pm install` / `pm uninstall` 命令。
 *
 * 模型与 Tool 层不得拼接命令字符串；这里集中做包名 / 路径白名单校验与 shell 单词转义，
 * 避免参数被注入额外 shell 元字符（`;`、`|`、`&`、`$`、反引号、空白等）。
 */
internal object ShellCommandBuilder {

    /** 合法包名：字母数字、点、下划线，至少含一个点（与系统包名约定一致）。 */
    private val PACKAGE_NAME_REGEX = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")

    /** 合法绝对路径：仅允许字母数字、`/`、`_`、`-`、`.`、`+`、空格之外的 shell 危险字符一律拒绝。 */
    private val SAFE_PATH_REGEX = Regex("/[a-zA-Z0-9_./+\\-]+")
    private val COMPONENT_REGEX = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+")

    fun isValidPackageName(packageName: String): Boolean {
        val pkg = packageName.trim()
        return pkg.isNotEmpty() && pkg.length <= 255 && PACKAGE_NAME_REGEX.matches(pkg)
    }

    fun isValidApkPath(apkPath: String): Boolean {
        val path = apkPath.trim()
        return path.startsWith("/") && SAFE_PATH_REGEX.matches(path) && !path.contains("..")
    }

    /** 生成 `am start --display <displayId> -n <component>`；组件与 displayId 均做白名单校验。 */
    fun amStartOnDisplay(component: String, displayId: Int): String {
        require(displayId >= 0) { "非法虚拟显示 id：$displayId" }
        require(COMPONENT_REGEX.matches(component)) { "非法组件名：$component" }
        return "am start --display $displayId -n ${shellEscape(component)}"
    }

    /**
     * 生成 `pm install -r -d --user 0 <apkPath>`。
     * @throws IllegalArgumentException 包名 / 路径校验失败时抛出，调用方应转为 `PACKAGE_INVALID`。
     */
    fun installCommand(apkAbsolutePath: String): String {
        require(isValidApkPath(apkAbsolutePath)) { "非法 APK 路径：$apkAbsolutePath" }
        return "pm install -r -d --user 0 ${shellEscape(apkAbsolutePath)}"
    }

    /**
     * 生成 `pm uninstall --user 0 <packageName>`。
     * @throws IllegalArgumentException 包名校验失败时抛出，调用方应转为 `PACKAGE_INVALID`。
     */
    fun uninstallCommand(packageName: String): String {
        require(isValidPackageName(packageName)) { "非法包名：$packageName" }
        return "pm uninstall --user 0 ${shellEscape(packageName)}"
    }

    /** 单词级单引号转义：把内部单引号拆成 `'\''`，整体用单引号包裹。 */
    private fun shellEscape(word: String): String {
        val escaped = word.replace("'", "'\\''")
        return "'$escaped'"
    }
}
