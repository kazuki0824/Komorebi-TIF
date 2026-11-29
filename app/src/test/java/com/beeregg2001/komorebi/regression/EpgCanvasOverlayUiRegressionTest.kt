package com.beeregg2001.komorebi.regression

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.InternalComposeApi
import kotlinx.coroutines.Job
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.platform.LocalView
import android.graphics.Bitmap
import android.graphics.Canvas
import java.util.concurrent.atomic.AtomicReference
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import com.beeregg2001.komorebi.data.model.EpgChannel
import com.beeregg2001.komorebi.data.model.EpgChannelWrapper
import com.beeregg2001.komorebi.data.model.EpgProgram
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.beeregg2001.komorebi.ui.epg.ModernEpgCanvasEngine_Smooth
import com.beeregg2001.komorebi.ui.theme.KomorebiTheme
import com.beeregg2001.komorebi.viewmodel.EpgUiState
import com.beeregg2001.komorebi.viewmodel.EpgViewModel
import com.beeregg2001.komorebi.viewmodel.SettingsViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.OffsetDateTime

/** Exercises ModernEpgCanvasEngine_Smooth directly, not only its state engine. */
@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EpgCanvasOverlayUiRegressionTest {
    @get:Rule val compose = createComposeRule()
    private val store = ViewModelStore()
    private val rootAndroidView = AtomicReference<android.view.View?>()
    private val effectParentJob = AtomicReference<Job?>()
    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore: ViewModelStore = store
    }

    @After
    fun tearDown() { store.clear() }

    private fun setContent(
        uiState: androidx.compose.runtime.State<EpgUiState>,
        gridFocus: FocusRequester = FocusRequester(),
        onStateCommitted: (EpgUiState) -> Unit = {},
        onSelection: (EpgProgram) -> Unit = {}
    ) {
        val vm = Mockito.mock(EpgViewModel::class.java)
        store.put(
            "androidx.lifecycle.ViewModelProvider.DefaultKey:${EpgViewModel::class.java.canonicalName}",
            vm
        )
        val settings = Mockito.mock(SettingsViewModel::class.java)
        Mockito.`when`(settings.hideSubChannels).thenReturn(MutableStateFlow(false))
        Mockito.`when`(settings.epgColumnCount).thenReturn(MutableStateFlow("7"))
        Mockito.`when`(settings.epgFontSizeScale).thenReturn(MutableStateFlow("1.0"))
        Mockito.`when`(settings.epgVisibleHours).thenReturn(MutableStateFlow("6"))
        compose.setContent {
            rootAndroidView.set(LocalView.current)
            effectParentJob.set(currentComposer.applyCoroutineContext[Job])
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                KomorebiTheme {
                    val screenState = uiState.value
                    SideEffect { onStateCommitted(screenState) }
                    ModernEpgCanvasEngine_Smooth(
                        uiState = screenState,
                        logoUrls = emptyList(),
                        topTabFocusRequester = FocusRequester(),
                        headerFocusRequester = FocusRequester(),
                        jumpButtonFocusRequester = FocusRequester(),
                        gridFocusRequester = gridFocus,
                        onProgramSelected = onSelection,
                        onEpgJumpMenuStateChanged = {},
                        currentType = "GR",
                        onTypeChanged = {},
                        availableTypes = listOf("GR"),
                        onUpdateTargetTime = {},
                        onRequestJumpToNow = {},
                        searchButtonFocusRequester = FocusRequester(),
                        onSearchClick = {},
                        timeFormat = "24H",
                        settingsViewModel = settings
                    )
                }
            }
        }
    }

    private fun drawRootBitmap(): Bitmap {
        return compose.runOnIdle {
            val v = requireNotNull(rootAndroidView.get())
            assertTrue("Android view must have been laid out", v.width > 0 && v.height > 0)
            Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { bitmap ->
                v.draw(Canvas(bitmap))
            }
        }
    }

    private fun emptySuccess() = EpgUiState.Success(
        data = emptyList(), logoUrls = emptyList(), mirakurunIp = "",
        mirakurunPort = "", targetTime = OffsetDateTime.parse("2030-01-02T04:00:00+09:00")
    )

    @Test
    fun emptySuccessfulEpgShowsExplicitNoScheduleMessage() {
        val state = mutableStateOf<EpgUiState>(emptySuccess())
        setContent(state)
        compose.onNodeWithText("番組表がありません").assertIsDisplayed()
        compose.onNodeWithText("番組表を取得できません").assertDoesNotExist()
    }

    @Test
    fun epgErrorShowsFailureMessageInsteadOfStaleEmptySuccess() {
        val state = mutableStateOf<EpgUiState>(EpgUiState.Error("injected offline"))
        setContent(state)
        compose.onNodeWithText("番組表を取得できません").assertIsDisplayed()
        compose.onNodeWithText("番組表がありません").assertDoesNotExist()
    }

    @Test
    fun loadingStateRemovesPreviousEmptySuccessOverlayImmediately() {
        val state = mutableStateOf<EpgUiState>(emptySuccess())
        setContent(state)
        compose.onNodeWithText("番組表がありません").assertIsDisplayed()
        compose.runOnIdle { state.value = EpgUiState.Loading }
        compose.onNodeWithText("番組表がありません").assertDoesNotExist()
        compose.onNodeWithText("番組表を取得できません").assertDoesNotExist()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertExists()
    }

    @Test
    fun errorAfterPopulatedEpgClearsOldFocusAndReplacesCanvas() {
        val now = OffsetDateTime.now()
        val channel = EpgChannel(
            id = "GR_FAIL", display_channel_id = "GR_FAIL", network_id = 1,
            service_id = 1, transport_stream_id = 2, remocon_id = 1,
            channel_number = "101", type = "GR", name = "Old EPG Channel",
            jikkyo_force = null, is_subchannel = false, is_radiochannel = false,
            is_watchable = true
        )
        val program = EpgProgram(
            id = "OLD_EVENT", channel_id = channel.id, network_id = 1,
            service_id = 1, event_id = 101, title = "Old selectable program",
            description = "", detail = null, start_time = now.minusMinutes(30).toString(),
            end_time = now.plusMinutes(30).toString(),
            duration = 3600, is_free = true, genres = emptyList(),
            video_type = null, audio_type = null, audio_sampling_rate = null
        )
        val loaded = EpgUiState.Success(
            data = listOf(EpgChannelWrapper(channel, listOf(program))),
            logoUrls = emptyList(), mirakurunIp = "", mirakurunPort = "", targetTime = now
        )
        val state = mutableStateOf<EpgUiState>(loaded)
        val focus = FocusRequester()
        val selections = AtomicInteger(0)
        setContent(state, focus) { if (it.id == program.id) selections.incrementAndGet() }
        compose.runOnIdle { focus.requestFocus() }
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitUntil(10_000L) { selections.get() > 0 }
        val before = selections.get()
        compose.runOnIdle { state.value = EpgUiState.Error("network rejected") }
        compose.onNodeWithText("番組表を取得できません").assertIsDisplayed()
        compose.onNodeWithText("Old selectable program").assertDoesNotExist()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        assertEquals("Error must make the former focused EPG cell inert", before, selections.get())
    }

    @Test
    fun loadingAfterPopulatedEpgClearsOldFocusedProgramSelection() {
        val now = OffsetDateTime.now()
        val channel = EpgChannel(
            id = "GR_TEST", display_channel_id = "GR_TEST",
            network_id = 1, service_id = 1, transport_stream_id = 2,
            remocon_id = 1, channel_number = "101", type = "GR",
            name = "Test Channel", jikkyo_force = null,
            is_subchannel = false, is_radiochannel = false, is_watchable = true
        )
        val program = EpgProgram(
            id = "EPG_EVENT_01", channel_id = channel.id,
            network_id = 1, service_id = 1, event_id = 101,
            title = "Actual selectable program", description = "",
            detail = null, start_time = now.minusMinutes(30).toString(),
            end_time = now.plusMinutes(30).toString(),
            duration = 3600, is_free = true, genres = emptyList(),
            video_type = null, audio_type = null, audio_sampling_rate = null
        )
        val loaded = EpgUiState.Success(
            data = listOf(EpgChannelWrapper(channel, listOf(program))),
            logoUrls = emptyList(), mirakurunIp = "", mirakurunPort = "",
            targetTime = now
        )
        val state = mutableStateOf<EpgUiState>(loaded)
        val requestedFocus = FocusRequester()
        val selections = AtomicInteger(0)
        setContent(state, requestedFocus) {
            if (it.id == program.id) selections.incrementAndGet()
        }
        compose.waitForIdle()
        compose.runOnIdle { requestedFocus.requestFocus() }
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitUntil(10_000L) { selections.get() > 0 }
        val before = selections.get()

        compose.runOnIdle { state.value = EpgUiState.Loading }
        compose.waitForIdle()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        assertEquals(
            "Loading must clear the focused program, not merely hide old drawing",
            before, selections.get()
        )
    }


    @Test
    fun opaqueLoadingBackgroundMatchesErrorBackgroundOverPopulatedCanvas() {
        val now = OffsetDateTime.now()
        val channel = EpgChannel(
            id = "GR_OPAQUE", display_channel_id = "GR_OPAQUE",
            network_id = 1, service_id = 2, transport_stream_id = 3,
            remocon_id = 1, channel_number = "101", type = "GR",
            name = "Opaque check", jikkyo_force = null,
            is_subchannel = false, is_radiochannel = false, is_watchable = true
        )
        val program = EpgProgram(
            id = "OPAQUE_PROGRAM", channel_id = channel.id,
            network_id = 1, service_id = 2, event_id = 301,
            title = "Previously rendered show", description = "old",
            detail = null, start_time = now.minusMinutes(15).toString(),
            end_time = now.plusMinutes(45).toString(),
            duration = 3600, is_free = true, genres = null,
            video_type = null, audio_type = null, audio_sampling_rate = null
        )
        fun success(programs: List<EpgProgram>) = EpgUiState.Success(
            data = listOf(EpgChannelWrapper(channel, programs)),
            logoUrls = emptyList(), mirakurunIp = "", mirakurunPort = "", targetTime = now
        )
        val state = mutableStateOf<EpgUiState>(success(listOf(program)))
        setContent(state)
        compose.waitForIdle()
        val populated = drawRootBitmap()

        // A Success view without the real program is the independent oracle
        // for which pixels are ACTUALLY painted by the program, rather than
        // guessing vertical positions while the grid scrolls to current time.
        // An empty channel still has size=1 and hits EpgState's date/type
        // cache. First clear via zero channels, then rebuild a one-channel
        // programless Success to preserve geometry without reusing old cells.
        compose.runOnIdle { state.value = emptySuccess() }
        compose.waitForIdle()
        compose.runOnIdle { state.value = success(emptyList()) }
        compose.waitForIdle()
        val withoutProgram = drawRootBitmap()
        assertEquals(populated.width, withoutProgram.width)
        assertEquals(populated.height, withoutProgram.height)

        val programPixels = mutableListOf<Pair<Int, Int>>()
        val firstColumnStart = (populated.width * 0.05f).toInt()
        val firstColumnEnd = (populated.width * 0.19f).toInt()
        for (y in (populated.height * 0.18f).toInt() until (populated.height * 0.95f).toInt() step 5) {
            for (x in firstColumnStart until firstColumnEnd step 5) {
                if (populated.getPixel(x, y) != withoutProgram.getPixel(x, y)) {
                    programPixels.add(x to y)
                }
            }
        }
        assertTrue(
            "Success with the actual program must differ visibly from Success without it in the first column",
            programPixels.size >= 10
        )
        // Use the same actual program-affected coordinates, never a guessed
        // fraction of the image that may land in a filler 'no program' cell.
        compose.runOnIdle { state.value = EpgUiState.Loading }
        compose.waitForIdle()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertExists()
        val loadingAfterEmpty = drawRootBitmap()
        compose.runOnIdle { state.value = success(listOf(program)) }
        compose.waitForIdle()
        compose.runOnIdle { state.value = EpgUiState.Loading }
        compose.waitForIdle()
        val loadingAfterProgram = drawRootBitmap()

        // Return to populated Success before directly entering Error.
        compose.runOnIdle { state.value = success(listOf(program)) }
        compose.waitForIdle()
        compose.runOnIdle { state.value = EpgUiState.Error("failed") }
        compose.waitForIdle()
        val errorAfterProgram = drawRootBitmap()
        compose.runOnIdle { state.value = emptySuccess() }
        compose.waitForIdle()
        compose.runOnIdle { state.value = success(emptyList()) }
        compose.waitForIdle()
        compose.runOnIdle { state.value = EpgUiState.Error("failed") }
        compose.waitForIdle()
        val errorAfterEmpty = drawRootBitmap()

        for ((x, y) in programPixels) {
            assertEquals(
                "Loading must hide the program at verified program pixel $x,$y",
                loadingAfterEmpty.getPixel(x, y), loadingAfterProgram.getPixel(x, y)
            )
            assertEquals(
                "Error must hide the program at verified program pixel $x,$y",
                errorAfterEmpty.getPixel(x, y), errorAfterProgram.getPixel(x, y)
            )
        }
    }


    @Test
    fun cancelledRealCanvasConversionCannotRepaintOrReuseOldProgramsAfterLoading() {
        val now = OffsetDateTime.parse("2030-01-04T18:30:00+09:00")
        val channel = EpgChannel(
            id = "GR_CANCEL", display_channel_id = "GR_CANCEL", network_id = 1,
            service_id = 1, transport_stream_id = 2, remocon_id = 1,
            channel_number = "101", type = "GR", name = "Conversion owner",
            jikkyo_force = null, is_subchannel = false, is_radiochannel = false,
            is_watchable = true
        )
        fun program(id: String) = EpgProgram(
            id = id, channel_id = channel.id, network_id = 1, service_id = 1,
            event_id = if (id == "OLD") 101 else 102,
            title = if (id == "OLD") "Former owner programme" else "Current owner programme",
            description = "", detail = null, start_time = now.minusMinutes(20).toString(),
            end_time = now.plusMinutes(40).toString(), duration = 3600,
            is_free = true, genres = null, video_type = null,
            audio_type = null, audio_sampling_rate = null
        )
        val old = Mockito.spy(program("OLD"))
        val state = mutableStateOf<EpgUiState>(EpgUiState.Loading)
        val enteredConversion = CountDownLatch(1)
        val successCommitted = CountDownLatch(1)
        val loadingCommitted = CountDownLatch(1)
        val releaseConversion = CountDownLatch(1)
        Mockito.doAnswer {
            enteredConversion.countDown()
            check(releaseConversion.await(15, TimeUnit.SECONDS)) {
                "Old conversion was not released"
            }
            it.callRealMethod()
        }.`when`(old).start_time
        fun success(p: EpgProgram) = EpgUiState.Success(
            data = listOf(EpgChannelWrapper(channel, listOf(p))),
            logoUrls = emptyList(), mirakurunIp = "", mirakurunPort = "",
            targetTime = now
        )
        val selection = AtomicReference<String?>()
        val focus = FocusRequester()
        try {
            setContent(
                state, focus,
                onSelection = { selection.set(it.id) },
                onStateCommitted = { applied ->
                    if (applied is EpgUiState.Success) successCommitted.countDown()
                    if (applied is EpgUiState.Loading && successCommitted.count == 0L)
                        loadingCommitted.countDown()
                }
            )
            compose.waitForIdle()
            // Observe the real composition's effect parent. LaunchedEffect
            // children are tracked before Success, so an old in-flight job
            // cannot be confused with a newly launched Loading effect.
            val effectParent = requireNotNull(effectParentJob.get()) {
                "Compose effect parent job was not exposed"
            }
            val beforeSuccess = effectParent.children.toSet()
            compose.runOnIdle { state.value = success(old) }
            compose.waitForIdle()
            assertEquals("Success did not commit", 0L, successCommitted.count)
            compose.waitUntil(10_000L) { enteredConversion.count == 0L }
            val successJobs = effectParent.children.filter {
                it !in beforeSuccess && it.isActive
            }.toList()
            // EpgState.updateData() is called in the production LaunchedEffect;
            // it enters withContext(Default) and launches async channel work.
            // The blocked program getter runs in that async grandchild. A
            // generic cancelled sibling effect is NOT evidence of completion.
            val conversionOwners = successJobs.filter { effect ->
                effect.children.any { converter ->
                    converter.isActive && converter.children.any { worker -> worker.isActive }
                }
            }
            assertEquals(
                "blocked getter must identify exactly one structured EPG conversion owner",
                1, conversionOwners.size
            )
            val oldConversionJob = conversionOwners.single()
            assertTrue("EPG conversion owner must still be active while getter waits",
                oldConversionJob.isActive)

            compose.runOnIdle { state.value = EpgUiState.Loading }
            compose.waitForIdle()
            assertEquals("Loading did not commit", 0L, loadingCommitted.count)
            assertTrue(
                "the actual EPG conversion owner must be cancelled before release",
                oldConversionJob.isCancelled
            )
            assertFalse(
                "blocked getter must prevent the cancelled conversion from finishing early",
                oldConversionJob.isCompleted
            )
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertExists()
            releaseConversion.countDown()
            // Compose test scheduler permits Main cancellation cleanup. Join the
            // identified owner, not an arbitrary cancelled sibling effect.
            compose.waitUntil(10_000L) { oldConversionJob.isCompleted }
            assertTrue("old EPG conversion must finish before stale-data assertions",
                oldConversionJob.isCompleted)
            compose.waitForIdle()
            // A former programme must not be selectable while Loading is displayed.
            compose.runOnIdle { focus.requestFocus() }
            compose.onRoot().performKeyInput { pressKey(Key.Enter) }
            assertEquals("stale cancelled conversion must remain unselectable", null, selection.get())

            // Same channel/date/type and the same number of programmes: if a
            // stale conversion filled the old EpgState cache, the new Success
            // would incorrectly reuse the former programme.
            compose.runOnIdle { state.value = success(program("NEW")) }
            compose.waitForIdle()
            compose.runOnIdle { focus.requestFocus() }
            compose.onRoot().performKeyInput { pressKey(Key.Enter) }
            compose.waitUntil(10_000L) { selection.get() != null }
            assertEquals("new Success must not reuse the cancelled old cache", "NEW", selection.get())
        } finally {
            releaseConversion.countDown()
        }
    }

}
