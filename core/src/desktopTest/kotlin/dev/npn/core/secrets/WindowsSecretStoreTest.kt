package dev.npn.core.secrets

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import java.util.UUID
import kotlin.test.Test

/**
 * Round trip through the real Windows Credential Manager. Runs on Windows only (the Windows CI job
 * runs these tests); elsewhere the store reports itself unavailable and the test is skipped.
 */
class WindowsSecretStoreTest {
    @Test
    fun storedPasswordLoadsBackAndClears() =
        runTest {
            val store = WindowsSecretStore(SecretKind.AI_API_KEY)
            assumeTrue("not Windows", store.available)
            val key = "npn-test-${UUID.randomUUID()}"
            store.store(key, "s3cret-ü") shouldBe SecretResult.Success(Unit)
            try {
                store.load(key) shouldBe SecretResult.Success("s3cret-ü")
                // Saving again replaces the password rather than adding a second credential.
                store.store(key, "other") shouldBe SecretResult.Success(Unit)
                store.load(key) shouldBe SecretResult.Success("other")
            } finally {
                store.clear(key)
            }
            store.load(key) shouldBe SecretResult.Success(null)
            // Clearing what is not there is what clearing asked for.
            store.clear(key) shouldBe SecretResult.Success(Unit)
        }

    @Test
    fun elsewhereTheStoreIsUnavailableAndRefusesTyped() =
        runTest {
            val store = WindowsSecretStore(SecretKind.AI_API_KEY)
            assumeTrue("on Windows", !store.available)
            store.load("any") shouldBe SecretResult.Failed(SecretFailure.UNAVAILABLE)
        }
}
