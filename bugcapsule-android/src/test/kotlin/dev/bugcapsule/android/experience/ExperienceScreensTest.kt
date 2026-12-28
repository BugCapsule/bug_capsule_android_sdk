package dev.bugcapsule.android.experience

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.navigation.createGraph
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.fragment.fragment
import androidx.test.core.app.ApplicationProvider
import dev.bugcapsule.android.BugCapsule
import dev.bugcapsule.android.BugCapsuleConfig
import dev.bugcapsule.android.core.CaptureMode
import dev.bugcapsule.android.internal.BugCapsuleTestOverrides
import dev.bugcapsule.android.internal.ConfigFetchResult
import dev.bugcapsule.android.internal.FakeTransport
import dev.bugcapsule.android.internal.RemoteCaptureConfig
import dev.bugcapsule.android.internal.awaitPrepared
import dev.bugcapsule.navigation.BugCapsuleNavigation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.TimeUnit

class HomeFragment : Fragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View = FrameLayout(inflater.context)
}

class CartFragment : Fragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View = FrameLayout(inflater.context)
}

class ShopActivity : FragmentActivity()

/** R-6: class names whose `classScreen` differs from the raw name. */
class Order123Fragment : Fragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View = FrameLayout(inflater.context)
}
class Order456Activity : FragmentActivity()

class SettingsActivity : FragmentActivity()

/** EA-20b A-1 and D38: one visit per real screen with NavHost + Fragments; consent before start(). */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ExperienceScreensTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var root: File
    private val transport = FakeTransport()
    private val ea = FakeEaTransport()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        root = tmp.newFolder("bugcapsule")
        BugCapsule.resetForTest()
        BugCapsuleExperience.resetForTest()
    }

    @After
    fun tearDown() {
        BugCapsuleExperience.resetForTest()
        BugCapsule.resetForTest()
        BugCapsule.testOverrides = null
    }

    private fun initSdk() {
        transport.lastConfig = ConfigFetchResult.Fetched(
            RemoteCaptureConfig(true, 1.0, 5_000_000, true, emptyList(), 300, System.currentTimeMillis(), experience = BackendConfig.enabled()),
        )
        BugCapsule.testOverrides = BugCapsuleTestOverrides(root, transport)
        BugCapsule.init(app, BugCapsuleConfig.builder().mode(CaptureMode.QA).backend("https://backend.test", "bci_test_key_000000000000000").build())
        awaitPrepared()
        BugCapsule.refreshRemoteConfig().get(5, TimeUnit.SECONDS)
    }

    private fun startEa() {
        BugCapsuleExperience.testOverrides = ExperienceTestOverrides(transport = ea)
        BugCapsuleExperience.start()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun flush() {
        idle()
        BugCapsuleExperience.flush().get(10, TimeUnit.SECONDS)
        idle()
        BugCapsuleExperience.flush().get(10, TimeUnit.SECONDS)
    }

    private fun views() = ea.events().filter { it["type"] == "screen.view" }.map { it["screenKey"] }

    /**
     * R-6 (D68 e): the [ScreenNameMapper] gets `classScreen(simpleName)` for Activity and Fragment classes, as before
     * D66, though it now runs on the EA executor (D68 c).
     */
    @Test
    fun screenNameMapperGetsTheClassScreenNameR6() {
        val seen = java.util.Collections.synchronizedList(ArrayList<Pair<String, String>>())
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true)
        BugCapsuleExperience.testOverrides = ExperienceTestOverrides(transport = ea)
        BugCapsuleExperience.start(ExperienceOptions.builder().screenNameMapper { seen.add(it to Thread.currentThread().name); null }.build())
        flush()
        Robolectric.buildActivity(Order456Activity::class.java).setup()
        idle()
        flush()
        val c = Robolectric.buildActivity(ShopActivity::class.java).create()
        val a = c.get()
        val container = FrameLayout(a).apply { id = View.generateViewId() }
        a.setContentView(container)
        a.supportFragmentManager.beginTransaction().add(container.id, Order123Fragment()).commitNow()
        c.start().resume().visible()
        idle()
        flush()
        val activityName = EaNormalize.classScreen("Order456Activity")!!
        val fragmentName = EaNormalize.classScreen("Order123Fragment")!!
        assertTrue("classScreen changes these names", activityName != "Order456Activity" && fragmentName != "Order123Fragment")
        val inputs = seen.map { it.first }
        assertTrue("mapper inputs $inputs", inputs.contains(activityName) && inputs.contains(fragmentName))
        assertFalse("raw class names reach the mapper: $inputs", inputs.contains("Order456Activity") || inputs.contains("Order123Fragment"))
        val main = Looper.getMainLooper().thread.name
        assertTrue("the mapper runs off the main thread: $seen", seen.none { it.second == main })
        // Both class names normalize to `:id`, so the fragment's screen continues the activity's visit (one view).
        assertEquals(listOf(":id", ":id"), inputs)
        assertEquals(listOf(":id"), views())
    }

    /** D66 b: screen keys from the tracker are normalized on the EA thread, never on the main thread. */
    @Test
    fun screenKeysAreNormalizedOffTheMainThread() {
        val threads = java.util.Collections.synchronizedList(ArrayList<Thread>())
        EaNormalize.faultForTest = { if (it == "screen") threads.add(Thread.currentThread()) }
        try {
            initSdk()
            BugCapsuleExperience.setConsent(analytics = true)
            startEa()
            flush()
            val navigation = BugCapsuleNavigation()
            val c = Robolectric.buildActivity(ShopActivity::class.java).create()
            val a = c.get()
            val container = FrameLayout(a).apply { id = View.generateViewId() }
            a.setContentView(container)
            val host = NavHostFragment()
            a.supportFragmentManager.beginTransaction().add(container.id, host).setPrimaryNavigationFragment(host).commitNow()
            val nav = host.navController
            nav.graph = nav.createGraph(startDestination = "home") {
                fragment<HomeFragment>("home")
                fragment<CartFragment>("cart")
            }
            navigation.attach(nav)
            c.start().resume().visible()
            idle()
            nav.navigate("cart")
            idle()
            flush()
            assertEquals(listOf("home", "cart"), views())
            assertTrue("screen keys were normalized", threads.isNotEmpty())
            val main = Looper.getMainLooper().thread
            assertTrue("normalized on the main thread: ${threads.map { it.name }.toSet()}", threads.none { it === main })
        } finally {
            EaNormalize.faultForTest = null
        }
    }

    @Test
    fun navHostWithFragmentsRecordsOneVisitPerScreen() {
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true)
        startEa()
        flush()
        val navigation = BugCapsuleNavigation()
        val c = Robolectric.buildActivity(ShopActivity::class.java).create()
        val a = c.get()
        val container = FrameLayout(a).apply { id = View.generateViewId() }
        a.setContentView(container)
        val host = NavHostFragment()
        a.supportFragmentManager.beginTransaction().add(container.id, host).setPrimaryNavigationFragment(host).commitNow()
        val nav = host.navController
        nav.graph = nav.createGraph(startDestination = "home") {
            fragment<HomeFragment>("home")
            fragment<CartFragment>("cart")
        }
        navigation.attach(nav)
        c.start().resume().visible()
        idle()
        nav.navigate("cart")
        idle()
        nav.popBackStack()
        idle()
        flush()

        assertEquals(listOf("home", "cart", "home"), views())
        val navs = ea.events().filter { it["type"] == "nav.change" }
        assertEquals(2, navs.size)
        assertEquals(2, ea.events().count { it["type"] == "screen.leave" })
        assertFalse(views().any { it == "HomeFragment" || it == "CartFragment" || it == "ShopActivity" })

        // Another activity and back: the destination comes back, not the activity name.
        val other = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        c.pause()
        idle()
        other.pause().stop()
        c.resume()
        idle()
        flush()
        assertEquals(listOf("home", "cart", "home", "SettingsActivity", "home"), views())
        ea.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-ea20b-navhost-$i.json", b) }
    }

    @Test
    fun fragmentsWithoutNavigationNameTheScreenNotTheActivity() {
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true)
        startEa()
        flush()
        val c = Robolectric.buildActivity(ShopActivity::class.java).create()
        val a = c.get()
        val container = FrameLayout(a).apply { id = View.generateViewId() }
        a.setContentView(container)
        a.supportFragmentManager.beginTransaction().add(container.id, HomeFragment()).commitNow()
        c.start().resume().visible()
        idle()
        a.supportFragmentManager.beginTransaction().replace(container.id, CartFragment()).commitNow()
        idle()
        flush()
        assertEquals(listOf("HomeFragment", "CartFragment"), views())
    }

    @Test
    fun composeCanDeclareFirstScreenAtFirstLayoutWithoutAnActivityVisit() {
        initSdk()
        BugCapsuleExperience.setConsent(true)
        startEa()
        flush()
        val owner = Robolectric.buildActivity(ShopActivity::class.java).create()
        val activity = owner.get()
        val compose = androidx.compose.ui.platform.TestComposeHost(activity)
        activity.setContentView(compose)
        owner.start().resume()
        idle()
        BugCapsuleExperience.onScreenDeclared("home", activity)
        owner.visible()
        compose.viewTreeObserver.dispatchOnPreDraw()
        flush()
        assertEquals(listOf("home"), views())
    }

    @Test
    fun consentWithdrawnBeforeStartIsSavedAndPurgesAtOnce() {
        initSdk()
        // A previous launch queued data with consent.
        BugCapsuleExperience.setConsent(analytics = true)
        ea.defaultBatch = { EaSendResult.Retry("offline") }
        startEa()
        Robolectric.buildActivity(ShopActivity::class.java).setup()
        flush()
        assertTrue(BugCapsuleExperience.status().queuedBatches > 0)
        BugCapsuleExperience.stop()
        flush()
        // stop() already deletes the queue; queue something on disk again as a previous process would have.
        val dir = File(root, "experience")
        val store = ExperienceStore(dir, System::currentTimeMillis)
        store.enqueue(QueueKind.BATCH, "6cd02d26-0077-4ecd-8d18-7b0b1e9511d1", "{}".toByteArray(), QueueLimits(10, 1_000_000, 86_400_000), events = 1)
        store.put(ExperienceEngine.ANON_KEY, "9e962de4-87f5-4097-85dc-c2f4fbea2088")
        store.put(ExperienceEngine.CONSENT_ANALYTICS, "1")
        BugCapsuleExperience.setConsent(analytics = false) // not started
        BugCapsuleExperience.beforeStart!!.get(5, TimeUnit.SECONDS)
        assertEquals("0", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals(0, store.list(QueueKind.BATCH).size)
        assertNull(store.get(ExperienceEngine.ANON_KEY))
        // A later start without new consent captures and sends nothing.
        val sent = ea.batches.size
        ea.defaultBatch = FakeEaTransport().defaultBatch
        startEa()
        flush()
        assertEquals(ExperienceState.CONSENT_REQUIRED, BugCapsuleExperience.status().state)
        assertEquals(sent, ea.batches.size)
    }

    @Test
    fun consentGivenBeforeInitIsSavedAtInit() {
        BugCapsuleExperience.setConsent(analytics = true, recording = false)
        initSdk()
        BugCapsuleExperience.beforeStart!!.get(5, TimeUnit.SECONDS)
        val store = ExperienceStore(File(root, "experience"), System::currentTimeMillis)
        assertEquals("1", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals("0", store.get(ExperienceEngine.CONSENT_RECORDING))
    }

    // ------------------------------------------------------- EA-20c (EA-18 P3, D38)

    private fun previousLaunch(consent: String?, recording: String? = null): ExperienceStore {
        val store = ExperienceStore(File(root, "experience"), System::currentTimeMillis)
        store.enqueue(QueueKind.BATCH, "6cd02d26-0077-4ecd-8d18-7b0b1e9511d1", "{}".toByteArray(), QueueLimits(10, 1_000_000, 86_400_000), events = 1)
        store.put(ExperienceEngine.ANON_KEY, "9e962de4-87f5-4097-85dc-c2f4fbea2088")
        consent?.let { store.put(ExperienceEngine.CONSENT_ANALYTICS, it) }
        recording?.let { store.put(ExperienceEngine.CONSENT_RECORDING, it) }
        return store
    }

    @Test
    fun withdrawalSurvivesBlockedUploadImmediateRestartAndLateTasks() {
        val store = previousLaunch("1", "1")
        initSdk()
        val stalled = TaskScheduler(FakeClock())
        BugCapsuleExperience.testOverrides = ExperienceTestOverrides(transport = ea, scheduler = stalled)
        BugCapsuleExperience.start()
        stalled.drain()
        assertEquals(true to true, BugCapsuleExperience.consent())
        BugCapsuleExperience.setConsent(true, true)
        BugCapsuleExperience.setConsent(false)
        // No queued work has run yet. A killed process can only recover these files.
        assertEquals("0", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals("0", store.get(ExperienceEngine.CONSENT_RECORDING))
        BugCapsuleExperience.stop()
        assertEquals(false to false, BugCapsuleExperience.consent())
        startEa()
        flush()
        assertEquals(ExperienceState.CONSENT_REQUIRED, BugCapsuleExperience.status().state)
        assertNull(store.get(ExperienceEngine.ANON_KEY))
        stalled.drain()
        assertEquals("0", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals("0", store.get(ExperienceEngine.CONSENT_RECORDING))
    }

    @Test
    fun recordingOnlyWithdrawalSurvivesProcessLossDuringStartup() {
        val store = previousLaunch("1", "1")
        initSdk()
        val stalled = TaskScheduler(FakeClock())
        BugCapsuleExperience.testOverrides = ExperienceTestOverrides(transport = ea, scheduler = stalled)
        BugCapsuleExperience.start()
        BugCapsuleExperience.setConsent(null, false)
        assertEquals("1", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals("0", store.get(ExperienceEngine.CONSENT_RECORDING))
        BugCapsuleExperience.resetForTest()
        startEa()
        flush()
        assertEquals(true to false, BugCapsuleExperience.consent())
    }

    @Test
    fun deniedThenRegrantedBeforePurgeStillDropsOldFilesAfterProcessLoss() {
        val store = previousLaunch("1", "1")
        ConsentStorage.save(store.root, false, false)
        ConsentStorage.save(store.root, true, false)
        initSdk()
        startEa()
        flush()
        assertEquals(true to false, BugCapsuleExperience.consent())
        assertFalse("device ID rotated", store.get(ExperienceEngine.ANON_KEY) == "9e962de4-87f5-4097-85dc-c2f4fbea2088")
        assertFalse(ea.batches.contains("{}"))
    }

    @Test
    fun incompletePurgeRetainsMarkerAndSuppressesStaleGrant() {
        val store = previousLaunch("1", "1")
        ConsentStorage.save(store.root, false, false)
        // Simulate interruption between the write-ahead record and a choice write.
        store.put(ExperienceEngine.CONSENT_ANALYTICS, "1")
        val blocked = File(store.root, "batches/nonempty")
        blocked.mkdirs()
        val child = File(blocked, "file").apply { writeText("x") }
        assertFalse(ConsentStorage.purgePending(store))
        assertTrue(File(store.root, "consent_purge").exists())
        assertEquals("0", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        child.delete()
        assertTrue(ConsentStorage.purgePending(store))
        assertFalse(File(store.root, "consent_purge").exists())
    }

    @Test
    fun consentWithdrawnBeforeInitIsSavedAndPurgesAtInit() {
        val store = previousLaunch(consent = "1", recording = "1")
        BugCapsuleExperience.setConsent(analytics = false) // before BugCapsule.init: no storage yet
        initSdk()
        BugCapsuleExperience.beforeStart!!.get(5, TimeUnit.SECONDS)
        assertEquals("0", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals("0", store.get(ExperienceEngine.CONSENT_RECORDING))
        assertEquals(0, store.list(QueueKind.BATCH).size)
        assertNull(store.get(ExperienceEngine.ANON_KEY))
        assertEquals(false to false, BugCapsuleExperience.consent())
        startEa()
        flush()
        assertEquals(ExperienceState.CONSENT_REQUIRED, BugCapsuleExperience.status().state)
        assertEquals(0, ea.batches.size)
    }

    @Test
    fun savedConsentIsReportedBeforeStartInANewProcess() {
        previousLaunch(consent = "1", recording = "1")
        assertEquals("nothing known before init", false to false, BugCapsuleExperience.consent())
        initSdk()
        assertEquals("read from the device on the SDK thread", true to true, BugCapsuleExperience.consent())
        // A choice made in this process wins over the saved one, and is saved too.
        BugCapsuleExperience.setConsent(analytics = true, recording = false)
        BugCapsuleExperience.beforeStart!!.get(5, TimeUnit.SECONDS)
        assertEquals(true to false, BugCapsuleExperience.consent())
        assertEquals("0", ExperienceStore(File(root, "experience"), System::currentTimeMillis).get(ExperienceEngine.CONSENT_RECORDING))
    }

    @Test
    fun initWithoutExperienceCreatesNoExperienceFiles() {
        initSdk()
        BugCapsuleExperience.beforeStart?.get(5, TimeUnit.SECONDS)
        assertFalse(File(root, "experience").exists())
        assertEquals(false to false, BugCapsuleExperience.consent())
    }

    // ------------------------------------------------------- EA-20d (QA EA-24 A-P3-1, D38)

    @Test
    fun withdrawalThenRegrantBeforeInitStillPurgesAtInit() {
        val store = previousLaunch(consent = "1", recording = "1")
        store.enqueue(QueueKind.CHUNK, "0b6f3c1e-4d2a-4f7e-9c1d-2a3b4c5d6e7f", "{}".toByteArray(), QueueLimits(10, 1_000_000, 86_400_000), events = 1)
        BugCapsuleExperience.setConsent(analytics = false) // before init
        BugCapsuleExperience.setConsent(analytics = true) // re-granted, still before init
        initSdk()
        BugCapsuleExperience.beforeStart!!.get(5, TimeUnit.SECONDS)
        assertEquals("the earlier grant's queue is gone", 0, store.list(QueueKind.BATCH).size)
        assertEquals(0, store.list(QueueKind.CHUNK).size)
        assertNull("device id rotated", store.get(ExperienceEngine.ANON_KEY))
        assertEquals("1", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals("recording stays withdrawn until granted again", "0", store.get(ExperienceEngine.CONSENT_RECORDING))
        assertEquals(true to false, BugCapsuleExperience.consent())
    }

    @Test
    fun recordingWithdrawalThenRegrantBeforeInitPurgesChunksOnly() {
        val store = previousLaunch(consent = "1", recording = "1")
        store.enqueue(QueueKind.CHUNK, "0b6f3c1e-4d2a-4f7e-9c1d-2a3b4c5d6e7f", "{}".toByteArray(), QueueLimits(10, 1_000_000, 86_400_000), events = 1)
        BugCapsuleExperience.setConsent(analytics = null, recording = false)
        BugCapsuleExperience.setConsent(analytics = null, recording = true)
        initSdk()
        BugCapsuleExperience.beforeStart!!.get(5, TimeUnit.SECONDS)
        assertEquals(0, store.list(QueueKind.CHUNK).size)
        assertEquals("analytics data is kept", 1, store.list(QueueKind.BATCH).size)
        assertEquals("1", store.get(ExperienceEngine.CONSENT_RECORDING))
    }
}
