package com.nuvio.tv.core.bnkhub.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

data class BnkhubSession(
    val email: String,
    val userId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    val username: String? = null,
    val avatarUrl: String? = null
)

/** Persists the BNKHUB Supabase session encrypted by an Android Keystore AES-GCM key. */
@Singleton
class BnkhubAccountStore @Inject constructor(
    @param:ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): BnkhubSession? = runCatching {
        val email = prefs.getString(K_EMAIL, null)?.let(::decrypt) ?: return null
        val userId = prefs.getString(K_UID, null)?.let(::decrypt) ?: return null
        val refreshToken = prefs.getString(K_REFRESH, null)?.let(::decrypt) ?: return null
        val accessToken = prefs.getString(K_ACCESS, null)?.let(::decrypt).orEmpty()
        BnkhubSession(
            email = email,
            userId = userId,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = prefs.getLong(K_EXP, 0L),
            username = prefs.getString(K_USERNAME, null)?.let(::decrypt)?.takeIf { it.isNotBlank() },
            avatarUrl = prefs.getString(K_AVATAR, null)?.let(::decrypt)?.takeIf { it.isNotBlank() }
        )
    }.getOrNull()

    fun save(session: BnkhubSession) {
        runCatching {
            val editor = prefs.edit()
                .putString(K_EMAIL, encrypt(session.email))
                .putString(K_UID, encrypt(session.userId))
                .putString(K_ACCESS, encrypt(session.accessToken))
                .putString(K_REFRESH, encrypt(session.refreshToken))
                .putLong(K_EXP, session.expiresAtMs)
            if (session.username.isNullOrBlank()) editor.remove(K_USERNAME)
            else editor.putString(K_USERNAME, encrypt(session.username))
            if (session.avatarUrl.isNullOrBlank()) editor.remove(K_AVATAR)
            else editor.putString(K_AVATAR, encrypt(session.avatarUrl))
            editor.apply()
        }
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_LEN))
        return String(cipher.doFinal(raw, IV_LEN, raw.size - IV_LEN), Charsets.UTF_8)
    }

    private companion object {
        const val PREFS_NAME = "bnkhub_account"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "bnkhub_account_key"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_LEN = 12
        const val K_EMAIL = "email"
        const val K_UID = "uid"
        const val K_ACCESS = "access_token"
        const val K_REFRESH = "refresh_token"
        const val K_EXP = "exp"
        const val K_USERNAME = "username"
        const val K_AVATAR = "avatar_url"
    }
}
