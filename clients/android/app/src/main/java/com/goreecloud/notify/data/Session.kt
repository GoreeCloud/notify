package com.goreecloud.notify.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.goreecloud.notify.net.ServerAddress
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Which server this phone uses, who it is there, and how the person signed in. */
class Session(context: Context, private val allowLocalHttp: Boolean, name: String = "session") {
    private val prefs: SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val secret = KeystoreBox("notify-$name")

    val server: ServerAddress? get() = prefs.getString("server", null)?.let { ServerAddress.parse(it, allowLocalHttp) }

    /** A random ID made on this phone. Removing the device on the server retires it for good. */
    val device: UUID? get() = prefs.getString("device", null)?.let(UUID::fromString)
    val deviceName: String get() = prefs.getString("deviceName", null).orEmpty()
    val registered: Boolean get() = prefs.getBoolean("registered", false)
    val paused: Boolean get() = prefs.getBoolean("paused", false)
    val token: String? get() = prefs.getString("token", null)?.let(secret::open)
    val active: Boolean get() = server != null && device != null

    // Written at once: the receiver reads these values in the next moment.
    @SuppressLint("ApplySharedPref")
    fun begin(server: ServerAddress, deviceName: String, token: String) {
        prefs.edit().clear().putString("server", server.url).putString("device", UUID.randomUUID().toString())
            .putString("deviceName", deviceName).putString("token", secret.seal(token)).commit()
    }

    fun setRegistered() = prefs.edit().putBoolean("registered", true).apply()
    fun setPaused(paused: Boolean) = prefs.edit().putBoolean("paused", paused).apply()
    fun setDeviceName(name: String) = prefs.edit().putString("deviceName", name).apply()

    // Written at once: a sign-out must survive the app being stopped right after it.
    @SuppressLint("ApplySharedPref")
    fun end() {
        prefs.edit().clear().commit()
        secret.forget()
    }
}

/** Encrypts with a key that Android's keystore holds and never releases. */
private class KeystoreBox(private val alias: String) {
    fun seal(text: String): String {
        val cipher = Cipher.getInstance(MODE).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.doFinal(text.toByteArray())
        return listOf(cipher.iv, sealed).joinToString(".") { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    /** Null when the key is gone, which means that the person has to sign in again. */
    fun open(text: String): String? = try {
        val (iv, sealed) = text.split('.').map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(MODE).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        String(cipher.doFinal(sealed))
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun forget() = store().deleteEntry(alias)

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(): SecretKey = store().getKey(alias, null) as SecretKey?
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
            )
            generateKey()
        }

    private companion object {
        const val MODE = "AES/GCM/NoPadding"
    }
}
