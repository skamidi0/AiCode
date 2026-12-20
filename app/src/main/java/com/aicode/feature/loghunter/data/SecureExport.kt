package com.aicode.feature.loghunter.data

import android.content.Context
import com.aicode.feature.loghunter.common.LogRecord
import java.io.File
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 加密导出（高级功能）。
 *
 * 日志本身是敏感数据（含 token、手机号、接口明文），明文分享等于二次泄露。
 * 导出格式为 .lhz（zip 内含加密数据 + 元信息）， AES-256-GCM 认证加密，
 * 口令经 PBKDF2（20 万次迭代）派生。GCM 同时保证完整性——口令错误立刻报错，
 * 不会解出一堆乱码。
 *
 * 兼容性：minSdk 24 上 PBKDF2WithHmacSHA256 不可用（API 26+），
 * 自动降级 PBKDF2WithHmacSHA1；两者派生结果不同，meta 里记录所用算法。
 */
object SecureExport {

    private const val PBKDF2_SHA256 = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_SHA1 = "PBKDF2WithHmacSHA1"
    private const val ITERATIONS = 200_000
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val MAGIC = "LHZ1"

    /** 加密导出，返回 .lhz 文件（写在 cacheDir/exports 下，调用方负责分享/落地） */
    fun encrypt(ctx: Context, name: String, records: List<LogRecord>, format: String, password: String): File? {
        if (password.isBlank() || records.isEmpty()) return null
        return try {
            val plain = StringBuilder().also { sb ->
                records.sortedBy { it.timeMs }.forEach { sb.append(it.format(format)) }
            }.toString().toByteArray(Charsets.UTF_8)

            val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
            val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
            val (algo, key) = deriveKey(password, salt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val body = cipher.doFinal(plain)

            val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
            val out = File(dir, name)
            ZipOutputStream(out.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("meta.json"))
                zip.write(
                    ("{\"magic\":\"$MAGIC\",\"kdf\":\"$algo\",\"iter\":$ITERATIONS," +
                            "\"salt\":\"${b64(salt)}\",\"iv\":\"${b64(iv)}\",\"count\":${records.size}}")
                        .toByteArray(Charsets.UTF_8)
                )
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("data.enc"))
                zip.write(body)
                zip.closeEntry()
            }
            out
        } catch (_: Throwable) {
            null
        }
    }

    /** 解密 .lhz，返回明文文本；口令错误返回 null */
    fun decrypt(file: File, password: String): String? {
        if (password.isBlank()) return null
        return try {
            ZipFile(file).use { zip ->
                val meta = zip.getEntry("meta.json")?.let { e ->
                    zip.getInputStream(e).bufferedReader().use { it.readText() }
                } ?: return null
                val m = org.json.JSONObject(meta)
                if (m.optString("magic") != MAGIC) return null
                val salt = unb64(m.getString("salt"))
                val iv = unb64(m.getString("iv"))
                val algo = m.optString("kdf", PBKDF2_SHA1)
                val iter = m.optInt("iter", ITERATIONS)
                val (_, key) = deriveKey(password, salt, algo, iter)
                val body = zip.getEntry("data.enc")?.let { e ->
                    zip.getInputStream(e).use { it.readBytes() }
                } ?: return null
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(body), Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            null // 口令错误（GCM tag 校验失败）或文件损坏
        }
    }

    /** 选择当前设备可用的 KDF */
    private fun deriveKey(password: String, salt: ByteArray, algo: String? = null, iter: Int = ITERATIONS): Pair<String, SecretKeySpec> {
        val use = algo ?: if (android.os.Build.VERSION.SDK_INT >= 26) PBKDF2_SHA256 else PBKDF2_SHA1
        val spec = PBEKeySpec(password.toCharArray(), salt, iter, KEY_BITS)
        val key = SecretKeyFactory.getInstance(use).generateSecret(spec).encoded
        return use to SecretKeySpec(key, "AES")
    }

    private fun b64(b: ByteArray): String = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
    private fun unb64(s: String): ByteArray = android.util.Base64.decode(s, android.util.Base64.NO_WRAP)
}
