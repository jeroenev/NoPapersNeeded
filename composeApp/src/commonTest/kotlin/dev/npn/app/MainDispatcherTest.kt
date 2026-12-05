package dev.npn.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/**
 * Base class that installs a [TestDispatcher] as the Main dispatcher so `viewModelScope`
 * (which uses Dispatchers.Main.immediate) is driven by the test scheduler. Subclasses run their
 * bodies with `runTest(dispatcher) { ... }` so scheduler advancement (advanceUntilIdle,
 * advanceTimeBy for the debounce) works against the same dispatcher.
 */
open class MainDispatcherTest {
    protected val dispatcher: TestDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUpMainDispatcher() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }
}

/** The fake library [session] and device [settings] a viewmodel fixture builds over unless told otherwise. */
interface SessionFakes {
    val session: FakeLibrarySession
    val settings: FakeSettingsRepository
}

/** Fresh fakes, for a test that cannot extend [FakeSessionTest]. */
class FreshFakes : SessionFakes {
    override val session = FakeLibrarySession()
    override val settings = FakeSettingsRepository()
}

/** A viewmodel test over a fake library [session] and device [settings], fresh for each test. */
@Suppress("AbstractClassCanBeConcreteClass") // A base for test classes only, never one the runner should pick up.
abstract class FakeSessionTest :
    MainDispatcherTest(),
    SessionFakes {
    final override val session = FakeLibrarySession()
    final override val settings = FakeSettingsRepository()
}
