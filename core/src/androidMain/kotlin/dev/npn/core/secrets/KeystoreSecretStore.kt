package dev.npn.core.secrets

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets on Android: each in a file of its own in the app's no-backup directory, encrypted with
 * AES-GCM under a key of the Android Keystore, which never leaves it. The file is bound to its kind
 * and account, so one put in another's place does not decrypt.
 *
 * A file without its key (copied to another phone, a Keystore the system reset) is a
 * [SecretFailure.UNAVAILABLE], as a locked keyring is on the desktop.
 */
internal class KeystoreSecretStore(
    private val kind: SecretKind,
    private val dir: File,
    /** The key, made on first use; a test hands one of its own, since a host JVM has no Keystore. */
    private val key: () -> SecretKey = { keystoreKey() },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SecretStore {
    override val available: Boolean = true

    override suspend fun store(
        account: String,
        secret: String,
    ): SecretResult<Unit> =
        attempt(SecretFailure.STORE_FAILED) {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
            cipher.updateAAD(boundTo(account))
            val encrypted = cipher.doFinal(secret.encodeToByteArray())
            dir.mkdirs()
            val tmp = File.createTempFile("secret", null, dir)
            try {
                // On the device before anyone removes another copy of the secret: reading it back
                // proves nothing, as that reads the cache.
                FileOutputStream(tmp).use {
                    it.write(byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + encrypted)
                    it.fd.sync()
                }
                Files.move(
                    tmp.toPath(),
                    file(account).toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                // The name of the file, and of its directory, which may be new too.
                for (named in listOfNotNull(dir, dir.parentFile)) {
                    FileChannel.open(named.toPath(), StandardOpenOption.READ).use { it.force(true) }
                }
            } finally {
                tmp.delete()
            }
        }

    override suspend fun load(account: String): SecretResult<String?> =
        attempt(SecretFailure.UNAVAILABLE) {
            file(account).takeIf { it.isFile }?.readBytes()?.let { bytes ->
                val ivEnd = 1 + bytes[0]
                val iv = GCMParameterSpec(TAG_BITS, bytes, 1, bytes[0].toInt())
                val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), iv) }
                cipher.updateAAD(boundTo(account))
                cipher.doFinal(bytes, ivEnd, bytes.size - ivEnd).decodeToString()
            }
        }

    override suspend fun clear(account: String): SecretResult<Unit> =
        attempt(SecretFailure.STORE_FAILED) { Files.deleteIfExists(file(account).toPath()) }

    private suspend fun <T> attempt(
        failure: SecretFailure,
        block: () -> T,
    ): SecretResult<T> =
        withContext(io) {
            runCatchingCancellable { block() }.fold({ SecretResult.Success(it) }, { SecretResult.Failed(failure) })
        }

    private fun boundTo(account: String): ByteArray = "${kind.schema}:$account".encodeToByteArray()

    private fun file(account: String) = File(dir, sha256Bytes(boundTo(account)))

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val KEYSTORE = "AndroidKeyStore"

        /** The Keystore entry; another name is another key, which decrypts nothing stored before. */
        private const val KEY_ALIAS = "dev.npn.secrets"

        private fun keystoreKey(): SecretKey {
            val keystore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (keystore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val spec =
                KeyGenParameterSpec
                    .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
                init(spec)
                generateKey()
            }
        }
    }
}

/** This app's secret storage on Android for [kind]. */
fun androidSecretStore(
    context: Context,
    kind: SecretKind,
): SecretStore = KeystoreSecretStore(kind, File(context.noBackupFilesDir, "secrets"))
