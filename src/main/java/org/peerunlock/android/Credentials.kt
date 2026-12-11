package org.peerunlock.android

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import uniffi.peerunlock_mobile.UnlockOutcome
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

internal class UnusableCredential : Exception()
internal class IncompleteKeyCleanup : Exception()
internal class IneligibleDiskKey : Exception()
internal data class Envelope(val nonce: ByteArray, val ciphertext: ByteArray)

internal fun credentialAad(server: SavedServer): ByteArray {
    val purpose = "org.peerunlock.android/disk-passphrase/v1".toByteArray()
    val id = server.key.toByteArray()
    val pin = server.pin.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    require(pin.size == 32)
    return ByteBuffer.allocate(purpose.size + 4 + id.size + pin.size)
        .put(purpose).putInt(id.size).put(id).put(pin).array()
}

internal fun biometricAvailable(context: Context): Boolean = runCatching {
    context.getSystemService(KeyguardManager::class.java).isDeviceSecure &&
        context.getSystemService(BiometricManager::class.java)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
}.getOrDefault(false)

internal interface CredentialRecords {
    fun credentialStates(): Map<String, Boolean>
    fun verification(id: String): Boolean?
    fun insertCredential(server: SavedServer, envelope: Envelope)
    fun deleteCredential(id: String)
    fun verifyCredential(id: String)
}

internal interface CredentialKeys {
    fun remove(id: String)
    fun sweep(live: Set<String>)
    fun generate(id: String): Cipher
}

internal class Credentials(private val db: CredentialRecords, private val keys: CredentialKeys) {
    fun cleanup() = keys.sweep(db.credentialStates().keys)

    private fun removeKey(id: String) {
        try {
            keys.remove(id)
        } catch (_: Exception) {
            throw IncompleteKeyCleanup()
        }
    }

    fun forget(id: String) {
        db.deleteCredential(id)
        removeKey(id)
    }

    // The caller holds the operation lock across authorization, commit and any cleanup.
    suspend fun save(server: SavedServer, replace: Boolean, encrypt: suspend (Cipher) -> Envelope) {
        val id = server.key
        if (replace) forget(id)
        check(db.verification(id) == null)
        removeKey(id)
        try {
            db.insertCredential(server, encrypt(keys.generate(id)))
        } catch (failure: Exception) {
            // An INSERT can fail to acknowledge a successful commit. Only retire a proven orphan.
            if (db.verification(id) == null) removeKey(id)
            throw failure
        }
    }

    fun applyOutcome(server: SavedServer, outcome: UnlockOutcome?) {
        when (outcome) {
            UnlockOutcome.OBSERVED_UNLOCKED -> db.verifyCredential(server.key)
            UnlockOutcome.NEW_REQUEST -> forget(server.key)
            else -> Unit
        }
    }
}

internal class DiskKeys(private val prefix: String = "org.peerunlock.android.disk-passphrase.") : CredentialKeys {
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun sweep(live: Set<String>) {
        val store = keys()
        for (alias in store.aliases().toList()) {
            if (alias.startsWith(prefix) && alias.removePrefix(prefix) !in live) store.deleteEntry(alias)
        }
    }

    override fun remove(id: String) {
        keys().deleteEntry(prefix + id)
    }

    override fun generate(id: String): Cipher {
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(prefix + id, PURPOSES)
            .setKeySize(256).setBlockModes("GCM").setEncryptionPaddings("NoPadding")
            .setRandomizedEncryptionRequired(true).setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            .setInvalidatedByBiometricEnrollment(true).build())
        return cipher(generator.generateKey(), null)
    }

    fun prepareUnlock(id: String, envelope: Envelope): Cipher {
        if (envelope.nonce.size != 12 || envelope.ciphertext.size !in 17..271) throw UnusableCredential()
        val store = keys()
        val alias = prefix + id
        val key = store.getKey(alias, null) as SecretKey?
        if (key == null) {
            // Android 11 can return null on a service error. A populated alias snapshot
            // can establish absence. An empty/failed legacy read remains inconclusive.
            if (Build.VERSION.SDK_INT <= 30) {
                val aliases = store.aliases().toList()
                check(aliases.isNotEmpty() && alias !in aliases)
            }
            throw UnusableCredential()
        }
        return cipher(key, envelope.nonce)
    }

    @Suppress("DEPRECATION")
    private fun cipher(key: SecretKey, nonce: ByteArray?): Cipher {
        val info = SecretKeyFactory.getInstance("AES", "AndroidKeyStore")
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        val hardware = if (Build.VERSION.SDK_INT >= 31) {
            info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } else info.isInsideSecureHardware
        val admitted = key.format == null && hardware && info.isUserAuthenticationRequirementEnforcedBySecureHardware &&
            info.isUserAuthenticationRequired && info.userAuthenticationType == KeyProperties.AUTH_BIOMETRIC_STRONG &&
            !info.isUserAuthenticationValidWhileOnBody && info.userAuthenticationValidityDurationSeconds in -1..0 && info.isInvalidatedByBiometricEnrollment &&
            info.origin == KeyProperties.ORIGIN_GENERATED && info.keySize == 256 && info.purposes == PURPOSES &&
            info.blockModes.contentEquals(arrayOf("GCM")) && info.encryptionPaddings.contentEquals(arrayOf("NoPadding"))
        if (!admitted) throw IneligibleDiskKey()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (nonce == null) init(Cipher.ENCRYPT_MODE, key)
            else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
        }
    }

    companion object {
        private const val PURPOSES = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
    }
}
