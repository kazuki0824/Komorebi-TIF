package com.beeregg2001.komorebi.regression

import androidx.lifecycle.viewModelScope
import com.beeregg2001.komorebi.data.SettingsRepository
import com.beeregg2001.komorebi.data.model.ChannelApiResponse
import com.beeregg2001.komorebi.data.model.Channel
import com.beeregg2001.komorebi.data.model.BackendConfig
import com.beeregg2001.komorebi.data.model.StreamEncoding
import com.beeregg2001.komorebi.data.model.StreamQuality
import com.beeregg2001.komorebi.data.model.StreamSource
import com.beeregg2001.komorebi.ui.live.LivePlayerViewModel
import com.beeregg2001.komorebi.util.TsReadExDataSourceFactory
import com.beeregg2001.komorebi.data.model.RecordedProgram
import com.beeregg2001.komorebi.data.model.RecordedVideo
import com.beeregg2001.komorebi.data.local.entity.WatchHistoryEntity
import com.beeregg2001.komorebi.data.repository.LiveProvider
import com.beeregg2001.komorebi.data.repository.RecordProvider
import com.beeregg2001.komorebi.data.repository.WatchHistoryRepository
import com.beeregg2001.komorebi.viewmodel.ChannelViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Tests real ChannelViewModel fetch and backend-switch error handling.
 * The mocked provider models the upstream network response; no live tuner required.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChannelViewModelRegressionTest {
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun settings(backend: MutableStateFlow<String>): SettingsRepository {
        val result = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(result.backendType).thenReturn(backend)
        Mockito.`when`(result.hideSubChannels).thenReturn(flowOf(false))
        return result
    }

    private fun viewModel(live: LiveProvider, backend: MutableStateFlow<String>) =
        ChannelViewModel(
            live, Mockito.mock(RecordProvider::class.java),
            Mockito.mock(WatchHistoryRepository::class.java), settings(backend)
        )

    private fun fetchJob(vm: ChannelViewModel): Job =
        ChannelViewModel::class.java.getDeclaredField("fetchJob").let { field ->
            field.isAccessible = true
            field.get(vm) as Job
        }

    private suspend fun awaitObservedBackend(vm: ChannelViewModel, backend: String) {
        val field = ChannelViewModel::class.java.getDeclaredField("observedBackend")
        field.isAccessible = true
        withTimeout(10_000L) {
            while (field.get(vm) != backend) kotlinx.coroutines.delay(10L)
        }
    }

    @Test
    fun successfulEmptyChannelListIsNotMisclassifiedAsConnectionFailure() = runBlocking {
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val backend = MutableStateFlow("KONOMITV")
        val vm = viewModel(live, backend)
        try {
            vm.fetchChannels(force = true)
            withTimeout(10_000L) { vm.isLoading.first { !it } }
            Mockito.verify(live, Mockito.atLeastOnce()).getChannels()
            assertFalse(vm.connectionError.value)
            assertTrue(vm.groupedChannels.value.isEmpty())
            assertTrue(vm.liveRows.value.isEmpty())
        } finally {
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun changingBackendClearsPreviousTransportFailureAndAcceptsNewEmptyResult() = runBlocking {
        val live = Mockito.mock(LiveProvider::class.java)
        val shouldFail = AtomicBoolean(true)
        val successfulRequests = AtomicInteger()
        Mockito.doAnswer {
            if (shouldFail.get()) throw IllegalStateException("old backend unavailable")
            successfulRequests.incrementAndGet()
            ChannelApiResponse()
        }.`when`(live).getChannels()

        val backend = MutableStateFlow("KONOMITV")
        val vm = viewModel(live, backend)
        try {
            vm.fetchChannels(force = true)
            withTimeout(10_000L) { vm.connectionError.first { it } }
            shouldFail.set(false)
            backend.value = "EDCB"
            withTimeout(10_000L) { vm.isLoading.first { !it } }
            assertEquals(1, successfulRequests.get())
            assertFalse(vm.connectionError.value)
            assertTrue(vm.groupedChannels.value.isEmpty())
        } finally {
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }
    @Test
    fun nonForcedFetchIsRejectedWhileAnActiveFetchJobAlreadyExists() = runBlocking {
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val vm = viewModel(live, MutableStateFlow("KONOMITV"))
        vm.stopPolling()
        val field = ChannelViewModel::class.java.getDeclaredField("fetchJob")
        field.isAccessible = true
        // Inject an active request at the exact production guard boundary.
        // Unlike timing-based latches, this cannot race with startup polling.
        val activeRequest = kotlinx.coroutines.Job()
        try {
            Mockito.clearInvocations(live)
            field.set(vm, activeRequest)
            vm.fetchChannels(force = false)
            vm.fetchChannels(force = false)
            assertSame("non-forced calls must not replace the active request", activeRequest, field.get(vm))
            Mockito.verifyNoInteractions(live)
        } finally {
            activeRequest.cancel()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun backendChangeWhileOldFetchBlockedRejectsOldBackendTransportFailure() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val live = Mockito.mock(LiveProvider::class.java)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val backend = MutableStateFlow("KONOMITV")
        val vm = viewModel(live, backend)
        vm.stopPolling()
        awaitObservedBackend(vm, "KONOMITV")
        Mockito.doAnswer {
            if (calls.incrementAndGet() == 1) {
                started.countDown()
                check(release.await(15, TimeUnit.SECONDS))
                throw IllegalStateException("obsolete backend error")
            }
            ChannelApiResponse(terrestrial = listOf(networkChannel("new-edcb-101")))
        }.`when`(live).getChannels()
        try {
            vm.fetchChannels(force = true)
            val oldRequest = fetchJob(vm)
            assertTrue("old provider request never started", started.await(15, TimeUnit.SECONDS))
            backend.value = "EDCB"
            withTimeout(10_000L) {
                vm.groupedChannels.first { it["GR"]?.singleOrNull()?.id == "new-edcb-101" }
            }
            release.countDown()
            withTimeout(10_000L) { oldRequest.join() }
            withTimeout(10_000L) { vm.isLoading.first { !it } }
            assertFalse("old provider failure cannot contaminate new backend", vm.connectionError.value)
            assertEquals("new-edcb-101", vm.groupedChannels.value["GR"]?.single()?.id)
        } finally {
            release.countDown()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun fetchedChannelRetainsOriginalTransportStreamIdWithoutReconstructingIdentity() = runBlocking {
        val input = Channel(
            id = "edcb_1234_4660_5678", displayChannelId = "101",
            name = "Transport stream fixture", channelNumber = "101",
            networkId = 1234L, serviceId = 5678L, transportStreamId = 0x1234L,
            type = "GR", isWatchable = true, isDisplay = true,
            programPresent = null, programFollowing = null, remocon_Id = 1
        )
        // ネイティブ再生を起動せず、製品の再生URL生成処理に取得後の局情報を渡す。
        val player = Mockito.mock(LivePlayerViewModel::class.java)
        val factory = Mockito.mock(TsReadExDataSourceFactory::class.java)
        val buildUrl = LivePlayerViewModel::class.java.getDeclaredMethod(
            "buildStreamUrl", Channel::class.java, StreamSource::class.java,
            StreamQuality::class.java, StreamEncoding::class.java,
            BackendConfig::class.java, TsReadExDataSourceFactory::class.java, Map::class.java
        ).apply { isAccessible = true }

        // EDCB形式のIDと、別バックエンドの局情報からEDCB直接再生する経路を区別する。
        for ((backend, original) in listOf(
            "EDCB" to input,
            "KONOMITV" to input.copy(id = "NID1234-SID5678", displayChannelId = "gr101")
        )) {
            val live = Mockito.mock(LiveProvider::class.java)
            Mockito.doReturn(ChannelApiResponse(terrestrial = listOf(original)))
                .`when`(live).getChannels()
            val vm = viewModel(live, MutableStateFlow(backend))
            try {
                vm.stopPolling()
                vm.fetchChannels(force = true)
                val channel = withTimeout(10_000L) {
                    vm.groupedChannels.first { it["GR"]?.isNotEmpty() == true }.getValue("GR").single()
                }
                assertEquals(original.id, channel.id)
                assertEquals(0x1234L, channel.transportStreamId)
                assertEquals(1234L, channel.networkId)
                assertEquals(5678L, channel.serviceId)
                assertEquals(
                    "edcb://127.0.0.1:4510/live?onid=1234&tsid=4660&sid=5678",
                    buildUrl.invoke(player, channel, StreamSource.EDCB,
                        StreamQuality("原画質", "original", true), StreamEncoding.fromValue("h264"),
                        BackendConfig.Edcb("127.0.0.1", "4510"), factory, emptyMap<String, String>())
                )
            } finally {
                vm.stopPolling()
                vm.viewModelScope.cancel()
            }
        }
    }

    private fun networkChannel(id: String) = Channel(
        id = id, displayChannelId = id, name = id, channelNumber = "101",
        networkId = 11L, serviceId = 55L, transportStreamId = 4L,
        type = "GR", isWatchable = true, isDisplay = true,
        programPresent = null, programFollowing = null, remocon_Id = 1
    )

    @Test
    fun oldSuccessfulFetchMustNotOverwriteNewBackendChannels() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val live = Mockito.mock(LiveProvider::class.java)
        val backend = MutableStateFlow("KONOMITV")
        val vm = viewModel(live, backend)
        vm.stopPolling()
        // The backend collector starts on Dispatchers.Default in this test.
        // Establish its actual initial observation before changing the backend;
        // otherwise "EDCB" may be the first value it sees, not a transition.
        awaitObservedBackend(vm, "KONOMITV")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        Mockito.doAnswer {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "old provider stalled" }
                ChannelApiResponse(terrestrial = listOf(networkChannel("old-kon-101")))
            } else ChannelApiResponse(terrestrial = listOf(networkChannel("new-edcb-101")))
        }.`when`(live).getChannels()
        try {
            vm.fetchChannels(force = true)
            val oldRequest = fetchJob(vm)
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            backend.value = "EDCB"
            withTimeout(10_000L) {
                vm.groupedChannels.first { it["GR"]?.singleOrNull()?.id == "new-edcb-101" }
            }
            release.countDown()
            withTimeout(10_000L) { oldRequest.join() }
            assertEquals("new-edcb-101", vm.groupedChannels.value["GR"]?.single()?.id)
            assertFalse(vm.connectionError.value)
            assertFalse(vm.isLoading.value)
        } finally {
            release.countDown()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun laterForcedFetchWinsEvenIfEarlierSuccessCompletesLast() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val live = Mockito.mock(LiveProvider::class.java)
        val vm = viewModel(live, MutableStateFlow("EDCB"))
        vm.stopPolling()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        Mockito.doAnswer {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
                ChannelApiResponse(terrestrial = listOf(networkChannel("older-request")))
            } else ChannelApiResponse(terrestrial = listOf(networkChannel("later-request")))
        }.`when`(live).getChannels()
        try {
            vm.fetchChannels(force = true)
            val oldRequest = fetchJob(vm)
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            vm.fetchChannels(force = true)
            withTimeout(10_000L) {
                vm.groupedChannels.first { it["GR"]?.singleOrNull()?.id == "later-request" }
            }
            release.countDown()
            withTimeout(10_000L) { oldRequest.join() }
            assertEquals("later-request", vm.groupedChannels.value["GR"]?.single()?.id)
            assertFalse(vm.isLoading.value)
        } finally {
            release.countDown()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun savedRecordingHistoryIsAssignedExplicitlyToCurrentBackend() = runBlocking {
        val history = Mockito.mock(WatchHistoryRepository::class.java)
        val backend = MutableStateFlow("EDCB")
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val vm = ChannelViewModel(
            live, Mockito.mock(RecordProvider::class.java),
            history, settings(backend)
        )
        val program = RecordedProgram(
            id = 77, title = "source-bound recording", description = "",
            startTime = "2030-01-01T00:00:00+09:00",
            endTime = "2030-01-01T01:00:00+09:00",
            duration = 3600.0, isPartiallyRecorded = false,
            recordedVideo = RecordedVideo(
                id = 77, status = "Recorded", filePath = "recorded.ts",
                recordingStartTime = "2030-01-01T00:00:00+09:00",
                recordingEndTime = "2030-01-01T01:00:00+09:00",
                duration = 3600.0, containerFormat = "ts",
                videoCodec = "H264", audioCodec = "AAC"
            )
        )
        try {
            vm.saveToHistory(program)
            Mockito.verify(history, Mockito.timeout(10_000L)).saveToLocalHistory(
                Mockito.argThat<WatchHistoryEntity> { it.id == 77 && it.title == "source-bound recording" }
                    ?: WatchHistoryEntity(0, "", "", null, "", "", 0.0, 0),
                Mockito.eq("EDCB") ?: "EDCB"
            )
        } finally {
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun backendChangeReplacesOldProgressUpdaterWithNewGenerationWorker() = runBlocking {
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val backend = MutableStateFlow("KONOMITV")
        val vm = viewModel(live, backend)
        val field = ChannelViewModel::class.java.getDeclaredField("progressUpdateJob")
        field.isAccessible = true
        try {
            vm.stopPolling()
            vm.startPolling()
            val old = field.get(vm) as kotlinx.coroutines.Job
            assertTrue(old.isActive)
            backend.value = "EDCB"
            val newJob = withTimeout(10_000L) {
                while (true) {
                    val current = field.get(vm) as kotlinx.coroutines.Job
                    if (current !== old) break
                    kotlinx.coroutines.delay(10L)
                }
                field.get(vm) as kotlinx.coroutines.Job
            }
            assertTrue("old backend progress updater must stop", old.isCancelled)
            assertTrue("new backend must have fresh progress updater", newJob.isActive)
        } finally {
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }


    @Test
    fun switchingBackendInvalidatesLogoCacheEvenWithIdenticalChannelId(): Unit = runBlocking {
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val backend = MutableStateFlow("KONOMITV")
        val url = java.util.concurrent.atomic.AtomicReference("https://old.example/logo.png")
        Mockito.doAnswer { url.get() }.`when`(live).getChannelLogoUrl("shared-101")
        val vm = viewModel(live, backend)
        try {
            vm.stopPolling()
            awaitObservedBackend(vm, "KONOMITV")
            assertEquals("https://old.example/logo.png", vm.getChannelLogoUrl("shared-101"))
            url.set("https://new.example/logo.png")
            backend.value = "EDCB"
            awaitObservedBackend(vm, "EDCB")
            assertEquals("https://new.example/logo.png", vm.getChannelLogoUrl("shared-101"))
            Mockito.verify(live, Mockito.times(2)).getChannelLogoUrl("shared-101")
        } finally {
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }


    @Test
    fun actualInitialPollingFetchCannotOverwriteLaterForcedChannelRequest() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val live = Mockito.mock(LiveProvider::class.java)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        Mockito.doAnswer {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
                ChannelApiResponse(terrestrial = listOf(networkChannel("stale-initial-poll")))
            } else {
                ChannelApiResponse(terrestrial = listOf(networkChannel("explicit-refresh")))
            }
        }.`when`(live).getChannels()
        // Production init starts the polling path; this is not a manual fetch mock.
        val vm = viewModel(live, MutableStateFlow("KONOMITV"))
        try {
            assertTrue("initial polling request must have reached provider", entered.await(15, TimeUnit.SECONDS))
            vm.fetchChannels(force = true)
            withTimeout(10_000L) {
                vm.groupedChannels.first {
                    it["GR"]?.singleOrNull()?.id == "explicit-refresh"
                }
            }
            release.countDown()
            withTimeout(10_000L) { vm.isLoading.first { !it } }
            assertEquals("explicit-refresh", vm.groupedChannels.value["GR"]?.single()?.id)
            assertFalse(vm.connectionError.value)
        } finally {
            release.countDown()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }


    @Test
    fun obsoleteFetchFinallyCannotClearLoadingWhileNewBackendFetchIsStillPending() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val live = Mockito.mock(LiveProvider::class.java)
        // Complete constructor-time polling before installing old/new request
        // latches; otherwise startup may consume the first mocked response.
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val backend = MutableStateFlow("KONOMITV")
        val vm = viewModel(live, backend)
        // The constructor's immediate request belongs to pollingJob, not
        // fetchJob. Cancel AND join that exact Job before replacing responses.
        val initialPolling = ChannelViewModel::class.java.getDeclaredField("pollingJob")
            .apply { isAccessible = true }.get(vm) as? Job
        vm.stopPolling()
        if (initialPolling != null) withTimeout(10_000L) { initialPolling.join() }
        awaitObservedBackend(vm, "KONOMITV")
        val initialFetch = ChannelViewModel::class.java.getDeclaredField("fetchJob")
            .apply { isAccessible = true }.get(vm) as? Job
        if (initialFetch != null) withTimeout(10_000L) { initialFetch.join() }
        Mockito.clearInvocations(live)

        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val newEntered = CountDownLatch(1)
        val newRelease = CountDownLatch(1)
        val calls = AtomicInteger()
        Mockito.doAnswer {
            when (calls.incrementAndGet()) {
                1 -> {
                    oldEntered.countDown()
                    check(oldRelease.await(15, TimeUnit.SECONDS))
                    throw IllegalStateException("obsolete fetch failed")
                }
                else -> {
                    newEntered.countDown()
                    check(newRelease.await(15, TimeUnit.SECONDS))
                    ChannelApiResponse(terrestrial = listOf(networkChannel("new-backend")))
                }
            }
        }.`when`(live).getChannels()
        try {
            vm.fetchChannels(force = true)
            val obsoleteJob = fetchJob(vm)
            assertTrue(oldEntered.await(15, TimeUnit.SECONDS))
            backend.value = "EDCB"
            assertTrue(newEntered.await(15, TimeUnit.SECONDS))
            assertTrue(vm.isLoading.value)
            oldRelease.countDown()
            withTimeout(25_000L) { obsoleteJob.join() }
            assertTrue("old finally cannot end latest loading", vm.isLoading.value)
            assertFalse("old failure cannot mark new request failed", vm.connectionError.value)
            newRelease.countDown()
            withTimeout(10_000L) { vm.isLoading.first { !it } }
            assertEquals("new-backend", vm.groupedChannels.value["GR"]?.single()?.id)
        } finally {
            oldRelease.countDown()
            newRelease.countDown()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }


    @Test
    fun switchingBackendHidesAlreadyDisplayedOldChannelsWhileNewProviderIsBlocked() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val backend = MutableStateFlow("KONOMITV")
        val vm = viewModel(live, backend)
        vm.stopPolling()
        awaitObservedBackend(vm, "KONOMITV")
        Mockito.doReturn(ChannelApiResponse(terrestrial = listOf(networkChannel("old-visible"))))
            .`when`(live).getChannels()
        vm.fetchChannels(force = true)
        withTimeout(10_000L) {
            vm.groupedChannels.first { it["GR"]?.singleOrNull()?.id == "old-visible" }
        }
        withTimeout(10_000L) {
            vm.liveRows.first { rows ->
                rows.flatMap { it.channels }.any { it.channel.id == "old-visible" }
            }
        }
        assertTrue("old channel must be visibly published before revocation",
            vm.liveRows.value.flatMap { it.channels }.any { it.channel.id == "old-visible" })
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        Mockito.doAnswer {
            started.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            ChannelApiResponse(terrestrial = listOf(networkChannel("new-visible")))
        }.`when`(live).getChannels()
        try {
            backend.value = "EDCB"
            assertTrue(started.await(15, TimeUnit.SECONDS))
            assertTrue(vm.groupedChannels.value.isEmpty())
            // liveRows is a derived StateFlow; its publication is asynchronous
            // to the backend observer. Await disappearance while the new
            // provider is still blocked, without relaxing the assertion.
            withTimeout(10_000L) { vm.liveRows.first { it.isEmpty() } }
            assertTrue(vm.liveRows.value.isEmpty())
            assertTrue(vm.isLoading.value)
            release.countDown()
            withTimeout(10_000L) {
                vm.groupedChannels.first { it["GR"]?.singleOrNull()?.id == "new-visible" }
            }
            // The list is published before the request's finally block resets loading.
            // Await the completed state rather than assuming synchronous ordering.
            withTimeout(10_000L) { vm.isLoading.first { !it } }
            assertFalse(vm.isLoading.value)
        } finally {
            release.countDown()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }


    @Test
    fun virtualMinutePollingFetchCannotOvertakeSubsequentExplicitRefresh(): Unit = runBlocking {
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val vm = viewModel(live, MutableStateFlow("KONOMITV"))
        vm.stopPolling()
        val lastFetch = ChannelViewModel::class.java.getDeclaredField("lastFetchedTimeMillis")
            .apply { isAccessible = true }
        lastFetch.setLong(vm, System.currentTimeMillis())
        val entered = java.util.concurrent.atomic.AtomicReference<Continuation<ChannelApiResponse>?>()
        val calls = AtomicInteger()
        val nextPeriodic = AtomicReference<Continuation<ChannelApiResponse>?>()
        Mockito.doAnswer { invocation ->
            when (calls.incrementAndGet()) {
                1 -> {
                    @Suppress("UNCHECKED_CAST")
                    entered.set(invocation.rawArguments.last() as Continuation<ChannelApiResponse>)
                    COROUTINE_SUSPENDED
                }
                2 -> ChannelApiResponse(terrestrial = listOf(networkChannel("explicit-latest")))
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    nextPeriodic.set(invocation.rawArguments.last() as Continuation<ChannelApiResponse>)
                    COROUTINE_SUSPENDED
                }
            }
        }.`when`(live).getChannels()
        try {
            vm.startPolling()
            testDispatcher.scheduler.advanceTimeBy(62_000L)
            testDispatcher.scheduler.runCurrent()
            withTimeout(10_000L) {
                while (entered.get() == null) kotlinx.coroutines.delay(10L)
            }
            vm.fetchChannels(force = true)
            withTimeout(10_000L) {
                vm.groupedChannels.first { it["GR"]?.singleOrNull()?.id == "explicit-latest" }
            }
            // Observing published rows is NOT the end of fetchJob. Periodic
            // fetch checks fetchJob.isActive; join it before advancing to the
            // next tick or the tick may legitimately be skipped.
            withTimeout(10_000L) { fetchJob(vm).join() }
            entered.get()!!.resume(
                ChannelApiResponse(terrestrial = listOf(networkChannel("obsolete-poll")))
            )
            // The old periodic fetch returns through Dispatchers.Default,
            // which is NOT owned by this virtual scheduler. A single jump of
            // 62 seconds can happen before the polling loop registers its
            // next delay. Advance in bounded intervals and yield to Default
            // until the real second periodic call has entered the provider.
            withTimeout(15_000L) {
                while (nextPeriodic.get() == null) {
                    testDispatcher.scheduler.advanceTimeBy(10_000L)
                    testDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.delay(10L)
                }
            }
            assertEquals("stale first periodic response must not overwrite explicit result",
                "explicit-latest", vm.groupedChannels.value["GR"]?.single()?.id)
            assertFalse(vm.connectionError.value)
            nextPeriodic.get()!!.resume(
                ChannelApiResponse(terrestrial = listOf(networkChannel("explicit-latest")))
            )
            withTimeout(10_000L) { vm.isLoading.first { !it } }
        } finally {
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }


    @Test
    fun inFlightProgressRecalculationFromOldBackendCannotRepaintNewRows() = runBlocking {
        val now = java.time.OffsetDateTime.now()
        val oldProgram = Mockito.spy(com.beeregg2001.komorebi.data.model.Program(
            id = "old-epg", title = "old current show", description = "", detail = null,
            startTime = now.minusMinutes(10).toString(),
            endTime = now.plusMinutes(50).toString(), duration = 3600,
            genres = null, videoResolution = null
        ))
        val block = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Mockito.doAnswer {
            if (block.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
            }
            it.callRealMethod()
        }.`when`(oldProgram).startTime
        val old = networkChannel("old-row").copy(programPresent = oldProgram)
        val newProgram = Mockito.spy(com.beeregg2001.komorebi.data.model.Program(
            id = "new-epg", title = "new current show", description = "", detail = null,
            startTime = now.minusMinutes(3).toString(),
            endTime = now.plusMinutes(57).toString(), duration = 3600,
            genres = null, videoResolution = null
        ))
        val newTickEntered = CountDownLatch(1)
        val newTickActive = AtomicBoolean(false)
        Mockito.doAnswer {
            if (newTickActive.get()) newTickEntered.countDown()
            it.callRealMethod()
        }.`when`(newProgram).startTime
        val latest = networkChannel("new-row").copy(programPresent = newProgram)
        val backend = MutableStateFlow("KONOMITV")
        val live = Mockito.mock(LiveProvider::class.java)
        val oldBackendFetches = AtomicInteger()
        val newBackendFetchStarted = CountDownLatch(1)
        Mockito.doAnswer {
            if (backend.value == "KONOMITV") {
                oldBackendFetches.incrementAndGet()
                ChannelApiResponse(terrestrial = listOf(old))
            } else {
                newBackendFetchStarted.countDown()
                ChannelApiResponse(terrestrial = listOf(latest))
            }
        }.`when`(live).getChannels()
        val vm = viewModel(live, backend)
        try {
            withTimeout(10_000L) {
                vm.groupedChannels.first { it["GR"]?.singleOrNull()?.id == "old-row" }
            }
            withTimeout(10_000L) {
                vm.liveRows.first { it.flatMap { row -> row.channels }.any { it.channel.id == "old-row" } }
            }
            // The initial polling response does not prove the backend watcher
            // has consumed its first value. Switching earlier would be
            // mistaken for the watcher initialization, suppressing refetch.
            awaitObservedBackend(vm, "KONOMITV")
            // Stop only the normal channel poller while advancing the
            // 15-second virtual progress tick. The next minute-boundary
            // poll is wall-clock aligned and can otherwise enter this interval.
            // Preserve progressUpdateJob: it is the actual stale writer
            // whose cancellation/ownership we are testing.
            val pollingField = ChannelViewModel::class.java.getDeclaredField("pollingJob")
                .apply { isAccessible = true }
            (pollingField.get(vm) as? Job)?.cancelAndJoin()
            val progressField = ChannelViewModel::class.java.getDeclaredField("progressUpdateJob")
                .apply { isAccessible = true }
            val oldProgressJob = progressField.get(vm) as Job
            val oldFetchesBeforeProgressTick = oldBackendFetches.get()
            block.set(true)
            testDispatcher.scheduler.advanceTimeBy(15_010L)
            testDispatcher.scheduler.runCurrent()
            assertTrue("production progress updater did not recalculate old row",
                entered.await(15, TimeUnit.SECONDS))
            assertTrue("blocked parsing must belong to the old progress-update coroutine",
                oldProgressJob.children.any { it.isActive })
            assertEquals("no polling request may consume the old getter gate",
                oldFetchesBeforeProgressTick, oldBackendFetches.get())
            // Restore polling just before switching so the production watcher
            // sees wasPolling=true and starts the replacement progress updater.
            // Make the new poller non-stale to prevent an immediate old fetch.
            ChannelViewModel::class.java.getDeclaredField("lastFetchedTimeMillis")
                .apply { isAccessible = true }
                .setLong(vm, System.currentTimeMillis())
            vm.startPolling()
            backend.value = "EDCB"
            awaitObservedBackend(vm, "EDCB")
            assertTrue("switch must start a new-backend provider request",
                newBackendFetchStarted.await(15, TimeUnit.SECONDS))
            withTimeout(10_000L) {
                vm.liveRows.first { it.flatMap { row -> row.channels }.any { it.channel.id == "new-row" } }
            }
            release.countDown()
            withTimeout(10_000L) { oldProgressJob.join() }
            assertTrue(oldProgressJob.isCancelled)
            assertEquals("new-row", vm.liveRows.value.single().channels.single().channel.id)
            val replacementJob = progressField.get(vm) as Job
            assertNotSame(oldProgressJob, replacementJob)
            assertTrue(replacementJob.isActive)
            // Cancel ONLY channel-list polling, not the progress updater:
            // subsequent newProgram getter calls can then originate only
            // from the production progress-update Job, not a fetch/rebuild.
            (pollingField.get(vm) as? Job)?.cancelAndJoin()
            withTimeout(10_000L) { fetchJob(vm).join() }
            assertTrue("progress updater must remain active after polling stops",
                replacementJob.isActive)
            // Separate the initial build's parsing from the subsequent
            // periodic update. Any read below is therefore from the new tick.
            Mockito.clearInvocations(newProgram)
            newTickActive.set(true)
            testDispatcher.scheduler.advanceTimeBy(30_050L)
            testDispatcher.scheduler.runCurrent()
            assertTrue("new backend progress updater must reach the actual new program getter",
                newTickEntered.await(15, TimeUnit.SECONDS))
            Mockito.verify(newProgram, Mockito.atLeastOnce()).startTime
            assertEquals("new-row", vm.liveRows.value.single().channels.single().channel.id)
        } finally {
            release.countDown()
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }


    @Test
    fun sameBackendObsoleteFailureCannotClearLoadingOrSetErrorForLaterForcedFetch() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val vm = viewModel(live, MutableStateFlow("EDCB"))
        vm.stopPolling()
        awaitObservedBackend(vm, "EDCB")
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val newEntered = CountDownLatch(1)
        val newRelease = CountDownLatch(1)
        val calls = AtomicInteger()
        Mockito.doAnswer {
            if (calls.incrementAndGet() == 1) {
                oldEntered.countDown()
                check(oldRelease.await(15, TimeUnit.SECONDS))
                throw IllegalStateException("old forced call failed")
            }
            newEntered.countDown()
            check(newRelease.await(15, TimeUnit.SECONDS))
            ChannelApiResponse(terrestrial = listOf(networkChannel("new-forced-result")))
        }.`when`(live).getChannels()
        try {
            vm.fetchChannels(force = true)
            val oldJob = fetchJob(vm)
            assertTrue(oldEntered.await(15, TimeUnit.SECONDS))
            vm.fetchChannels(force = true)
            assertTrue(newEntered.await(15, TimeUnit.SECONDS))
            oldRelease.countDown()
            withTimeout(10_000L) { oldJob.join() }
            assertTrue("older finally may not clear latest loading", vm.isLoading.value)
            assertFalse("older failure may not set current error", vm.connectionError.value)
            newRelease.countDown()
            withTimeout(10_000L) { vm.isLoading.first { !it } }
            assertEquals("new-forced-result", vm.groupedChannels.value["GR"]?.single()?.id)
        } finally {
            oldRelease.countDown(); newRelease.countDown()
            vm.stopPolling(); vm.viewModelScope.cancel()
        }
    }


    @Test
    fun periodicTickDoesNotStartSecondRequestWhileExplicitFetchIsSuspended(): Unit = runBlocking {
        val live = Mockito.mock(LiveProvider::class.java)
        Mockito.doReturn(ChannelApiResponse()).`when`(live).getChannels()
        val vm = viewModel(live, MutableStateFlow("EDCB"))
        vm.stopPolling()
        val fetchedAt = ChannelViewModel::class.java.getDeclaredField("lastFetchedTimeMillis")
            .apply { isAccessible = true }
        fetchedAt.setLong(vm, System.currentTimeMillis())
        val pending = AtomicReference<Continuation<ChannelApiResponse>?>()
        val count = AtomicInteger()
        Mockito.doAnswer { invocation ->
            count.incrementAndGet()
            @Suppress("UNCHECKED_CAST")
            pending.set(invocation.rawArguments.last() as Continuation<ChannelApiResponse>)
            COROUTINE_SUSPENDED
        }.`when`(live).getChannels()
        try {
            vm.fetchChannels(force = true)
            withTimeout(10_000L) {
                while (pending.get() == null) kotlinx.coroutines.delay(10L)
            }
            val job = fetchJob(vm)
            assertTrue(job.isActive)
            vm.startPolling()
            testDispatcher.scheduler.advanceTimeBy(62_000L)
            testDispatcher.scheduler.runCurrent()
            assertEquals("periodic request must not overtake active explicit request", 1, count.get())
            pending.get()!!.resume(
                ChannelApiResponse(terrestrial = listOf(networkChannel("explicit-owner")))
            )
            withTimeout(10_000L) { job.join() }
            assertEquals("explicit-owner", vm.groupedChannels.value["GR"]?.single()?.id)
            assertFalse(vm.isLoading.value)
        } finally {
            vm.stopPolling()
            vm.viewModelScope.cancel()
        }
    }

}
