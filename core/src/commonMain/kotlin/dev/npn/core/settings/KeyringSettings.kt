package dev.npn.core.settings

import dev.npn.core.secrets.SecretFailure
import dev.npn.core.secrets.SecretResult
import dev.npn.core.secrets.SecretStore
import dev.npn.core.secrets.SecretStoreException
import dev.npn.core.util.NpnLog
import dev.npn.core.util.info
import dev.npn.core.util.runLogged
import dev.npn.core.util.warn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The device's settings with the AI key kept in the system's secret storage: [stored] holds the rest
 * and only a mark that there is a key. The entry's account names this installation and the
 * provider, so two installations of one user never share a key and a key is only ever sent to the
 * provider it was entered for.
 *
 * A key is saved to [secrets] or not at all: where that fails, [edit] throws [SecretStoreException]
 * and nothing changes. The key a build up to 0.2.1 kept with the settings moves over once
 * [withApiKey] runs, and is removed there only after it was read back from [secrets]; until then it
 * stays where it is, and in use.
 *
 * Reading the key can wait for the user to unlock their keyring, so [settings] starts without it
 * and never waits; what makes requests calls [withApiKey].
 */
class KeyringSettings(
    private val stored: SettingsRepository,
    private val secrets: SecretStore,
    private val log: NpnLog,
    /** Off in the app run in the background for its command line, which changes no settings. */
    private val movesStoredKey: Boolean = true,
) : SettingsRepository {
    private val state = MutableStateFlow(stored.settings.value)

    override val settings: StateFlow<SettingsSnapshot> = state.asStateFlow()

    /** Serializes the changes to [stored] and [state]. */
    private val writes = Mutex()

    /** Serializes what is done with [secrets]; taken before [writes], never inside it. */
    private val keyAccess = Mutex()

    private var keyRead = false

    override suspend fun withApiKey(): SettingsSnapshot {
        keyAccess.withLock {
            if (!keyRead) {
                log.runLogged("Reading the AI key") { readKey() }
                keyRead = true
            }
        }
        return state.value
    }

    private suspend fun readKey() {
        val now = stored.settings.value
        if (now.aiApiKey.isNotBlank()) {
            if (movesStoredKey) moveKey(now)
        } else if (now.aiApiKeyInKeyring) {
            val key = (secrets.load(now.account) as? SecretResult.Success)?.value.orEmpty()
            if (key.isBlank()) log.warn("The AI key could not be read from the system's secret storage")
            writes.withLock { state.value = state.value.copy(aiApiKey = key, aiApiKeyUnreadable = key.isBlank()) }
        }
    }

    private suspend fun moveKey(now: SettingsSnapshot) {
        val failure = save(now.account, now.aiApiKey)
        if (failure != null) {
            log.warn("The AI key stays in the settings: the system's secret storage failed ($failure)")
            return
        }
        writes.withLock {
            stored.edit { it.copy(aiApiKey = "", aiApiKeyInKeyring = true) }
            state.value = stored.settings.value.copy(aiApiKey = now.aiApiKey)
        }
        log.info("Moved the AI key from the settings to the system's secret storage")
    }

    override suspend fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) {
        val saved =
            writes.withLock {
                val next = SettingsCodec.normalise(transform(state.value))
                if (changesKey(state.value, next)) {
                    false
                } else {
                    saveWithoutKey(next)
                    true
                }
            }
        if (saved) return
        keyAccess.withLock {
            writes.withLock {
                val current = state.value
                val next = SettingsCodec.normalise(transform(current))
                if (changesKey(current, next)) saveWithKey(current, next) else saveWithoutKey(next)
            }
        }
    }

    private fun changesKey(
        current: SettingsSnapshot,
        next: SettingsSnapshot,
    ): Boolean =
        next.aiApiKey != current.aiApiKey ||
            next.aiApiKeyInKeyring != current.aiApiKeyInKeyring ||
            (next.aiProvider != current.aiProvider && current.hasKey)

    /** Save [next], whose key is the current one, wherever that is kept. */
    private suspend fun saveWithoutKey(next: SettingsSnapshot) {
        stored.edit { it.keyKeptIn(next) }
        state.value =
            stored.settings.value.copy(aiApiKey = next.aiApiKey, aiApiKeyUnreadable = state.value.aiApiKeyUnreadable)
    }

    private fun SettingsSnapshot.keyKeptIn(next: SettingsSnapshot) =
        next.copy(aiApiKey = aiApiKey, aiApiKeyInKeyring = aiApiKeyInKeyring)

    private suspend fun saveWithKey(
        current: SettingsSnapshot,
        next: SettingsSnapshot,
    ) {
        val hasKey = next.aiApiKey.isNotBlank()
        if (hasKey) save(next.account, next.aiApiKey)?.let { throw SecretStoreException(it) }
        // What is stored from here on is this key, or none: nothing is left that could not be read.
        stored.edit { next.copy(aiApiKey = "", aiApiKeyInKeyring = hasKey, aiApiKeyUnreadable = false) }
        state.value = stored.settings.value.copy(aiApiKey = next.aiApiKey)
        // What was just saved is the key: a first read that has not run yet has nothing to add.
        keyRead = true
        if (current.aiApiKeyInKeyring && (!hasKey || next.account != current.account)) {
            val cleared = secrets.clear(current.account)
            if (cleared is SecretResult.Failed) log.warn("Removing the old AI key failed (${cleared.reason})")
        }
    }

    /** Store [key] and read it back; the failure, or null once [secrets] gives out the same key. */
    private suspend fun save(
        account: String,
        key: String,
    ): SecretFailure? {
        (secrets.store(account, key) as? SecretResult.Failed)?.let { return it.reason }
        return when (val loaded = secrets.load(account)) {
            is SecretResult.Failed -> loaded.reason
            is SecretResult.Success -> SecretFailure.STORE_FAILED.takeIf { loaded.value != key }
        }
    }

    override suspend fun legacyLibrarySettings(): LegacyLibrarySettings = stored.legacyLibrarySettings()

    private val SettingsSnapshot.hasKey: Boolean get() = aiApiKey.isNotBlank() || aiApiKeyInKeyring

    /** The account the key of these settings is stored under. Renaming one loses the user's key. */
    private val SettingsSnapshot.account: String get() = "$installationId/${aiProvider.name}"
}
