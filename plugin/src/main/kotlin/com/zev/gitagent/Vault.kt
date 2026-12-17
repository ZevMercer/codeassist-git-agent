package com.zev.gitagent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Executed inside CodeAssist, under its UID. No project paths, logs, or plaintext preferences. */
internal class Vault(context: Context) {
    private val alias = "dev.zev.codeassist.git.pat.v1"
    private val prefs = context.applicationContext.getSharedPreferences(alias, Context.MODE_PRIVATE)
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(): SecretKey? = store.getKey(alias, null) as? SecretKey
    private fun generate(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }
    fun save(chars: CharArray) {
        val plain = ByteArray(chars.size)
        try {
            require(chars.isNotEmpty() && chars.all { it.code in 33..126 })
            for (i in chars.indices) plain[i] = chars[i].code.toByte()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key() ?: generate())
            val sealed = cipher.doFinal(plain)
            check(prefs.edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putString("sealed", Base64.encodeToString(sealed, Base64.NO_WRAP)).commit())
        } finally { plain.fill(0); chars.fill('\u0000') }
    }
    fun read(): CharArray {
        val sealed = prefs.getString("sealed", null) ?: return charArrayOf()
        val iv = Base64.decode(checkNotNull(prefs.getString("iv", null)), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(Base64.decode(sealed, Base64.NO_WRAP))
        try { return CharArray(plain.size) { plain[it].toInt().toChar() } }
        finally { plain.fill(0) }
    }
    fun clear() {
        check(prefs.edit().clear().commit())
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }
}
