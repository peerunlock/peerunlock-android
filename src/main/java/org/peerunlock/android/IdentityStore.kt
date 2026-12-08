package org.peerunlock.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import uniffi.peerunlock_mobile.generatePrivateKey
import uniffi.peerunlock_mobile.publicId

internal class InaccessibleSeed : Exception()

internal class IdentityStore(
    context: Context,
    private val alias: String = "peerunlock.installation.v1",
) {
    private val file = File(context.noBackupFilesDir, alias).toPath()
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    // Only a genuinely absent pair is eligible for explicit first-use creation.
    private fun present(keys: KeyStore): Boolean {
        val hasFile = try {
            Files.readAttributes(file, BasicFileAttributes::class.java)
            true
        } catch (_: NoSuchFileException) {
            false
        }
        check(keys.containsAlias(alias) == hasFile) { "Incomplete installation identity" }
        return hasFile
    }

    fun publicIdentity(): String? = synchronized(lock) {
        if (!present(keys())) return@synchronized null
        val seed = readSeed()
        try {
            withDirectSeed { buffer ->
                buffer.put(seed).flip()
                publicId(buffer)
            }
        } finally {
            seed.fill(0)
        }
    }

    fun create(): String = synchronized(lock) {
        check(!present(keys()))
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        withDirectSeed { buffer ->
            generatePrivateKey(buffer)
            val id = publicId(buffer)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
            check(cipher.iv.size == 12)
            val envelope = ByteBuffer.allocate(60).put(cipher.iv)
            cipher.doFinal(buffer, envelope)
            check(envelope.position() == 60)
            envelope.flip()
            // A partial first write or orphan key remains detectable on the next load.
            FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
                while (envelope.hasRemaining()) it.write(envelope)
                it.force(true)
            }
            id
        }
    }

    // The caller owns and clears these 32 bytes after opening its native session.
    fun readSeed(): ByteArray = synchronized(lock) {
        val key = keys().getKey(alias, null) as? SecretKey ?: error("Missing identity key")
        val envelope = ByteArray(60)
        Files.newInputStream(file).use { input ->
            java.io.DataInputStream(input).readFully(envelope)
            check(input.read() == -1)
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope, 0, 12))
        cipher.doFinal(envelope, 12, 48)
    }

    private inline fun <T> withDirectSeed(block: (ByteBuffer) -> T): T {
        val seed = ByteBuffer.allocateDirect(32)
        try {
            return block(seed)
        } finally {
            seed.clear()
            while (seed.hasRemaining()) seed.put(0)
        }
    }

    private companion object { val lock = Any() }
}
