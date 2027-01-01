package com.aicode.feature.smali.domain

/** 类名 / smali 相对路径归一化为 dex 内部 type 描述符（`Lcom/foo/Bar;`）。 */
object SmaliTypeNames {

    /**
     * @param className 如 `com.foo.Bar` 或 `Lcom/foo/Bar;`
     * @param smaliPath 如 `com/foo/Bar.smali` 或 `com/foo/Bar`
     * @throws SmaliPatchException PATH_ESCAPE（smaliPath 非法）或 BAD_ARGS（两者皆空）
     */
    fun normalize(className: String?, smaliPath: String?): String {
        val cn = className?.trim().orEmpty()
        val sp = smaliPath?.trim().orEmpty()
        if (cn.isEmpty() && sp.isEmpty()) {
            throw SmaliPatchException(SmaliErrorCode.BAD_ARGS, "className 与 smaliPath 必须提供其中之一")
        }
        if (cn.isNotEmpty()) {
            return when {
                cn.startsWith("L") && cn.endsWith(";") -> cn
                cn.startsWith("L") -> "$cn;"
                else -> "L" + cn.replace('.', '/') + ";"
            }
        }
        val safe = SmaliPathGuard.validateRelativeSmaliPath(sp)
        val noExt = if (safe.lowercase().endsWith(".smali")) safe.substring(0, safe.length - 6) else safe
        return "L$noExt;"
    }

    /** type 描述符 -> smali 相对路径（`Lcom/foo/Bar;` -> `com/foo/Bar.smali`）。 */
    fun toSmaliPath(type: String): String =
        type.removePrefix("L").removeSuffix(";") + ".smali"
}
