package com.goreecloud.notify.independent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.*
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Do not use a data class: its generated toString would disclose the token.
internal class SavedConnection(val origin: String, val topics: String, val token: String) {
    init {
        require(origin.length <= 512 && topics.length <= 260 && Protocol.validToken(token))
        Protocol.parseTopics(topics).forEach { Protocol.endpoint(origin,it) }
    }
}

internal object VaultCodec {
    private val header = "GC-NOTIFY-CONNECTION-1".toByteArray(Charsets.US_ASCII)
    const val maxSize = 4096
    fun encrypt(profile: SavedConnection, key: SecretKey): ByteArray {
        val plain = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { it.writeUTF(profile.origin); it.writeUTF(profile.topics); it.writeUTF(profile.token) }
        }.toByteArray()
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key)
            require(cipher.iv.size == 12)
            cipher.updateAAD(header)
            return (header + cipher.iv + cipher.doFinal(plain)).also { require(it.size <= maxSize) }
        } finally { plain.fill(0) }
    }
    fun decrypt(raw: ByteArray,key: SecretKey): SavedConnection {
        require(raw.size in (header.size + 12 + 16)..maxSize && raw.copyOfRange(0,header.size).contentEquals(header))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,raw.copyOfRange(header.size,header.size+12)))
        cipher.updateAAD(header)
        val plain = cipher.doFinal(raw,header.size+12,raw.size-header.size-12)
        try {
            return DataInputStream(ByteArrayInputStream(plain)).use {
                val result = SavedConnection(it.readUTF(),it.readUTF(),it.readUTF())
                require(it.read() == -1)
                result
            }
        } finally { plain.fill(0) }
    }
}

internal class ConnectionVault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir,"notify-connection.v1"))
    private val alias = "goreecloud.notify.connection.v1"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(create: Boolean): SecretKey {
        val ks = store()
        (ks.getKey(alias,null) as? SecretKey)?.let { return it }
        require(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }
    @Synchronized fun save(profile: SavedConnection) {
        val encrypted = VaultCodec.encrypt(profile,key(true))
        val out = file.startWrite()
        try { out.write(encrypted); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
    }
    @Synchronized fun load(): SavedConnection {
        val raw = file.openRead().use { input ->
            val bytes = ByteArray(VaultCodec.maxSize + 1)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes,size,bytes.size-size)
                if (count < 0) break
                size += count
            }
            require(size <= VaultCodec.maxSize)
            bytes.copyOf(size)
        }
        return VaultCodec.decrypt(raw,key(false))
    }
    @Synchronized fun forget() {
        // Destroy the key first; ciphertext is then inaccessible.
        store().deleteEntry(alias)
        file.delete()
        check(!file.baseFile.exists())
    }
}
