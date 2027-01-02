package com.aicode.feature.yucapture.domain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec

interface YuCaptureConfigStore {
    fun current(): YuCaptureConfig
    fun save(config: YuCaptureConfig)
}

/** 本机 MCP 地址与 token 配置。token 使用 Android Keystore AES-GCM 加密后落盘。 */
class YuCaptureSettingsRepository(context: Context) : YuCaptureConfigStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secretStore = YuCaptureSecretStore(prefs)

    override fun current(): YuCaptureConfig {
        val url = prefs.getString(KEY_BASE_URL, YUCAPTURE_DEFAULT_BASE_URL)
            ?.trim()?.takeIf { it.isNotBlank() } ?: YUCAPTURE_DEFAULT_BASE_URL
        return YuCaptureConfig(
            baseUrl = normalizeUrl(url),
            token = secretStore.load().orEmpty(),
            lanConfirmed = prefs.getBoolean(KEY_LAN_CONFIRMED, false)
        )
    }

    override fun save(config: YuCaptureConfig) {
        val normalized = config.copy(baseUrl = normalizeUrl(config.baseUrl))
        prefs.edit()
            .putString(KEY_BASE_URL, normalized.baseUrl)
            .putBoolean(KEY_LAN_CONFIRMED, normalized.lanConfirmed)
            .apply()
        secretStore.save(normalized.token)
    }

    fun lastQuery(): YuCaptureQuery = YuCaptureQuery(
        keyword = prefs.getString(KEY_Q, "").orEmpty(),
        method = prefs.getString(KEY_METHOD, "").orEmpty(),
        host = prefs.getString(KEY_HOST, "").orEmpty(),
        status = prefs.getInt(KEY_STATUS, -1).takeIf { it >= 0 },
        limit = prefs.getInt(KEY_LIMIT, 20).coerceIn(1, 50)
    )

    fun saveLastQuery(query: YuCaptureQuery) {
        prefs.edit()
            .putString(KEY_Q, query.keyword.trim())
            .putString(KEY_METHOD, query.method.trim().uppercase())
            .putString(KEY_HOST, query.host.trim())
            .putInt(KEY_STATUS, query.status ?: -1)
            .putInt(KEY_LIMIT, query.limit.coerceIn(1, 50))
            .apply()
    }

    private fun normalizeUrl(value: String): String {
        var url = value.trim().ifBlank { YUCAPTURE_DEFAULT_BASE_URL }
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
        return url.trimEnd('/')
    }

    private class YuCaptureSecretStore(private val prefs: android.content.SharedPreferences) {
        private val keyStore: KeyStore? by lazy {
            runCatching {
                KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            }.getOrNull()
        }

        fun save(token: String) {
            if (token.isBlank()) {
                prefs.edit().remove(KEY_TOKEN_ENCRYPTED).apply()
                return
            }
            val store = keyStore ?: throw IllegalStateException("AndroidKeyStore 不可用，无法加密保存 token")
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(store))
            val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(cipher.iv.size + encrypted.size)
            System.arraycopy(cipher.iv, 0, combined, 0, cipher.iv.size)
            System.arraycopy(encrypted, 0, combined, cipher.iv.size, encrypted.size)
            prefs.edit().putString(
                KEY_TOKEN_ENCRYPTED,
                Base64.encodeToString(combined, Base64.NO_WRAP)
            ).apply()
        }

        fun load(): String? = try {
            val store = keyStore ?: return null
            val encoded = prefs.getString(KEY_TOKEN_ENCRYPTED, null) ?: return null
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            val iv = combined.copyOfRange(0, IV_SIZE)
            val encrypted = combined.copyOfRange(IV_SIZE, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(store), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }

        private fun getOrCreateKey(store: KeyStore): SecretKey {
            (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            return generator.generateKey()
        }
    }

    private companion object {
        const val PREFS_NAME = "yucapture_settings"
        const val KEY_BASE_URL = "base_url"
        const val KEY_LAN_CONFIRMED = "lan_confirmed"
        const val KEY_TOKEN_ENCRYPTED = "token_encrypted"
        const val KEY_Q = "query_q"
        const val KEY_METHOD = "query_method"
        const val KEY_HOST = "query_host"
        const val KEY_STATUS = "query_status"
        const val KEY_LIMIT = "query_limit"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "aicode_yucapture_mcp_token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_LENGTH_BITS = 128
    }
}
