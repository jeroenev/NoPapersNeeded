package dev.npn.desktop

import dev.npn.core.app.LibrarySession
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The packaging build waits for this run to end by itself, and ships what it recorded. */
@OptIn(ExperimentalCoroutinesApi::class)
class AotTrainingTest {
    private val session = MutableStateFlow<LibrarySession?>(null)
    private var closed = false

    private suspend fun train(open: suspend () -> Unit = {}) =
        AotTraining.run(open, session, NpnLog.None, close = { closed = true }, settle = 5.seconds)

    @Test
    fun closesOnceTheOpenLibraryHasSettled() =
        runTest {
            train(open = {
                delay(2.seconds)
                session.value = openLibrary()
            })

            assertTrue(closed)
            assertEquals(7.seconds.inWholeMilliseconds, currentTime)
        }

    @Test
    fun doesNotCloseWithoutALibrary() =
        runTest {
            backgroundScope.launch { train() }
            delay(1.hours)

            assertFalse(closed)
        }

    @Test
    fun aLibraryThatDoesNotOpenEndsTheRun() =
        runTest {
            assertFailsWith<IOException> { train(open = { throw IOException("no such library") }) }

            assertFalse(closed)
        }

    @Test
    fun anInstalledAppDoesNotTrain() = assertFalse(AotTraining.active)

    /** A session nothing is asked of. */
    private fun openLibrary(): LibrarySession =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LibrarySession::class.java)) { _, method, _ ->
            if (method.name == "equals") false else error("unexpected call: ${method.name}")
        } as LibrarySession
}
