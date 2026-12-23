package dev.npn.core.secrets

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Secrets in the Windows Credential Manager (`CredWriteW`/`CredReadW`/`CredDeleteW` in advapi32),
 * through the JNA dependency libsecret already uses on Linux. Each is a generic credential of the
 * signed-in Windows user, kept on this machine only (never roamed) and protected by Windows for that
 * user; it shows in Control Panel → Credential Manager → Windows Credentials as
 * `<SecretKind.schema>:<account>`.
 *
 * A host whose Credential Manager cannot be reached gets a typed [SecretFailure]. The secret is
 * passed only to `CredWriteW`, its buffer is zeroed after, and it is never logged.
 */
internal class WindowsSecretStore(
    private val kind: SecretKind,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SecretStore {
    private val api: CredentialApi? by lazy {
        if (!isWindows()) null else runCatching { CredentialApi() }.getOrNull()
    }

    override val available: Boolean
        get() = api != null

    override suspend fun store(
        account: String,
        secret: String,
    ): SecretResult<Unit> =
        withContext(io) {
            val lib = api ?: return@withContext SecretResult.Failed(SecretFailure.UNAVAILABLE)
            val bytes = secret.toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_BLOB_BYTES) return@withContext SecretResult.Failed(SecretFailure.STORE_FAILED)
            val blob = Memory(maxOf(bytes.size, 1).toLong())
            try {
                blob.write(0, bytes, 0, bytes.size)
                val credential =
                    Credential().apply {
                        type = CRED_TYPE_GENERIC
                        targetName = WString(targetName(account))
                        userName = WString(account)
                        credentialBlobSize = bytes.size
                        credentialBlob = blob
                        persist = CRED_PERSIST_LOCAL_MACHINE
                    }
                val written = lib.write.invokeInt(arrayOf<Any?>(credential, 0)) != 0
                if (written) SecretResult.Success(Unit) else SecretResult.Failed(SecretFailure.STORE_FAILED)
            } finally {
                blob.clear()
                bytes.fill(0)
            }
        }

    override suspend fun load(account: String): SecretResult<String?> =
        withContext(io) {
            val lib = api ?: return@withContext SecretResult.Failed(SecretFailure.UNAVAILABLE)
            val found = PointerByReference()
            val read =
                lib.read.invokeInt(arrayOf<Any?>(WString(targetName(account)), CRED_TYPE_GENERIC, 0, found)) != 0
            if (!read) {
                return@withContext if (Native.getLastError() == ERROR_NOT_FOUND) {
                    SecretResult.Success(null)
                } else {
                    SecretResult.Failed(SecretFailure.UNAVAILABLE)
                }
            }
            val pointer = found.value ?: return@withContext SecretResult.Success(null)
            try {
                val credential = Credential(pointer).apply { read() }
                val size = credential.credentialBlobSize
                val bytes = credential.credentialBlob?.takeIf { size > 0 }?.getByteArray(0, size) ?: ByteArray(0)
                SecretResult.Success(String(bytes, Charsets.UTF_8).also { bytes.fill(0) })
            } finally {
                lib.free.invokeVoid(arrayOf<Any?>(pointer))
            }
        }

    override suspend fun clear(account: String): SecretResult<Unit> =
        withContext(io) {
            val lib = api ?: return@withContext SecretResult.Failed(SecretFailure.UNAVAILABLE)
            val deleted =
                lib.delete.invokeInt(arrayOf<Any?>(WString(targetName(account)), CRED_TYPE_GENERIC, 0)) != 0
            // Nothing to remove is what clearing asked for.
            if (deleted || Native.getLastError() == ERROR_NOT_FOUND) {
                SecretResult.Success(Unit)
            } else {
                SecretResult.Failed(SecretFailure.STORE_FAILED)
            }
        }

    private fun targetName(account: String): String = "${kind.schema}:$account"

    private class CredentialApi {
        private val advapi: NativeLibrary = NativeLibrary.getInstance("Advapi32")

        // ALT_CONVENTION is stdcall, which 32-bit Windows APIs use; 64-bit has one convention.
        val write: Function = advapi.getFunction("CredWriteW", Function.ALT_CONVENTION)
        val read: Function = advapi.getFunction("CredReadW", Function.ALT_CONVENTION)
        val delete: Function = advapi.getFunction("CredDeleteW", Function.ALT_CONVENTION)
        val free: Function = advapi.getFunction("CredFree", Function.ALT_CONVENTION)
    }

    /**
     * `CREDENTIALW`, field for field (`FILETIME` as its two `DWORD`s). JNA lays it out with the
     * platform's alignment, so it is right on 32- and 64-bit Windows alike.
     */
    @Structure.FieldOrder(
        "flags",
        "type",
        "targetName",
        "comment",
        "lastWrittenLow",
        "lastWrittenHigh",
        "credentialBlobSize",
        "credentialBlob",
        "persist",
        "attributeCount",
        "attributes",
        "targetAlias",
        "userName",
    )
    class Credential(
        pointer: Pointer? = null,
    ) : Structure(pointer) {
        @JvmField var flags: Int = 0

        @JvmField var type: Int = 0

        @JvmField var targetName: WString? = null

        @JvmField var comment: WString? = null

        @JvmField var lastWrittenLow: Int = 0

        @JvmField var lastWrittenHigh: Int = 0

        @JvmField var credentialBlobSize: Int = 0

        @JvmField var credentialBlob: Pointer? = null

        @JvmField var persist: Int = 0

        @JvmField var attributeCount: Int = 0

        @JvmField var attributes: Pointer? = null

        @JvmField var targetAlias: WString? = null

        @JvmField var userName: WString? = null
    }

    private companion object {
        const val CRED_TYPE_GENERIC = 1

        /** Kept for this user on this machine, across sign-ins, and never roamed to other machines. */
        const val CRED_PERSIST_LOCAL_MACHINE = 2

        /** `CRED_MAX_CREDENTIAL_BLOB_SIZE`: five 512-byte pages. */
        const val MAX_BLOB_BYTES = 5 * 512

        const val ERROR_NOT_FOUND = 1168

        fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    }
}

/**
 * The secret storage this desktop has for [kind]: the Credential Manager on Windows, the secret
 * service (libsecret) on Linux, and none elsewhere.
 */
fun desktopSecretStore(kind: SecretKind): SecretStore {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.startsWith("windows") -> WindowsSecretStore(kind)
        os.contains("linux") -> LibsecretSecretStore(kind)
        else -> UnsupportedSecretStore
    }
}
