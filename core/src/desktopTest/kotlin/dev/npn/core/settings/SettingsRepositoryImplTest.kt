package dev.npn.core.settings

import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiReasoningLevel
import dev.npn.core.ai.AiTagging
import dev.npn.core.fs.TempDirTest
import dev.npn.core.security.AppLockSettings
import dev.npn.core.security.LockAttempts
import dev.npn.core.security.LockCrypto
import dev.npn.core.security.LockTimeout
import dev.npn.core.util.NpnLog
import dev.npn.core.util.RecordingLog
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertFailsWith

class SettingsRepositoryImplTest : TempDirTest("npn-settings-test") {
    private val file = root.resolve("settings.properties").toFile()

    private fun repository() = SettingsRepositoryImpl(NpnLog.None, file)

    /** The settings as the next start reads them from disk. */
    private suspend fun reloaded() = repository().settings.first()

    @Test
    fun settingsFileIsOwnerOnly() =
        runTest {
            repository().edit { it.copy(aiApiKey = "secret") }

            if (supportsPosixView(file)) {
                Files.getPosixFilePermissions(file.toPath()) shouldBe
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                    )
            }
        }

    @Test
    fun aSettingsFileThatDoesNotReadIsReportedAndTheDefaultsApply() =
        runTest {
            // A malformed \u escape is the one thing Properties.load refuses.
            file.writeText("appLanguage=\\uZZZZ\n")
            val log = RecordingLog()

            SettingsRepositoryImpl(log, file).settings.first().appLanguage shouldBe null

            log.entries.map { it.message } shouldBe
                listOf("Reading the settings in <path> failed; starting from the defaults")
        }

    private fun supportsPosixView(file: java.io.File): Boolean =
        runCatching { Files.getFileStore(file.toPath()).supportsFileAttributeView("posix") }
            .getOrDefault(false)

    @Test
    fun concurrentUpdatesPersistOneCombinedSnapshot() =
        runTest {
            val repository = repository()

            listOf(
                async { repository.edit { it.copy(aiBaseUrl = "https://example.test") } },
                async { repository.edit { it.copy(aiApiKey = "secret") } },
                async { repository.edit { it.copy(aiModel = "model") } },
            ).awaitAll()

            val reloaded = repository()
            val snapshot = reloaded.settings.first()
            snapshot.aiBaseUrl shouldBe "https://example.test"
            snapshot.aiApiKey shouldBe "secret"
            snapshot.aiModel shouldBe "model"
        }

    @Test
    fun aFailedWriteLeavesTheSettingsAsTheyAreOnDisk() =
        runTest {
            // A directory where the file belongs: every write fails.
            Files.createDirectory(file.toPath())
            val repository = repository()
            val before = repository.settings.first()

            assertFailsWith<IOException> { repository.edit { it.copy(aiModel = "model") } }

            repository.settings.first() shouldBe before
        }

    /**
     * A write cut short (a full disk) must not cost the settings already saved: the file keeps them
     * whole until a complete new one takes its place.
     */
    @Test
    fun aWriteCutShortKeepsTheSavedSettings() =
        runTest {
            repository().edit { it.copy(aiModel = "model", aiApiKey = "secret") }
            val saved = reloaded()
            val diskFull =
                SettingsRepositoryImpl(
                    file,
                    NpnLog.None,
                ) { target -> FailingAfter(FileOutputStream(target), bytes = 16) }

            assertFailsWith<IOException> { diskFull.edit { it.copy(aiModel = "other") } }

            reloaded() shouldBe saved
        }

    /** Writes [bytes] bytes through to [out], then fails as a full disk does. */
    private class FailingAfter(
        private val out: OutputStream,
        private var bytes: Int,
    ) : OutputStream() {
        override fun write(b: Int) {
            if (bytes-- <= 0) throw IOException("No space left on device")
            out.write(b)
        }

        override fun close() = out.close()
    }

    @Test
    fun commandLineAccessIsOffUntilSetAndSurvivesARestart() =
        runTest {
            reloaded().cliAccess shouldBe CliAccess.OFF

            repository().edit { it.copy(cliAccess = CliAccess.READ_WRITE) }
            reloaded().cliAccess shouldBe CliAccess.READ_WRITE

            // A value this build does not know (a later build's mode, a hand edit) reads as off.
            file.writeText(file.readText().replace("cliAccess=READ_WRITE", "cliAccess=EVERYTHING"))
            reloaded().cliAccess shouldBe CliAccess.OFF
        }

    @Test
    fun theAppLockPersistsOnlyASaltedHashAndOpensWithItsSecret() =
        runTest {
            val credential =
                LockCrypto.create(
                    "swordfish",
                    iterations = LockCrypto.MIN_ITERATIONS,
                    salt = ByteArray(LockCrypto.SALT_BYTES),
                )
            repository().edit {
                it.copy(
                    appLock =
                        AppLockSettings(
                            enabled = true,
                            timeout = LockTimeout.FIVE_MINUTES,
                            credential = credential,
                        ),
                )
            }

            val settings = reloaded()
            val savedCredential = requireNotNull(settings.appLock.credential) { "the stored hash is missing" }

            settings.appLock.enabled shouldBe true
            settings.appLock.timeout shouldBe LockTimeout.FIVE_MINUTES
            savedCredential shouldBe credential
            LockCrypto.verify("swordfish", savedCredential) shouldBe true
            LockCrypto.verify("swordfish2", savedCredential) shouldBe false
            // The file holds the salt and hash, never the secret itself.
            val stored = file.readText()
            stored.contains("swordfish") shouldBe false
            stored.contains(credential.saltHex) shouldBe true
        }

    @Test
    fun theAppLocksWrongAttemptsAndNumericHintSurviveARestartAndGoWithTheLock() =
        runTest {
            val credential =
                LockCrypto.create(
                    "1234",
                    iterations = LockCrypto.MIN_ITERATIONS,
                    salt = ByteArray(LockCrypto.SALT_BYTES),
                )
            val attempts = LockAttempts(failures = 5, retryAtMillis = 1_234_567_890_123L)
            repository().edit {
                it.copy(
                    appLock = AppLockSettings(enabled = true, credential = credential, numeric = true),
                    appLockAttempts = attempts,
                )
            }

            val reopened = repository()
            reopened.settings.first().appLockAttempts shouldBe attempts
            reopened.settings
                .first()
                .appLock.numeric shouldBe true

            reopened.edit { it.copy(appLock = it.appLock.copy(enabled = false)) }
            val off = reloaded()
            off.appLockAttempts shouldBe LockAttempts()
            off.appLock.numeric shouldBe false
        }

    @Test
    fun aiProviderAndReasoningPersist() =
        runTest {
            val repository = repository()
            repository.edit { it.copy(aiProvider = AiProvider.ANTHROPIC) }
            repository.edit { it.copy(aiReasoningAssistant = AiReasoningLevel.MEDIUM) }
            repository.edit { it.copy(aiReasoningEdit = AiReasoningLevel.NONE) }

            val snapshot = reloaded()
            snapshot.aiProvider shouldBe AiProvider.ANTHROPIC
            snapshot.aiReasoningAssistant shouldBe AiReasoningLevel.MEDIUM
            snapshot.aiReasoningEdit shouldBe AiReasoningLevel.NONE
        }

    @Test
    fun aiOcrEngineToggleDefaultsOffAndPersists() =
        runTest {
            // Default off matters more than persistence here: this switch bills per page, so a
            // settings file that predates it must never load as "on".
            reloaded().aiOcrAuto shouldBe false

            repository().edit { it.copy(aiOcrAuto = true) }
            val snapshot = reloaded()
            snapshot.aiOcrAuto shouldBe true
            snapshot.toAiConfig().ocrAuto shouldBe true
        }

    @Test
    fun preProviderSettingsWithBaseUrlMigrateToCustom() =
        runTest {
            // A settings file written before provider selection existed: base URL set, no
            // provider key. That was the free-form OpenAI-compatible endpoint = CUSTOM.
            file.writeText("aiEnabled=true\naiBaseUrl=http\\://localhost\\:11434\naiModel=qwen3\\:8b\n")

            val snapshot = reloaded()
            snapshot.aiProvider shouldBe AiProvider.CUSTOM
            snapshot.aiReasoningAssistant shouldBe AiReasoningLevel.DEFAULT
            snapshot.aiReasoningEdit shouldBe AiReasoningLevel.LOW
        }

    @Test
    fun lastSeenVersionDefaultsUnsetAndPersists() =
        runTest {
            reloaded().lastSeenVersion shouldBe null

            repository().edit { it.copy(lastSeenVersion = "1.2.3") }

            reloaded().lastSeenVersion shouldBe "1.2.3"
        }

    @Test
    fun freshSettingsDefaultToFirstProvider() =
        runTest {
            reloaded().aiProvider shouldBe AiProvider.OPENAI
        }

    @Test
    fun outOfRangeValuesAreClampedByTheRepository() =
        runTest {
            // Caller passes values outside the allowed ranges; the repository (via SettingsCodec)
            // coerces them, so neither a write nor a reload can hold an out-of-range value.
            repository().edit {
                it.copy(aiMaxTagsPerDoc = 999, aiMaxNewTagsPerDoc = -5, gridColumnWidth = 10)
            }

            val snapshot = reloaded()
            snapshot.aiMaxTagsPerDoc shouldBe AiTagging.MAX_TAGS_PER_DOC
            snapshot.aiMaxNewTagsPerDoc shouldBe AiTagging.MIN_NEW_TAGS_PER_DOC
            snapshot.gridColumnWidth shouldBe GridSizing.MIN_COLUMN_WIDTH
        }

    @Test
    fun appLanguagePersistsAndClears() =
        runTest {
            repository().edit { it.copy(appLanguage = "nl") }

            var reloaded = repository()
            reloaded.settings.first().appLanguage shouldBe "nl"

            repository().edit { it.copy(appLanguage = null) }
            reloaded = repository()
            reloaded.settings.first().appLanguage shouldBe null
        }

    @Test
    fun ocrLanguagesDefaultToAutomaticAndPersistAChoice() =
        runTest {
            reloaded().ocrLanguage shouldBe null

            // A choice of English only is still a choice, not the automatic default.
            repository().edit { it.copy(ocrLanguage = "eng") }
            reloaded().ocrLanguage shouldBe "eng"

            repository().edit { it.copy(ocrLanguage = "nld + eng") }
            reloaded().ocrLanguage shouldBe "nld+eng"

            repository().edit { it.copy(ocrLanguage = null) }
            reloaded().ocrLanguage shouldBe null
        }

    @Test
    fun legacyOcrLanguageMigrates() =
        runTest {
            // Every install before the language picker stored a single code, "eng" by default.
            file.writeText("ocrLanguage=eng\n")
            reloaded().ocrLanguage shouldBe null

            file.writeText("ocrLanguage=fra\n")
            reloaded().ocrLanguage shouldBe "fra"

            // The next write moves it to the new key and drops the old one.
            repository().edit { it.copy(appLanguage = "fr") }
            file.readText().lines().none { it.startsWith("ocrLanguage=") } shouldBe true
            reloaded().ocrLanguage shouldBe "fra"
        }

    /**
     * The trash retention moved into each library's journal: the device's stored value is read only
     * for a library to adopt, and stays stored through later writes for every library opened after.
     */
    @Test
    fun aStoredTrashRetentionIsKeptForLibrariesToAdopt() =
        runTest {
            repository().legacyLibrarySettings().trashRetentionDays shouldBe null

            file.writeText("trashRetentionDays=7\n")
            repository().edit { it.copy(appLanguage = "fr") }

            repository().legacyLibrarySettings().trashRetentionDays shouldBe 7
        }

    /** Reduced motion is off on a fresh install, and a choice of it survives the next start. */
    @Test
    fun reducedMotionDefaultsOffAndPersists() =
        runTest {
            reloaded().reducedMotion shouldBe false

            repository().edit { it.copy(reducedMotion = true) }

            reloaded().reducedMotion shouldBe true
        }
}
