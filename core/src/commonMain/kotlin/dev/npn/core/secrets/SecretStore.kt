package dev.npn.core.secrets

/**
 * Where the app keeps a password or key it cannot do without: the system's own secret storage (the
 * secret service on Linux, the Credential Manager on Windows, a key in the Android Keystore). There
 * is deliberately no plain-text fallback; a host without a working store returns a [SecretFailure],
 * and what was to be stored is not saved.
 *
 * One store holds one [SecretKind], each secret under an account the caller names. A secret is never
 * part of a failure and never logged.
 */
interface SecretStore {
    /** Whether this host has secret storage at all. */
    val available: Boolean

    suspend fun store(
        account: String,
        secret: String,
    ): SecretResult<Unit>

    /** The secret stored under [account]; null when there is none. */
    suspend fun load(account: String): SecretResult<String?>

    suspend fun clear(account: String): SecretResult<Unit>
}

/**
 * What a secret is for, which names its entries in the system's secret storage. [schema] is the
 * libsecret schema and the prefix of a Windows credential's name: renaming one loses what users
 * stored under it. [label] is what the user reads beside an entry in their keyring app.
 */
enum class SecretKind(
    val schema: String,
    val label: String,
) {
    MAIL_PASSWORD("dev.npn.MailAccount", "No Papers Needed mail password"),
    AI_API_KEY("dev.npn.AiEndpoint", "No Papers Needed AI API key"),
}

/** Why the system's secret storage could not be used. Mapped to a sentence in `composeApp`. */
enum class SecretFailure {
    UNSUPPORTED,
    UNAVAILABLE,
    STORE_FAILED,
}

/** The outcome of one secret-store operation; the secret itself is never part of a failure. */
sealed interface SecretResult<out T> {
    data class Success<T>(
        val value: T,
    ) : SecretResult<T>

    data class Failed(
        val reason: SecretFailure,
    ) : SecretResult<Nothing>
}

/** A setting was not saved, or cannot be used, because the system's secret storage failed. */
class SecretStoreException(
    val reason: SecretFailure,
) : Exception("The system's secret storage failed: $reason")

/** The secret store of a host that has none. */
object UnsupportedSecretStore : SecretStore {
    override val available: Boolean = false

    override suspend fun store(
        account: String,
        secret: String,
    ): SecretResult<Unit> = SecretResult.Failed(SecretFailure.UNSUPPORTED)

    override suspend fun load(account: String): SecretResult<String?> = SecretResult.Failed(SecretFailure.UNSUPPORTED)

    override suspend fun clear(account: String): SecretResult<Unit> = SecretResult.Failed(SecretFailure.UNSUPPORTED)
}
