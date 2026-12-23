package dev.npn.core.secrets

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The secret store over the device's own Android Keystore. */
class KeystoreSecretStoreDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir by lazy { File(context.noBackupFilesDir, "secrets-test") }

    private fun store() = KeystoreSecretStore(SecretKind.AI_API_KEY, dir)

    @After
    fun teardown() {
        dir.deleteRecursively()
    }

    @Test
    fun aSecretStoredUnderTheKeystoreKeyLoadsBack() =
        runBlocking {
            assertEquals(SecretResult.Success(Unit), store().store("a", "s3cret-ü"))
            assertEquals(SecretResult.Success("s3cret-ü"), store().load("a"))
            assertEquals(SecretResult.Success(Unit), store().clear("a"))
            assertEquals(SecretResult.Success(null), store().load("a"))
        }
}
