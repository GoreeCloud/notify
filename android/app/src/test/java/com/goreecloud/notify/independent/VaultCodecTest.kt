package com.goreecloud.notify.independent

import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
class VaultCodecTest {
    private val key = SecretKeySpec(ByteArray(32) { 7 },"AES")
    private val profile = SavedConnection("https://example.org","family, alerts","a".repeat(64))
    @Test fun authenticatedRoundTrip() {
        val raw = VaultCodec.encrypt(profile,key)
        val other = VaultCodec.encrypt(profile,key)
        assertFalse(raw.contentEquals(other))
        assertFalse(String(raw,Charsets.ISO_8859_1).contains(profile.token))
        val restored = VaultCodec.decrypt(raw,key)
        assertEquals(profile.origin,restored.origin)
        assertEquals(profile.topics,restored.topics)
        assertEquals(profile.token,restored.token)
    }
    @Test fun invalidCiphertextAndKeyRejected() {
        val raw = VaultCodec.encrypt(profile,key)
        val altered = raw.copyOf().apply { this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte() }
        assertTrue(runCatching { VaultCodec.decrypt(altered,key) }.isFailure)
        assertTrue(runCatching { VaultCodec.decrypt(raw,SecretKeySpec(ByteArray(32) { 9 },"AES")) }.isFailure)
        assertTrue(runCatching { VaultCodec.decrypt(raw.copyOf(10),key) }.isFailure)
    }
    @Test fun unsafeProfilesRejected() {
        assertTrue(runCatching { SavedConnection("http://example.org","family",profile.token) }.isFailure)
        assertTrue(runCatching { SavedConnection(profile.origin,"../unsafe",profile.token) }.isFailure)
        assertTrue(runCatching { SavedConnection(profile.origin,"family","bad") }.isFailure)
    }
}
