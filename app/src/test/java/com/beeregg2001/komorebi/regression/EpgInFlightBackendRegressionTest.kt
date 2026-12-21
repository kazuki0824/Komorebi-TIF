package com.beeregg2001.komorebi.regression

import android.content.Context
import com.beeregg2001.komorebi.data.local.entity.EpgCacheEntity
import androidx.test.core.app.ApplicationProvider
import com.beeregg2001.komorebi.data.SettingsRepository
import com.beeregg2001.komorebi.data.local.dao.EpgCacheDao
import com.beeregg2001.komorebi.data.model.EpgChannelWrapper
import com.beeregg2001.komorebi.data.repository.DtvProviderProxy
import com.beeregg2001.komorebi.data.repository.EpgRepository
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.OffsetDateTime
import java.io.File
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises real EPG repository generation checks while the selected backend changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EpgInFlightBackendRegressionTest {
    // Reopening the file skips the provider only when a program starts over 24 hours ahead.
    private val start = OffsetDateTime.now().plusDays(2).withNano(0)
    private val end = start.plusDays(1)
    private val programs = listOf(epgFixture("konomi", "Original EPG program", start))

    private data class Fixture(
        val repo: EpgRepository,
        val backend: MutableStateFlow<String>,
        val enteredProvider: CountDownLatch,
        val releaseProvider: CountDownLatch,
        val dao: EpgCacheDao,
        val cacheFile: File
    )

    private fun fixture(): Fixture = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val enteredProvider = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val startStr = start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endStr = end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        Mockito.doAnswer {
            enteredProvider.countDown()
            check(releaseProvider.await(15, TimeUnit.SECONDS)) { "test release timed out" }
            programs
        }.`when`(provider).getEpgProgramsForBackend("KONOMITV", startStr, endStr, "GR")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dao = Mockito.mock(EpgCacheDao::class.java)
        val cacheFile = File(context.cacheDir, "epg_cache_KONOMITV_GR.json.gz")
        cacheFile.delete()
        val repo = EpgRepository(context, provider, dao, Gson(), settings)
        Fixture(repo, backend, enteredProvider, releaseProvider, dao, cacheFile)
    }

    @Suppress("UNCHECKED_CAST")
    private fun memoryCache(repo: EpgRepository): Map<String, List<EpgChannelWrapper>> {
        val field = EpgRepository::class.java.getDeclaredField("memoryCache")
        field.isAccessible = true
        return field.get(repo) as ConcurrentHashMap<String, List<EpgChannelWrapper>>
    }

    @Test
    fun streamDoesNotPublishResultFromPreviousBackendAfterSwitch() = runBlocking {
        val f = fixture()
        try {
            val result = async(Dispatchers.IO) {
                f.repo.getEpgDataStream(start, end, "GR").toList()
            }
            assertTrue("provider call never started", f.enteredProvider.await(15, TimeUnit.SECONDS))
            f.backend.value = "EDCB"
            f.releaseProvider.countDown()
            val values = withTimeout(15_000L) { result.await() }
            assertTrue("old backend result must not publish", values.isEmpty())
            assertFalse(memoryCache(f.repo).containsKey("KONOMITV_GR"))
        } finally {
            f.releaseProvider.countDown()
        }
    }

    @Test
    fun silentPrefetchDoesNotWritePreviousBackendResultAfterSwitch() = runBlocking {
        val f = fixture()
        try {
            val result = async(Dispatchers.IO) {
                f.repo.fetchAndCacheEpgDataSilently(start, end, "GR")
            }
            assertTrue("provider call never started", f.enteredProvider.await(15, TimeUnit.SECONDS))
            f.backend.value = "EDCB"
            f.releaseProvider.countDown()
            withTimeout(15_000L) { result.await() }
            assertFalse(memoryCache(f.repo).containsKey("KONOMITV_GR"))
            assertFalse("obsolete prefetch must not write a cache file", f.cacheFile.exists())
            Mockito.verify(f.dao, Mockito.never()).insertOrUpdate(
                Mockito.any(EpgCacheEntity::class.java) ?: EpgCacheEntity("", "", 0L)
            )
        } finally {
            f.releaseProvider.countDown()
        }
    }
    @Test
    fun firstBackendAResponseAfterAtoBtoAAndNewAStreamMustNotOverwriteNewA() = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val dao = Mockito.mock(EpgCacheDao::class.java)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val path = File(context.cacheDir, "epg_cache_KONOMITV_GR.json.gz")
        path.delete()
        val oldEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val callCount = java.util.concurrent.atomic.AtomicInteger()
        val sawBackendB = CountDownLatch(1)
        val markerForNewA = CountDownLatch(1)
        Mockito.doAnswer {
            markerForNewA.countDown()
            null
        }.`when`(dao).insertOrUpdate(
            Mockito.any(EpgCacheEntity::class.java) ?: EpgCacheEntity("", "", 0L)
        )
        val observer = launch(Dispatchers.Default) {
            backend.collect { if (it == "EDCB") sawBackendB.countDown() }
        }
        val old = listOf(epgFixture("old-a", "Obsolete first A", start))
        val fresh = listOf(epgFixture("new-a", "Current second A", start))
        Mockito.doAnswer {
            if (callCount.incrementAndGet() == 1) {
                oldEntered.countDown()
                check(releaseOld.await(15, TimeUnit.SECONDS))
                old
            } else fresh
        }.`when`(provider).getEpgProgramsForBackend(
            "KONOMITV", start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), "GR"
        )
        val repo = EpgRepository(context, provider, dao, Gson(), settings)
        // Kotlin's CoroutineScope(Dispatchers.IO).launch in the production
        // stream creates a DETACHED GZIP Job. Capture its actual parent scope
        // on the request's own single thread, then join that job before
        // inspecting the final persisted bytes. No arbitrary sleep oracle.
        val oldDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val currentDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val oldSaveScope = AtomicReference<kotlinx.coroutines.CoroutineScope?>()
        val currentSaveScope = AtomicReference<kotlinx.coroutines.CoroutineScope?>()
        try {
            val obsolete = async(oldDispatcher) {
                @Suppress("UNCHECKED_CAST")
                val scopeClass = Class.forName("kotlinx.coroutines.CoroutineScopeKt") as Class<Any>
                Mockito.mockStatic(scopeClass, org.mockito.stubbing.Answer { invocation ->
                    val value = invocation.callRealMethod()
                    if (invocation.method.name == "CoroutineScope" &&
                        value is kotlinx.coroutines.CoroutineScope &&
                        Thread.currentThread().stackTrace.any {
                            it.className.contains("EpgRepository")
                        }) {
                        oldSaveScope.set(value)
                    }
                    value
                }).use {
                    repo.getEpgDataStream(start, end, "GR").toList()
                }
            }
            assertTrue(oldEntered.await(15, TimeUnit.SECONDS))
            backend.value = "EDCB"
            assertTrue("intermediate B must actually be observed before selecting A again",
                sawBackendB.await(15, TimeUnit.SECONDS))
            backend.value = "KONOMITV"
            // Positive control: an accepted second-A response MUST create a detached
            // save scope, proving the thread-local Mockito interception is active.
            // Its marker write is then awaited through the real DAO boundary.
            val current = async(currentDispatcher) {
                @Suppress("UNCHECKED_CAST")
                val scopeClass = Class.forName("kotlinx.coroutines.CoroutineScopeKt") as Class<Any>
                Mockito.mockStatic(scopeClass, org.mockito.stubbing.Answer { invocation ->
                    val value = invocation.callRealMethod()
                    if (invocation.method.name == "CoroutineScope" &&
                        value is kotlinx.coroutines.CoroutineScope &&
                        Thread.currentThread().stackTrace.any {
                            it.className.contains("EpgRepository")
                        }) {
                        currentSaveScope.set(value)
                    }
                    value
                }).use {
                    repo.getEpgDataStream(start, end, "GR").toList()
                }
            }.await()
            assertEquals(fresh, current.last().getOrThrow())
            assertNotNull("accepted second-A response must create a capturable save scope",
                currentSaveScope.get())
            assertTrue("new A must finish its asynchronous GZIP + marker write before old A resumes",
                markerForNewA.await(15, TimeUnit.SECONDS))
            releaseOld.countDown()
            val oldOutputs = withTimeout(15_000L) { obsolete.await() }
            // A correctly rejected old-A response returns BEFORE creating a
            // detached save scope. That is a valid outcome, not a fixture error.
            // If production does launch an obsolete save, join the actual children
            // before checking Flow, memory, GZIP and Room marker together.
            oldSaveScope.get()?.let { obsoleteScope ->
                val saveParent = requireNotNull(obsoleteScope.coroutineContext[Job]) {
                    "Captured old-A save scope has no parent Job"
                }
                withTimeout(15_000L) { saveParent.children.toList().joinAll() }
            }
            Mockito.verify(dao, Mockito.atLeastOnce()).insertOrUpdate(
                Mockito.argThat<EpgCacheEntity> {
                    it.channelType == "KONOMITV_GR" && it.dataJson == "FILE_BASED"
                } ?: EpgCacheEntity("", "", 0L)
            )
            val markerCount = Mockito.mockingDetails(dao).invocations.count {
                it.method.name == "insertOrUpdate" &&
                    (it.arguments.firstOrNull() as? EpgCacheEntity)?.channelType == "KONOMITV_GR"
            }
            val stored = if (path.isFile) {
                val json = java.util.zip.GZIPInputStream(path.inputStream())
                    .bufferedReader().use { it.readText() }
                Gson().fromJson(json, com.google.gson.JsonElement::class.java)
            } else null
            val diskIsFresh = stored == Gson().toJsonTree(fresh)
            val memoryIsFresh = memoryCache(repo)["KONOMITV_GR"] == fresh
            val obsoleteRejected = oldOutputs.none { it.getOrNull() == old }
            assertTrue(
                "old A must not overwrite Flow, memory, GZIP or Room marker " +
                    "(oldEmissionRejected=$obsoleteRejected, memoryFresh=$memoryIsFresh, " +
                    "gzipFresh=$diskIsFresh, markerWrites=$markerCount)",
                obsoleteRejected && memoryIsFresh && diskIsFresh && markerCount == 1
            )
        } finally {
            releaseOld.countDown()
            observer.cancel()
            oldDispatcher.close()
            currentDispatcher.close()
            path.delete()
        }
    }

    @Test
    fun firstBackendAPrefetchAfterAtoBtoAAndNewAPrefetchMustNotOverwriteNewA() = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val dao = Mockito.mock(EpgCacheDao::class.java)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val path = File(context.cacheDir, "epg_cache_KONOMITV_GR.json.gz")
        path.delete()
        val oldEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val callCount = java.util.concurrent.atomic.AtomicInteger()
        val sawBackendB = CountDownLatch(1)
        val observer = launch(Dispatchers.Default) {
            backend.collect { if (it == "EDCB") sawBackendB.countDown() }
        }
        val old = listOf(epgFixture("old-prefetch", "Obsolete prefetch A", start))
        val fresh = listOf(epgFixture("fresh-prefetch", "Current prefetch A", start))
        Mockito.doAnswer {
            if (callCount.incrementAndGet() == 1) {
                oldEntered.countDown()
                check(releaseOld.await(15, TimeUnit.SECONDS))
                old
            } else fresh
        }.`when`(provider).getEpgProgramsForBackend(
            "KONOMITV", start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), "GR"
        )
        val repo = EpgRepository(context, provider, dao, Gson(), settings)
        try {
            val obsolete = async(Dispatchers.IO) {
                repo.fetchAndCacheEpgDataSilently(start, end, "GR")
            }
            assertTrue(oldEntered.await(15, TimeUnit.SECONDS))
            backend.value = "EDCB"
            assertTrue("the intermediate B selection must be observed",
                sawBackendB.await(15, TimeUnit.SECONDS))
            backend.value = "KONOMITV"
            repo.fetchAndCacheEpgDataSilently(start, end, "GR")
            assertEquals(fresh, memoryCache(repo)["KONOMITV_GR"])
            releaseOld.countDown()
            withTimeout(15_000L) { obsolete.await() }
            val memoryIsFresh = memoryCache(repo)["KONOMITV_GR"] == fresh
            val stored = if (path.isFile) {
                val json = java.util.zip.GZIPInputStream(path.inputStream())
                    .bufferedReader().use { it.readText() }
                Gson().fromJson(json, com.google.gson.JsonElement::class.java)
            } else null
            val diskIsFresh = stored == Gson().toJsonTree(fresh)
            val markerCount = Mockito.mockingDetails(dao).invocations.count {
                it.method.name == "insertOrUpdate" &&
                    (it.arguments.firstOrNull() as? EpgCacheEntity)?.channelType == "KONOMITV_GR"
            }
            assertTrue(
                "late A prefetch must preserve new A memory, GZIP and marker " +
                    "(memoryFresh=$memoryIsFresh, gzipFresh=$diskIsFresh, markerWrites=$markerCount)",
                memoryIsFresh && diskIsFresh && markerCount == 1
            )
        } finally {
            releaseOld.countDown()
            observer.cancel()
            path.delete()
        }
    }

    @Test
    fun memoryCacheIsEmittedBeforeProviderFailureAndRetained() = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val startStr = start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endStr = end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        Mockito.doAnswer { throw IllegalStateException("refresh failed") }
            .`when`(provider).getEpgProgramsForBackend("KONOMITV", startStr, endStr, "GR")
        val repo = EpgRepository(
            ApplicationProvider.getApplicationContext(), provider,
            Mockito.mock(EpgCacheDao::class.java), Gson(), settings
        )
        val old = listOf(epgFixture("memory-own", "Cached EPG", start))
        @Suppress("UNCHECKED_CAST")
        val field = EpgRepository::class.java.getDeclaredField("memoryCache").apply { isAccessible = true }
        val cache = field.get(repo) as MutableMap<String, List<EpgChannelWrapper>>
        cache["KONOMITV_GR"] = old
        val emissions = repo.getEpgDataStream(start, end, "GR").toList()
        assertEquals(1, emissions.size)
        assertEquals(old, emissions.single().getOrThrow())
        assertEquals(old, cache["KONOMITV_GR"])
    }

    @Test
    fun providerFailureWithoutCacheProducesResultFailure() = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val startStr = start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endStr = end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        Mockito.doAnswer { throw IllegalStateException("network failure injected") }
            .`when`(provider).getEpgProgramsForBackend("KONOMITV", startStr, endStr, "GR")
        val repo = EpgRepository(
            ApplicationProvider.getApplicationContext(), provider,
            Mockito.mock(EpgCacheDao::class.java), Gson(), settings
        )
        val emissions = repo.getEpgDataStream(start, end, "GR").toList()
        assertEquals(1, emissions.size)
        assertTrue(emissions.single().isFailure)
        assertTrue(emissions.single().exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun providerCancellationPropagatesInsteadOfReturningAnEmptyEpg() = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val startStr = start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endStr = end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        Mockito.doAnswer { throw CancellationException("cancel injected") }
            .`when`(provider).getEpgProgramsForBackend("KONOMITV", startStr, endStr, "GR")
        val repo = EpgRepository(
            ApplicationProvider.getApplicationContext(), provider,
            Mockito.mock(EpgCacheDao::class.java), Gson(), settings
        )
        try {
            repo.getEpgDataStream(start, end, "GR").toList()
            fail("Cancellation must not become an empty or successful result")
        } catch (expected: CancellationException) {
            assertEquals("cancel injected", expected.message)
        }
    }


    @Test
    fun foregroundStreamPersistsQualifiedGzipAndCanBeReopened() = runBlocking {
        val f = fixture()
        val marker = java.util.concurrent.atomic.AtomicReference<EpgCacheEntity?>()
        Mockito.doAnswer { invocation ->
            marker.set(invocation.arguments[0] as EpgCacheEntity)
            Unit
        }.`when`(f.dao).insertOrUpdate(
            Mockito.any(EpgCacheEntity::class.java) ?: EpgCacheEntity("", "", 0L)
        )
        Mockito.doAnswer { marker.get() }.`when`(f.dao).getCache("KONOMITV_GR")
        try {
            val pending = async(Dispatchers.IO) { f.repo.getEpgDataStream(start, end, "GR").toList() }
            assertTrue(f.enteredProvider.await(15, TimeUnit.SECONDS))
            f.releaseProvider.countDown()
            assertEquals(programs, withTimeout(15_000L) { pending.await() }.single().getOrThrow())
            assertEquals(programs, memoryCache(f.repo)["KONOMITV_GR"])
            assertFalse(memoryCache(f.repo).containsKey("EDCB_GR"))
            withTimeout(15_000L) {
                while (marker.get() == null) delay(25)
            }
            assertEquals("KONOMITV_GR", marker.get()?.channelType)
            assertEquals("FILE_BASED", marker.get()?.dataJson)
            assertTrue("foreground stream must persist compressed file", f.cacheFile.isFile)
            val settings = Mockito.mock(SettingsRepository::class.java)
            Mockito.`when`(settings.backendType).thenReturn(f.backend)
            val provider = Mockito.mock(DtvProviderProxy::class.java)
            val reopened = EpgRepository(
                ApplicationProvider.getApplicationContext(), provider, f.dao, Gson(), settings
            )
            reopened.fetchAndCacheEpgDataSilently(start, end, "GR")
            Mockito.verifyNoInteractions(provider)
            assertEquals(programs, memoryCache(reopened)["KONOMITV_GR"])
        } finally {
            f.releaseProvider.countDown()
            f.cacheFile.delete()
        }
    }


    @Test
    fun diskCacheIsEmittedBeforeBlockedNetworkResponse() = runBlocking {
        val f = fixture()
        val disk = listOf(epgFixture("disk-own", "Disk before network", start))
        GZIPOutputStream(f.cacheFile.outputStream()).use {
            it.write(Gson().toJson(disk).toByteArray(Charsets.UTF_8))
        }
        Mockito.doReturn(EpgCacheEntity("KONOMITV_GR", "FILE_BASED", 10L))
            .`when`(f.dao).getCache("KONOMITV_GR")
        val observed = Channel<Result<List<EpgChannelWrapper>>>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.IO) {
            f.repo.getEpgDataStream(start, end, "GR").collect { observed.send(it) }
        }
        try {
            val first = withTimeout(15_000L) { observed.receive() }
            assertEquals(disk, first.getOrThrow())
            assertTrue(f.enteredProvider.await(15, TimeUnit.SECONDS))
            f.releaseProvider.countDown()
            val second = withTimeout(15_000L) { observed.receive() }
            assertEquals(programs, second.getOrThrow())
        } finally {
            f.releaseProvider.countDown()
            collector.cancelAndJoin()
            observed.close()
            f.cacheFile.delete()
        }
    }


    @Test
    fun oldBackendProviderFailureAfterSwitchMustNotPublishNewScreenError() = runBlocking {
        val f = fixture()
        val started = f.enteredProvider
        val released = f.releaseProvider
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(f.backend)
        val startStr = start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endStr = end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        Mockito.doAnswer {
            started.countDown()
            check(released.await(15, TimeUnit.SECONDS))
            throw IllegalStateException("obsolete backend failed")
        }.`when`(provider).getEpgProgramsForBackend("KONOMITV", startStr, endStr, "GR")
        val repo = EpgRepository(
            ApplicationProvider.getApplicationContext(), provider,
            Mockito.mock(EpgCacheDao::class.java), Gson(), settings
        )
        try {
            val pending = async(Dispatchers.IO) { repo.getEpgDataStream(start, end, "GR").toList() }
            assertTrue(started.await(15, TimeUnit.SECONDS))
            f.backend.value = "EDCB"
            released.countDown()
            val outputs = withTimeout(15_000L) { pending.await() }
            assertTrue("obsolete backend failure must not be published to newly selected backend", outputs.isEmpty())
        } finally { released.countDown() }
    }


    @Test
    fun memoryCacheEmitsBeforeProviderCompletesAndRefreshStillCallsProvider(): Unit = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Mockito.doAnswer {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            throw IllegalStateException("refresh failed after cache")
        }.`when`(provider).getEpgProgramsForBackend(
            "KONOMITV", start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), "GR"
        )
        val repo = EpgRepository(ApplicationProvider.getApplicationContext(),
            provider, Mockito.mock(EpgCacheDao::class.java), Gson(), settings)
        val cached = listOf(epgFixture("cached", "Cached before blocked IO", start))
        @Suppress("UNCHECKED_CAST")
        val memory = EpgRepository::class.java.getDeclaredField("memoryCache")
            .apply { isAccessible = true }.get(repo)
            as MutableMap<String, List<EpgChannelWrapper>>
        memory["KONOMITV_GR"] = cached
        val observed = Channel<Result<List<EpgChannelWrapper>>>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.IO) {
            repo.getEpgDataStream(start, end, "GR").collect { observed.send(it) }
        }
        try {
            assertEquals(cached, withTimeout(15_000L) { observed.receive() }.getOrThrow())
            assertTrue("Provider must be requested even with memory cache", entered.await(15, TimeUnit.SECONDS))
            assertFalse("cached emission occurs before refresh finishes", collector.isCompleted)
            release.countDown()
            withTimeout(15_000L) { collector.join() }
            assertEquals(cached, memory["KONOMITV_GR"])
            assertTrue(observed.tryReceive().isFailure)
            Mockito.verify(provider, Mockito.times(1)).getEpgProgramsForBackend(
                "KONOMITV", start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), "GR"
            )
        } finally {
            release.countDown()
            collector.cancelAndJoin()
            observed.close()
        }
    }


    @Test
    fun silentPrefetchCannotSuppressForegroundResult() = concurrentDisplay(false)

    @Test
    fun homeFetchCannotSuppressForegroundResult() = concurrentDisplay(true)

    @Test
    fun silentPrefetchCannotSuppressForegroundFailure() = concurrentDisplay(false, fail = true)

    private fun concurrentDisplay(home: Boolean, fail: Boolean = false) = runBlocking {
        val backend = MutableStateFlow("KONOMITV")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(backend)
        val provider = Mockito.mock(DtvProviderProxy::class.java)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val startStr = start.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endStr = end.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        Mockito.doAnswer {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS))
                if (fail) throw IllegalStateException("display failure")
            }
            programs
        }.`when`(provider).getEpgProgramsForBackend("KONOMITV", startStr, endStr, "GR")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dao = Mockito.mock(EpgCacheDao::class.java)
        val file = File(context.cacheDir, "epg_cache_KONOMITV_GR.json.gz")
        file.delete()
        val repo = EpgRepository(context, provider, dao, Gson(), settings)
        val display = async(Dispatchers.IO) { repo.getEpgDataStream(start, end, "GR").toList() }
        try {
            assertTrue(entered.await(30, TimeUnit.SECONDS))
            if (home) {
                assertEquals(programs, repo.getHomeEpgDataStream(start, end, "GR").toList().single().getOrThrow())
            } else {
                repo.fetchAndCacheEpgDataSilently(start, end, "GR")
            }
            assertEquals(2, calls.get())
            assertEquals(programs, memoryCache(repo)["KONOMITV_GR"])
        } finally {
            release.countDown()
        }
        val values = withTimeout(30_000L) { display.await() }
        assertEquals("Foreground request must deliver its own result", 1, values.size)
        if (fail) assertEquals("display failure", values.single().exceptionOrNull()?.message)
        else assertEquals(programs, values.single().getOrThrow())
    }

}
