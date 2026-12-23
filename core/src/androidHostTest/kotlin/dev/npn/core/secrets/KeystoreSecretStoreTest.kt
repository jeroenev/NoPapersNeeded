package dev.npn.core.secrets

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.AfterTest
import kotlin.test.Test

/** The files and the encryption, under a key made here: only a device has the Android Keystore. */
class KeystoreSecretStoreTest {
    private val dir: File = Files.createTempDirectory("npn-secrets").toFile()
    private val key = newKey()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun store(key: () -> SecretKey = { this.key }) = KeystoreSecretStore(SecretKind.AI_API_KEY, dir, key)

    @Test
    fun aSecretLoadsBackIsReplacedAndClears() =
        runTest {
            store().load("a") shouldBe SecretResult.Success(null)
            store().store("a", "s3cret-ü") shouldBe SecretResult.Success(Unit)
            store().load("a") shouldBe SecretResult.Success("s3cret-ü")
            store().load("b") shouldBe SecretResult.Success(null)
            store().store("a", "other") shouldBe SecretResult.Success(Unit)
            store().load("a") shouldBe SecretResult.Success("other")

            store().clear("a") shouldBe SecretResult.Success(Unit)
            store().load("a") shouldBe SecretResult.Success(null)
            store().clear("a") shouldBe SecretResult.Success(Unit)
        }

    @Test
    fun theSecretAndItsAccountAreNotReadableOnDisk() =
        runTest {
            store().store("account", "s3cret")

            val file = dir.listFiles().orEmpty().single()
            file.name.contains("account") shouldBe false
            file.readBytes().decodeToString().contains("s3cret") shouldBe false
        }

    @Test
    fun aFileOfAnotherKeyOrAccountIsUnavailable() =
        runTest {
            store().store("a", "s3cret")
            val lost = newKey()
            store { lost }.load("a") shouldBe SecretResult.Failed(SecretFailure.UNAVAILABLE)

            val stolen =
                dir
                    .listFiles()
                    .orEmpty()
                    .single()
                    .readBytes()
            store().store("b", "x")
            dir.listFiles().orEmpty().forEach { it.writeBytes(stolen) }
            store().load("b") shouldBe SecretResult.Failed(SecretFailure.UNAVAILABLE)
        }

    @Test
    fun aKeystoreThatFailsIsATypedFailure() =
        runTest {
            store { error("no keystore") }.store("a", "s3cret") shouldBe
                SecretResult.Failed(SecretFailure.STORE_FAILED)
        }
}
