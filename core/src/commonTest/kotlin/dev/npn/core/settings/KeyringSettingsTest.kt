package dev.npn.core.settings

import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.UnattendedAiPolicy
import dev.npn.core.secrets.SecretFailure
import dev.npn.core.secrets.SecretStoreException
import dev.npn.core.testing.FakeSecretStore
import dev.npn.core.util.NpnLog
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** The AI key in the system's secret storage, over settings and storage that outlive a restart. */
class KeyringSettingsTest {
    private val file = StoredSettings()
    private val keyring = FakeSecretStore()

    /** The settings as a start of the app builds them. */
    private fun started(movesStoredKey: Boolean = true) = KeyringSettings(file, keyring, NpnLog.None, movesStoredKey)

    private fun oldBuildStored(key: String) {
        file.state.value = file.state.value.copy(aiApiKey = key)
    }

    @Test
    fun aKeyIsSavedToTheKeyringOnlyAndReadBackAtTheNextStart() =
        runTest {
            started().edit { it.copy(aiApiKey = "sk-1", aiModel = "m") }

            file.state.value.aiApiKey shouldBe ""
            file.state.value.aiModel shouldBe "m"
            keyring.secrets shouldBe mapOf("inst/OPENAI" to "sk-1")
            val next = started()
            next.settings.value.aiApiKey shouldBe ""
            next.settings.value
                .toAiConfig()
                .apiKeyUnread shouldBe true
            next.withApiKey().aiApiKey shouldBe "sk-1"
            next.settings.value
                .toAiConfig()
                .apiKeyUnread shouldBe false
        }

    @Test
    fun aKeyAnOlderBuildStoredMovesToTheKeyring() =
        runTest {
            oldBuildStored("sk-old")
            val settings = started()
            // In use from the start, whatever the move comes to.
            settings.settings.value.aiApiKey shouldBe "sk-old"

            settings.withApiKey().aiApiKey shouldBe "sk-old"

            file.state.value.aiApiKey shouldBe ""
            keyring.secrets.values.toList() shouldBe listOf("sk-old")
            started().withApiKey().aiApiKey shouldBe "sk-old"
        }

    @Test
    fun anOlderBuildsKeyStaysWhereItIsUntilTheKeyringGivesItBack() =
        runTest {
            oldBuildStored("sk-old")
            keyring.failure = SecretFailure.UNAVAILABLE

            started().withApiKey().aiApiKey shouldBe "sk-old"
            started().edit { it.copy(aiModel = "m") }

            file.state.value.aiApiKey shouldBe "sk-old"
            file.state.value.aiModel shouldBe "m"

            // Storage that takes a key and gives nothing back has not saved it.
            keyring.failure = null
            keyring.beforeEach = { keyring.secrets.clear() }
            started().withApiKey().aiApiKey shouldBe "sk-old"
            file.state.value.aiApiKey shouldBe "sk-old"
        }

    @Test
    fun aMoveWhoseSettingsWriteFailsLosesNothingAndIsDoneAtTheNextStart() =
        runTest {
            oldBuildStored("sk-old")
            file.failing = true
            started().withApiKey().aiApiKey shouldBe "sk-old"
            file.state.value.aiApiKey shouldBe "sk-old"

            file.failing = false
            started().withApiKey().aiApiKey shouldBe "sk-old"
            file.state.value.aiApiKey shouldBe ""
        }

    @Test
    fun aKeyTheKeyringRefusesIsNotSavedAnywhere() =
        runTest {
            keyring.failure = SecretFailure.UNAVAILABLE
            val settings = started()

            assertFailsWith<SecretStoreException> { settings.edit { it.copy(aiApiKey = "sk-1") } }.reason shouldBe
                SecretFailure.UNAVAILABLE

            settings.settings.value.aiApiKey shouldBe ""
            file.state.value.aiApiKey shouldBe ""
        }

    @Test
    fun aKeyTheKeyringWithholdsKeepsTheEndpointConfiguredButNotUsable() =
        runTest {
            started().edit { it.copy(aiEnabled = true, aiApiKey = "sk-1", aiModel = "m") }
            keyring.failure = SecretFailure.UNAVAILABLE
            val settings = started()

            val config = settings.withApiKey().toAiConfig()

            config.configured shouldBe true
            config.usable shouldBe false
            settings.settings.value.aiApiKeyUnreadable shouldBe true
            // Another setting saved meanwhile does not cost the stored key.
            settings.edit { it.copy(aiModel = "other") }
            settings.settings.value.aiApiKeyUnreadable shouldBe true
            keyring.failure = null
            started().withApiKey().aiApiKey shouldBe "sk-1"
        }

    /** The user did as the warning says, so it goes. */
    @Test
    fun aKeyEnteredAgainIsNoLongerUnreadable() =
        runTest {
            started().edit { it.copy(aiApiKey = "sk-1") }
            keyring.failure = SecretFailure.UNAVAILABLE
            val settings = started()
            settings.withApiKey().aiApiKeyUnreadable shouldBe true

            keyring.failure = null
            settings.edit { it.copy(aiApiKey = "sk-2") }

            settings.settings.value.aiApiKey shouldBe "sk-2"
            settings.settings.value.aiApiKeyUnreadable shouldBe false
        }

    @Test
    fun anotherProviderHasNoUnreadableKey() =
        runTest {
            started().edit { it.copy(aiApiKey = "sk-openai") }
            keyring.failure = SecretFailure.UNAVAILABLE
            val settings = started()
            settings.withApiKey()

            settings.edit { it.copy(aiProvider = AiProvider.MISTRAL, aiApiKey = "") }

            settings.settings.value.aiApiKeyUnreadable shouldBe false
        }

    @Test
    fun anotherProviderNeverGetsThePreviousOnesKey() =
        runTest {
            started().edit { it.copy(aiApiKey = "sk-openai") }
            // Neither when the key could not be read, nor when it could not be removed.
            keyring.failure = SecretFailure.UNAVAILABLE
            val settings = started()
            settings.withApiKey()

            settings.edit { it.copy(aiProvider = AiProvider.MISTRAL, aiApiKey = "") }

            keyring.failure = null
            started().withApiKey().aiApiKey shouldBe ""
        }

    @Test
    fun clearingTheKeyRemovesItFromTheKeyring() =
        runTest {
            val settings = started()
            settings.edit { it.copy(aiApiKey = "sk-1") }

            settings.edit { it.copy(aiApiKey = "") }

            keyring.secrets shouldBe emptyMap()
            file.state.value.aiApiKeyInKeyring shouldBe false
        }

    /** A server that needs no key is usable again without the keyring ever coming back. */
    @Test
    fun aKeyThatCannotBeReadCanBeGivenUp() =
        runTest {
            started().edit {
                it.copy(
                    aiEnabled = true,
                    aiProvider = AiProvider.CUSTOM,
                    aiBaseUrl = "http://localhost:1",
                    aiApiKey = "sk-1",
                    aiModel = "m",
                )
            }
            keyring.failure = SecretFailure.UNAVAILABLE
            val settings = started()
            settings.withApiKey().toAiConfig().usable shouldBe false

            settings.edit { it.withoutAiKey() }

            settings.settings.value
                .toAiConfig()
                .usable shouldBe true
            settings.settings.value.aiApiKeyUnreadable shouldBe false
            file.state.value.aiApiKeyInKeyring shouldBe false
        }

    /** 0.2.1 can switch to a provider without a key and leaves the keyring's flag as it was. */
    @Test
    fun aProviderWithoutAKeyWaitsForNone() {
        SettingsSnapshot(installationId = "inst", aiProvider = AiProvider.OLLAMA, aiApiKeyInKeyring = true)
            .toAiConfig()
            .apiKeyUnread shouldBe false
    }

    @Test
    fun aDeviceWithoutAKeyNeverAsksTheKeyring() =
        runTest {
            val settings = started()
            settings.withApiKey()
            settings.edit { it.copy(aiProvider = AiProvider.OLLAMA, aiModel = "m") }

            keyring.loads.shouldBeEmpty()
        }

    /** The app in the background uses what is there and changes nothing. */
    @Test
    fun theBackgroundAppReadsAKeyWithoutMovingIt() =
        runTest {
            oldBuildStored("sk-old")

            started(movesStoredKey = false).withApiKey().aiApiKey shouldBe "sk-old"

            file.state.value.aiApiKey shouldBe "sk-old"
            keyring.secrets shouldBe emptyMap()
        }

    @Test
    fun aKeyringThatWaitsForTheUserHoldsUpNoOtherSetting() =
        runTest {
            started().edit { it.copy(aiApiKey = "sk-1") }
            val unlocked = CompletableDeferred<Unit>()
            keyring.beforeEach = { unlocked.await() }
            val settings = started()
            val reading = launch { settings.withApiKey() }
            runCurrent()

            settings.edit { it.copy(aiModel = "m") }
            settings.settings.value.aiModel shouldBe "m"

            unlocked.complete(Unit)
            reading.join()
            settings.settings.value.run { aiApiKey to aiModel } shouldBe ("sk-1" to "m")
        }

    /** The local OCR engine is chosen on these answers, so they may not wait for a locked keyring. */
    @Test
    fun automaticAiThatIsOffOrHeldNeverAsksTheKeyring() =
        runTest {
            started().edit { it.copy(aiEnabled = true, aiApiKey = "sk-1", aiModel = "m", aiAutoOnOcr = true) }
            keyring.loads.clear()
            val session = SessionSettings.from(started(), systemLanguage = { "en" })

            fun policy(held: Boolean) =
                UnattendedAiPolicy(
                    held = held,
                    readConfig = session.aiConfig,
                    readConfigWithoutKey = session.aiConfigWithoutKey,
                )

            policy(held = false).autoOcr() shouldBe false
            policy(held = false).autoEnrich() shouldBe true
            policy(held = true).mayEnrichNow() shouldBe false
            keyring.loads.shouldBeEmpty()
            policy(held = false).mayEnrichNow() shouldBe true
        }

    /**
     * A settings file: what [edit] persisted, over a restart, through the real codec. As the real
     * repositories do, it publishes the edited settings with what is never persisted.
     */
    private class StoredSettings : SettingsRepository {
        val state = MutableStateFlow(SettingsSnapshot(installationId = "inst"))
        var failing = false

        override val settings: StateFlow<SettingsSnapshot> = state

        override suspend fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) {
            check(!failing) { "No space left on device" }
            val written = mutableMapOf<String, String>()
            val next = transform(state.value)
            SettingsCodec.store(MapWriter(written), next)
            state.value =
                SettingsCodec
                    .load(MapReader(written), state.value.installationId)
                    .copy(aiApiKeyUnreadable = next.aiApiKeyUnreadable)
        }
    }

    private class MapReader(
        private val values: Map<String, String>,
    ) : SettingsCodec.Reader {
        override fun string(key: String): String? = values[key]

        override fun int(key: String): Int? = values[key]?.toInt()

        override fun boolean(key: String): Boolean? = values[key]?.toBooleanStrict()
    }

    private class MapWriter(
        private val values: MutableMap<String, String>,
    ) : SettingsCodec.Writer {
        override fun putString(
            key: String,
            value: String,
        ) = values.set(key, value)

        override fun putInt(
            key: String,
            value: Int,
        ) = values.set(key, value.toString())

        override fun putBoolean(
            key: String,
            value: Boolean,
        ) = values.set(key, value.toString())

        override fun remove(key: String) {
            values.remove(key)
        }
    }
}
