package app.rclonemgr

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * PINs of locked remotes, kept so that scheduled backups can open a remote without anyone present. A PIN is stored
 * the moment it was accepted by the server; it is encrypted (AES-GCM) with a key that lives in the Android Keystore
 * and cannot be taken out of the device. The key needs no screen unlock, because backups run while the phone is locked.
 * Nothing here is part of Android's app backup (allowBackup is off).
 */
object PinVault {
    private const val ALIAS = "rcm_pin_vault"
    private const val PREFS = "pin_vault"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun id(server: String, remote: String) = server.trim().trimEnd('/') + "\n" + remote

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun save(ctx: Context, server: String, remote: String, pin: String) {
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val ct = c.doFinal(pin.toByteArray(Charsets.UTF_8))
            val v = Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs(ctx).edit().putString(id(server, remote), v).apply()
        } catch (e: Exception) {
            ClientLog.w("PinVault", "Cannot store the PIN: ${e.javaClass.simpleName}")   // never the PIN itself
        }
    }

    /** The saved PIN, or null when there is none (or it can no longer be decrypted, in which case it is dropped). */
    fun get(ctx: Context, server: String, remote: String): String? {
        val v = prefs(ctx).getString(id(server, remote), null) ?: return null
        return try {
            val (iv, ct) = v.split(':').map { Base64.decode(it, Base64.NO_WRAP) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(c.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            ClientLog.w("PinVault", "A saved PIN cannot be read any more and was removed: ${e.javaClass.simpleName}")
            forget(ctx, server, remote)
            null
        }
    }

    fun forget(ctx: Context, server: String, remote: String) {
        prefs(ctx).edit().remove(id(server, remote)).apply()
    }

    fun forgetAll(ctx: Context) {
        prefs(ctx).edit().clear().apply()
    }

    fun count(ctx: Context): Int = prefs(ctx).all.size
}
