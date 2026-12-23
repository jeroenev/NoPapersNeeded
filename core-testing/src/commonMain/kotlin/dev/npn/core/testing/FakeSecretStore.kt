package dev.npn.core.testing

import dev.npn.core.secrets.SecretFailure
import dev.npn.core.secrets.SecretResult
import dev.npn.core.secrets.SecretStore

/** Secret storage held in memory; [failure] makes every call fail, as a locked keyring does. */
class FakeSecretStore(
    var failure: SecretFailure? = null,
) : SecretStore {
    val secrets = mutableMapOf<String, String>()

    /** Every account read, in order: whether the storage was asked at all. */
    val loads = mutableListOf<String>()

    /** Runs before each answer; a test's stand-in for a keyring that waits for the user, or misbehaves. */
    var beforeEach: suspend () -> Unit = {}

    override val available: Boolean get() = failure != SecretFailure.UNSUPPORTED

    override suspend fun store(
        account: String,
        secret: String,
    ): SecretResult<Unit> = answer { secrets[account] = secret }

    override suspend fun load(account: String): SecretResult<String?> {
        loads += account
        return answer { secrets[account] }
    }

    override suspend fun clear(account: String): SecretResult<Unit> = answer { secrets -= account }

    private suspend fun <T> answer(block: () -> T): SecretResult<T> {
        beforeEach()
        return failure?.let { SecretResult.Failed(it) } ?: SecretResult.Success(block())
    }
}
