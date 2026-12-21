package com.beeregg2001.komorebi.regression

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.beeregg2001.komorebi.data.SettingsRepository
import com.beeregg2001.komorebi.data.local.AppDatabase
import com.beeregg2001.komorebi.data.local.entity.EpgCacheEntity
import com.beeregg2001.komorebi.data.local.entity.RecordedProgramEntity
import com.beeregg2001.komorebi.data.local.entity.SyncMetaEntity
import com.beeregg2001.komorebi.data.local.entity.WatchHistoryEntity
import com.beeregg2001.komorebi.data.repository.RecordProvider
import com.beeregg2001.komorebi.data.model.RecordedApiResponse
import com.beeregg2001.komorebi.data.model.RecordedProgram
import com.beeregg2001.komorebi.data.model.RecordedVideo
import kotlinx.coroutines.flow.first
import com.beeregg2001.komorebi.data.sync.RecordSyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.beeregg2001.komorebi.data.sync.SyncProgress
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Covers the actual switchBackend transaction/ownership code in PR #3. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordSyncBackendTransitionRegressionTest {
    private lateinit var db: AppDatabase
    private lateinit var context: Context
    private lateinit var engine: RecordSyncEngine
    private lateinit var selectedBackend: MutableStateFlow<String>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
            .edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        selectedBackend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        engine = RecordSyncEngine(
            Mockito.mock(RecordProvider::class.java),
            db, settings, db.aiSeriesDictionaryDao(), context
        )
    }

    @After
    fun tearDown() {
        db.close()
        context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private suspend fun seedIndependentData() {
        db.watchHistoryDao().insertOrUpdate(WatchHistoryEntity(
            id = 19, title = "history", description = "", detailJson = null,
            startTime = "", endTime = "", duration = 0.0, videoId = 19
        ))
        db.epgCacheDao().insertOrUpdate(EpgCacheEntity("KONOMITV_GR", "epg", 1L))
        db.recordedProgramDao().upsertAll(listOf(
            RecordedProgramEntity(
                id = 19, title = "Previous backend recording",
                startTime = "2030-01-01T00:00:00+09:00", endTime = "2030-01-01T01:00:00+09:00",
                videoDuration = 3600.0, hasKeyFrames = true, isRecording = false,
                playbackPosition = 0.0, channelId = null, channelType = null,
                channelName = null, genres = null
            )
        ))
    }

    @Test
    fun switchingBackendInvalidatesRecordedCacheButPreservesHistoryAndEpg() = runBlocking {
        seedIndependentData()
        val beforeGeneration = engine.recordCacheGeneration.value
        engine.switchBackend { selectedBackend.value = "EDCB" }
        assertEquals("EDCB", selectedBackend.value)
        assertEquals(beforeGeneration + 1L, engine.recordCacheGeneration.value)
        assertFalse(engine.recordCacheReady.value)
        assertTrue(context.getSharedPreferences(
            "record_cache_backend_owner", Context.MODE_PRIVATE).getBoolean("pending", false))
        assertEquals("history", db.watchHistoryDao().getById(19)?.title)
        assertEquals("epg", db.epgCacheDao().getCache("KONOMITV_GR")?.dataJson)
        assertTrue(db.recordedProgramDao().getAllIds().isEmpty())
        assertEquals(false, db.syncMetaDao().getSyncMeta()?.isInitialBuildCompleted)
    }

    @Test
    fun failedSwitchPreservesPreexistingPendingOwnershipAcrossEngineRestart() = runBlocking {
        seedIndependentData()
        val prefs = context.getSharedPreferences(
            "record_cache_backend_owner", Context.MODE_PRIVATE
        )
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val upstream = Mockito.mock(RecordProvider::class.java)
        val remote = RecordedProgram(
            id = 55, title = "pending-owner recording", description = "",
            startTime = "2030-01-01T00:00:00+09:00",
            endTime = "2030-01-01T01:00:00+09:00",
            duration = 3600.0, isPartiallyRecorded = false,
            recordedVideo = RecordedVideo(
                id = 55, status = "Recorded", filePath = "pending-owner.ts",
                recordingStartTime = "2030-01-01T00:00:00+09:00",
                recordingEndTime = "2030-01-01T01:00:00+09:00",
                duration = 3600.0, containerFormat = "ts",
                videoCodec = "H264", audioCodec = "AAC"
            )
        )
        Mockito.doAnswer { invocation ->
            if (invocation.arguments[0] == 1)
                RecordedApiResponse(1, listOf(remote))
            else RecordedApiResponse(1, emptyList())
        }.`when`(upstream).getRecordedPrograms(Mockito.anyInt(), Mockito.anyInt())

        // Fail only the FINAL owner publication commit, after Room has
        // completed; allow the initial pending=true owner commit to persist.
        val failFinalOwnerCommit = AtomicBoolean(true)
        val rejectedFinalCommit = AtomicBoolean(false)
        val injectedPrefs = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val delegate = prefs.edit()
                var writtenBackend: String? = null
                var writtenPending: Boolean? = null
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        if (key == "backend") writtenBackend = value
                        delegate.putString(key, value)
                        return this
                    }
                    override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                        if (key == "pending") writtenPending = value
                        delegate.putBoolean(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        if (failFinalOwnerCommit.get() &&
                            writtenBackend == "KONOMITV" &&
                            writtenPending == false &&
                            runBlocking {
                                db.syncMetaDao().getSyncMeta()?.isInitialBuildCompleted == true
                            }
                        ) {
                            rejectedFinalCommit.set(true)
                            return false
                        }
                        return delegate.commit()
                    }
                }
            }
        }
        val injectedContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                return if (name == "record_cache_backend_owner") injectedPrefs
                else super.getSharedPreferences(name, mode)
            }
        }
        val first = RecordSyncEngine(
            upstream, db, settings, db.aiSeriesDictionaryDao(), injectedContext
        )
        var restarted: RecordSyncEngine? = null
        val initField = RecordSyncEngine::class.java.getDeclaredField("ownerInitialized")
            .apply { isAccessible = true }
        val scopeField = RecordSyncEngine::class.java.getDeclaredField("engineScope")
            .apply { isAccessible = true }
        try {
            withTimeout(10_000L) {
                (initField.get(first) as CompletableDeferred<*>).await()
            }
            first.syncAllRecords(forceFullSync = false)
            assertTrue("final owner publication must be rejected", rejectedFinalCommit.get())
            assertNotNull("final owner failure must be reported", first.syncProgress.value.error)
            assertEquals(listOf(55), db.recordedProgramDao().getAllIds())
            assertTrue(db.syncMetaDao().getSyncMeta()?.isInitialBuildCompleted == true)
            assertEquals("KONOMITV", prefs.getString("backend", null))
            assertTrue("the first sync must leave ownership pending",
                prefs.getBoolean("pending", false))
            assertFalse(first.recordCacheReady.value)

            // The publication failure is no longer injected; only the
            // backend-setting callback fails during switchBackend().
            failFinalOwnerCommit.set(false)
            val injectedSettingFailure =
                IllegalStateException("injected backend settings save failure")
            val settingCallbackEntered = AtomicBoolean(false)
            val switchFailure = runCatching {
                first.switchBackend {
                    settingCallbackEntered.set(true)
                    throw injectedSettingFailure
                }
            }.exceptionOrNull()
            assertTrue("switch must reach the setting callback", settingCallbackEntered.get())
            assertTrue("setting failure must remain an IllegalStateException",
                switchFailure is IllegalStateException)
            assertEquals("the returned failure must be our injected setting error",
                injectedSettingFailure.message, switchFailure?.message)
            assertEquals("KONOMITV", selectedBackend.value)
            assertTrue(db.syncMetaDao().getSyncMeta()?.isInitialBuildCompleted == true)
            assertEquals(listOf(55), db.recordedProgramDao().getAllIds())
            assertFalse("failed switch must not publish in-memory", first.recordCacheReady.value)

            // The prior cache was NEVER ready. Restoring pending=false here
            // converts an untrusted completed Room cache into trusted data
            // after process recreation, despite wasReady=false in memory.
            val pendingAfterFailedSwitch = prefs.getBoolean("pending", false)
            (scopeField.get(first) as CoroutineScope).cancel()
            val rebooted = RecordSyncEngine(
                upstream, db, settings, db.aiSeriesDictionaryDao(), context
            )
            restarted = rebooted
            withTimeout(10_000L) {
                (initField.get(rebooted) as CompletableDeferred<*>).await()
            }
            assertFalse(
                "failed switch must preserve the previous untrusted state after restart " +
                    "(pendingAfterFailedSwitch=$pendingAfterFailedSwitch)",
                rebooted.recordCacheReady.value
            )
            assertTrue("rollback must retain preexisting pending=true", pendingAfterFailedSwitch)
        } finally {
            failFinalOwnerCommit.set(false)
            (scopeField.get(first) as CoroutineScope).cancel()
            restarted?.let { (scopeField.get(it) as CoroutineScope).cancel() }
        }
    }

    @Test
    fun concurrentSyncPublicationBeforeFailedSwitchRestoresCommittedOwnerOnRestart() = runBlocking {
        // The switch snapshots wasReady / previousPending *before* joining
        // activeSyncJob. Keep the actual initial sync blocked in its provider
        // until the switch has reached the jobMutex boundary after snapshot.
        val prefs = context.getSharedPreferences(
            "record_cache_backend_owner", Context.MODE_PRIVATE
        )
        assertTrue(prefs.edit().putString("backend", "KONOMITV")
            .putBoolean("pending", true).commit())
        db.syncMetaDao().upsert(SyncMetaEntity(
            id = 1, lastSyncedPage = 0, lastSyncedAt = 0L,
            isInitialBuildCompleted = false
        ))
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val provider = Mockito.mock(RecordProvider::class.java)
        val recording = RecordedProgram(
            id = 55, title = "committed while switch waits", description = "",
            startTime = "2030-01-01T00:00:00+09:00",
            endTime = "2030-01-01T01:00:00+09:00",
            duration = 3600.0, isPartiallyRecorded = false,
            recordedVideo = RecordedVideo(
                id = 55, status = "Recorded", filePath = "committed.ts",
                recordingStartTime = "2030-01-01T00:00:00+09:00",
                recordingEndTime = "2030-01-01T01:00:00+09:00",
                duration = 3600.0, containerFormat = "ts",
                videoCodec = "H264", audioCodec = "AAC"
            )
        )
        val fetchStarted = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        Mockito.doAnswer { invocation ->
            if (invocation.arguments[0] == 1) {
                fetchStarted.countDown()
                check(releaseFetch.await(15, TimeUnit.SECONDS)) {
                    "sync fetch was not released"
                }
                RecordedApiResponse(1, listOf(recording))
            } else {
                RecordedApiResponse(1, emptyList())
            }
        }.`when`(provider).getRecordedPrograms(Mockito.anyInt(), Mockito.anyInt())

        val actual = RecordSyncEngine(
            provider, db, settings, db.aiSeriesDictionaryDao(), context
        )
        val initializedField = RecordSyncEngine::class.java
            .getDeclaredField("ownerInitialized").apply { isAccessible = true }
        val scopeField = RecordSyncEngine::class.java
            .getDeclaredField("engineScope").apply { isAccessible = true }
        val mutexField = RecordSyncEngine::class.java
            .getDeclaredField("jobMutex").apply { isAccessible = true }
        val rawJobMutex = mutexField.get(actual) as Mutex
        val switchJob = AtomicReference<Job?>()
        val switchWaitingAfterSnapshot = CompletableDeferred<Unit>()
        val releaseSwitch = CompletableDeferred<Unit>()
        mutexField.set(actual, object : Mutex by rawJobMutex {
            override suspend fun lock(owner: Any?) {
                if (kotlinx.coroutines.currentCoroutineContext()[Job] === switchJob.get()) {
                    switchWaitingAfterSnapshot.complete(Unit)
                    releaseSwitch.await()
                }
                rawJobMutex.lock(owner)
            }
        })
        var rebooted: RecordSyncEngine? = null
        val settingFailure = IllegalStateException("injected switch setting persistence failure")
        val settingCallbackEntered = AtomicBoolean(false)
        val switching = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            runCatching {
                actual.switchBackend {
                    settingCallbackEntered.set(true)
                    throw settingFailure
                }
            }.exceptionOrNull()
        }
        switchJob.set(switching)
        try {
            withTimeout(10_000L) {
                (initializedField.get(actual) as CompletableDeferred<*>).await()
            }
            assertFalse(actual.recordCacheReady.value)
            val syncing = async(Dispatchers.IO) {
                actual.syncAllRecords(forceFullSync = false)
            }
            assertTrue("real initial sync must reach the upstream provider",
                fetchStarted.await(15, TimeUnit.SECONDS))
            switching.start()
            withTimeout(10_000L) { switchWaitingAfterSnapshot.await() }

            // At this point the switch has already snapshotted pending=true
            // and wasReady=false. Allow the *actual* sync to finish its final
            // owner commit before permitting the switch to stop/join it.
            releaseFetch.countDown()
            withTimeout(15_000L) { syncing.await() }
            assertNull("initial sync must succeed", actual.syncProgress.value.error)
            assertTrue("initial sync must commit a publishable owner", actual.recordCacheReady.value)
            assertEquals(listOf(55), db.recordedProgramDao().getAllIds())
            assertTrue(db.syncMetaDao().getSyncMeta()?.isInitialBuildCompleted == true)
            assertFalse("successful sync must clear pending", prefs.getBoolean("pending", true))

            releaseSwitch.complete(Unit)
            val observedFailure = withTimeout(15_000L) { switching.await() }
            assertTrue("switch must reach the setting callback", settingCallbackEntered.get())
            assertTrue("setting failure must remain an IllegalStateException",
                observedFailure is IllegalStateException)
            assertEquals("the returned failure must be our injected setting error",
                settingFailure.message, observedFailure?.message)
            assertEquals("KONOMITV", selectedBackend.value)
            assertEquals(listOf(55), db.recordedProgramDao().getAllIds())
            assertTrue("Room completion must survive the rejected switch",
                db.syncMetaDao().getSyncMeta()?.isInitialBuildCompleted == true)

            // Rollback must use the post-join committed state, not the stale
            // pre-join snapshot. Verify both memory and a new Engine's view.
            assertFalse("committed cache must not become pending after rollback",
                prefs.getBoolean("pending", true))
            assertTrue("failed switch must restore ready committed cache",
                actual.recordCacheReady.value)
            (scopeField.get(actual) as CoroutineScope).cancel()
            val restored = RecordSyncEngine(
                provider, db, settings, db.aiSeriesDictionaryDao(), context
            )
            rebooted = restored
            withTimeout(10_000L) {
                (initializedField.get(restored) as CompletableDeferred<*>).await()
            }
            assertTrue("restart must see the already committed same-backend cache",
                restored.recordCacheReady.value)
        } finally {
            releaseFetch.countDown()
            releaseSwitch.complete(Unit)
            switching.cancel()
            (scopeField.get(actual) as CoroutineScope).cancel()
            rebooted?.let { (scopeField.get(it) as CoroutineScope).cancel() }
        }
    }

    @Test
    fun settingWriteFailureRollsBackDatabaseAndClearsTransitionMarker() = runBlocking {
        seedIndependentData()
        db.syncMetaDao().upsert(
            SyncMetaEntity(id = 1, lastSyncedPage = 18,
                lastSyncedAt = 444L, isInitialBuildCompleted = true)
        )
        var didThrow = false
        try {
            engine.switchBackend { throw IllegalStateException("injected setting failure") }
        } catch (e: IllegalStateException) {
            didThrow = true
        }
        assertTrue("injected failure must be observed", didThrow)
        assertEquals(18, db.syncMetaDao().getSyncMeta()?.lastSyncedPage)
        assertEquals(true, db.syncMetaDao().getSyncMeta()?.isInitialBuildCompleted)
        assertEquals("history", db.watchHistoryDao().getById(19)?.title)
        assertEquals("epg", db.epgCacheDao().getCache("KONOMITV_GR")?.dataJson)
        assertEquals(listOf(19), db.recordedProgramDao().getAllIds())
        assertFalse(context.getSharedPreferences(
            "record_cache_backend_owner", Context.MODE_PRIVATE).getBoolean("pending", true))
    }
    @Suppress("UNCHECKED_CAST")
    private fun progressState(): MutableStateFlow<SyncProgress> {
        val field = RecordSyncEngine::class.java.getDeclaredField("_syncProgress")
        field.isAccessible = true
        return field.get(engine) as MutableStateFlow<SyncProgress>
    }

    private fun epochCounter(): AtomicLong {
        val field = RecordSyncEngine::class.java.getDeclaredField("syncProgressEpoch")
        field.isAccessible = true
        return field.get(engine) as AtomicLong
    }

    /** Invoke production's private epoch gate, not a duplicate test algorithm. */
    private fun updateDictionary(epoch: Long, transform: (SyncProgress) -> SyncProgress) {
        val method = RecordSyncEngine::class.java.getDeclaredMethod(
            "updateDictionaryProgress", java.lang.Long.TYPE, kotlin.jvm.functions.Function1::class.java
        )
        method.isAccessible = true
        method.invoke(engine, epoch, transform)
    }

    @Test
    fun staleDictionaryGenerationCannotOverwriteProgressOfNewSync() {
        val state = progressState()
        val epoch = epochCounter().incrementAndGet()
        state.value = SyncProgress(isSyncing = true, message = "シリーズ辞書を準備中...", current = 4)
        updateDictionary(epoch - 1L) { it.copy(current = 999) }
        assertEquals(4, state.value.current)
    }

    @Test
    fun currentDictionaryGenerationMayUpdateItsOwnProgress() {
        val state = progressState()
        val epoch = epochCounter().incrementAndGet()
        state.value = SyncProgress(isSyncing = true, message = "シリーズ辞書を準備中...", current = 4)
        updateDictionary(epoch) { it.copy(current = 7) }
        assertEquals(7, state.value.current)
    }

    @Test
    fun dictionaryProgressDoesNotOverwriteErrorOrOtherSyncMessage() {
        val state = progressState()
        val epoch = epochCounter().incrementAndGet()
        state.value = SyncProgress(isSyncing = true, message = "シリーズ辞書を準備中...", current = 4, error = "sync failed")
        updateDictionary(epoch) { it.copy(current = 999) }
        assertEquals(4, state.value.current)
        state.value = SyncProgress(isSyncing = true, message = "録画リストを更新中...", current = 5)
        updateDictionary(epoch) { it.copy(current = 999) }
        assertEquals(5, state.value.current)
    }

    @Test
    fun partiallySavedSettingMustKeepCachePendingAndNeverPublishOldOwner() = runBlocking {
        val newSelectedBackend = MutableStateFlow("KONOMITV")
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(newSelectedBackend)
        val secondaryEngine = RecordSyncEngine(
            Mockito.mock(RecordProvider::class.java), db,
            settings, db.aiSeriesDictionaryDao(), context
        )
        val result = runCatching {
            secondaryEngine.switchBackend {
                // Simulates DataStore committing before the Room transaction fails.
                newSelectedBackend.value = "EDCB"
                throw IllegalStateException("injected failure after setting commit")
            }
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals("EDCB", newSelectedBackend.value)
        assertTrue(
            context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
                .getBoolean("pending", false)
        )
        assertFalse(secondaryEngine.recordCacheReady.value)
    }

    @Test
    fun realDataStoreCommitThenRoomFailureRemainsUnreadyAfterFileDatabaseReopen() = runBlocking {
        val name = "pr6_backend_partial_commit.db"
        context.deleteDatabase(name)
        val settings = SettingsRepository(context)
        settings.saveString(SettingsRepository.BACKEND_TYPE, "KONOMITV")
        val fileDb = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .allowMainThreadQueries().build()
        var currentDb: AppDatabase? = fileDb
        var firstEngine: RecordSyncEngine? = null
        var reopenedEngine: RecordSyncEngine? = null
        try {
            fileDb.recordedProgramDao().upsertAll(listOf(
                RecordedProgramEntity(
                    id = 19, title = "old A cached recording",
                    startTime = "2030-01-01T00:00:00+09:00",
                    endTime = "2030-01-01T01:00:00+09:00",
                    videoDuration = 3600.0, hasKeyFrames = true, isRecording = false,
                    playbackPosition = 0.0, channelId = null, channelType = null,
                    channelName = null, genres = null
                )
            ))
            fileDb.syncMetaDao().upsert(SyncMetaEntity(1, 0, 222L, true))
            val prefs = context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putString("backend", "KONOMITV")
                .putBoolean("pending", false).commit())
            val upstream = Mockito.mock(RecordProvider::class.java)
            firstEngine = RecordSyncEngine(upstream, fileDb, settings,
                fileDb.aiSeriesDictionaryDao(), context)
            val initialized = RecordSyncEngine::class.java
                .getDeclaredField("ownerInitialized").apply { isAccessible = true }
            withTimeout(10_000L) {
                (initialized.get(firstEngine) as CompletableDeferred<*>).await()
            }
            assertTrue(firstEngine.recordCacheReady.value)

            // DataStore commits B successfully; the real Room SQL operation
            // then fails INSIDE withTransaction, rolling back the prior clear.
            val failure = runCatching {
                firstEngine.switchBackend {
                    settings.saveString(SettingsRepository.BACKEND_TYPE, "EDCB")
                    fileDb.openHelper.writableDatabase.execSQL(
                        "INSERT INTO sync_meta(nonexistent_column) VALUES (1)"
                    )
                }
            }.exceptionOrNull()
            assertNotNull("real Room transaction must fail after DataStore commits", failure)
            assertEquals("EDCB", settings.backendType.first())
            assertEquals(listOf(19), fileDb.recordedProgramDao().getAllIds())
            assertTrue(prefs.getBoolean("pending", false))
            assertFalse(firstEngine.recordCacheReady.value)

            val scopeField = RecordSyncEngine::class.java
                .getDeclaredField("engineScope").apply { isAccessible = true }
            (scopeField.get(firstEngine) as CoroutineScope).cancel()
            fileDb.close()
            currentDb = null

            val reopened = Room.databaseBuilder(context, AppDatabase::class.java, name)
                .allowMainThreadQueries().build()
            currentDb = reopened
            val fresh = RecordedProgram(
                id = 55, title = "new B recording", description = "",
                startTime = "2030-01-01T00:00:00+09:00",
                endTime = "2030-01-01T01:00:00+09:00",
                duration = 3600.0, isPartiallyRecorded = false,
                recordedVideo = RecordedVideo(
                    id = 55, status = "Recorded", filePath = "new-b.ts",
                    recordingStartTime = "2030-01-01T00:00:00+09:00",
                    recordingEndTime = "2030-01-01T01:00:00+09:00",
                    duration = 3600.0, containerFormat = "ts",
                    videoCodec = "H264", audioCodec = "AAC"
                )
            )
            Mockito.doAnswer { invocation ->
                if ((invocation.arguments[0] as Int) == 1)
                    RecordedApiResponse(1, listOf(fresh))
                else RecordedApiResponse(1, emptyList())
            }.`when`(upstream).getRecordedPrograms(Mockito.anyInt(), Mockito.anyInt())
            reopenedEngine = RecordSyncEngine(upstream, reopened, settings,
                reopened.aiSeriesDictionaryDao(), context)
            withTimeout(10_000L) {
                (initialized.get(reopenedEngine) as CompletableDeferred<*>).await()
            }
            assertEquals("EDCB", settings.backendType.first())
            assertFalse("old A row must remain untrusted after process recreation",
                reopenedEngine.recordCacheReady.value)
            assertEquals(listOf(19), reopened.recordedProgramDao().getAllIds())

            reopenedEngine.syncAllRecords(forceFullSync = false)
            assertTrue(reopenedEngine.recordCacheReady.value)
            assertEquals(listOf(55), reopened.recordedProgramDao().getAllIds())
            assertEquals("new B recording", reopened.recordedProgramDao().getById(55)?.title)
            assertEquals("EDCB", prefs.getString("backend", null))
            assertFalse(prefs.getBoolean("pending", true))
        } finally {
            val scopeField = RecordSyncEngine::class.java
                .getDeclaredField("engineScope").apply { isAccessible = true }
            firstEngine?.let { (scopeField.get(it) as CoroutineScope).cancel() }
            reopenedEngine?.let { (scopeField.get(it) as CoroutineScope).cancel() }
            currentDb?.close()
            context.deleteDatabase(name)
            settings.saveString(SettingsRepository.BACKEND_TYPE, "KONOMITV")
        }
    }

    @Test
    fun queuedSyncMustNotReadBackendWhileSwitchInProgress() = runBlocking {
        val repoMock = Mockito.mock(RecordProvider::class.java)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(flowOf("KONOMITV"))
        val secondaryEngine = RecordSyncEngine(
            repoMock, db, settings, db.aiSeriesDictionaryDao(), context
        )
        val field = RecordSyncEngine::class.java.getDeclaredField("switchingBackend")
        field.isAccessible = true
        field.setBoolean(secondaryEngine, true)
        val lock = RecordSyncEngine::class.java.getDeclaredField("syncMutex")
            .apply { isAccessible = true }.get(secondaryEngine) as kotlinx.coroutines.sync.Mutex
        lock.lock()
        try {
            // A switch already in progress must return before waiting for the writer.
            withTimeout(10_000L) { secondaryEngine.syncAllRecords() }
            Mockito.verifyNoInteractions(repoMock)
        } finally { lock.unlock() }
    }

    /** Invokes the actual private epoch-gated completion path in production. */
    private fun finishDictionary(epoch: Long) {
        val fn = RecordSyncEngine::class.java.getDeclaredMethod(
            "finishDictionaryProgress", java.lang.Long.TYPE
        )
        fn.isAccessible = true
        fn.invoke(engine, epoch)
    }

    @Test
    fun obsoleteDictionaryCompletionCannotMarkNewSyncAsFinished() {
        val state = progressState()
        val latest = epochCounter().incrementAndGet()
        state.value = SyncProgress(
            isSyncing = true, message = "シリーズ辞書を自動生成中...",
            current = 3, total = 5
        )
        finishDictionary(latest - 1L)
        assertTrue(state.value.isSyncing)
        assertEquals(3, state.value.current)
        assertEquals("シリーズ辞書を自動生成中...", state.value.message)
    }

    @Test
    fun currentDictionaryCompletionMayClearOnlyItsOwnProgress() {
        val state = progressState()
        val latest = epochCounter().incrementAndGet()
        state.value = SyncProgress(
            isSyncing = true, message = "シリーズ辞書を準備中...",
            current = 5, total = 5
        )
        finishDictionary(latest)
        assertFalse(state.value.isSyncing)
        assertNull(state.value.error)
    }

    @Test
    fun nextFullSyncAfterBackendSwitchAdvancesDictionaryEpochAndRejectsOldProgress() = runBlocking {
        val state = progressState()
        val oldEpoch = epochCounter().get()
        engine.switchBackend { }
        // Switching cancels and joins the old dictionary Job. The actual
        // progress generation advances at the start of the next sync, not
        // inside switchBackend itself.
        engine.syncAllRecords(forceFullSync = true)
        assertTrue(epochCounter().get() > oldEpoch)
        state.value = SyncProgress(isSyncing = true, message = "シリーズ辞書を準備中...", current = 9)
        finishDictionary(oldEpoch)
        assertTrue(state.value.isSyncing)
        assertEquals(9, state.value.current)
    }

    @Test
    fun clearDatabaseAndSmartSyncAreBothRejectedWhileBackendTransitionIsActive() = runBlocking {
        val recordProvider = Mockito.mock(RecordProvider::class.java)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        assertTrue(
            context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
                .edit().putString("backend", "KONOMITV").putBoolean("pending", false).commit()
        )
        seedIndependentData()
        db.syncMetaDao().upsert(
            SyncMetaEntity(id = 1, lastSyncedPage = 18,
                lastSyncedAt = 44L, isInitialBuildCompleted = true)
        )
        val ownedEngine = RecordSyncEngine(recordProvider, db, settings, db.aiSeriesDictionaryDao(), context)
        val initialized = RecordSyncEngine::class.java.getDeclaredField("ownerInitialized")
        initialized.isAccessible = true
        withTimeout(10_000L) { (initialized.get(ownedEngine) as CompletableDeferred<*>).await() }
        assertTrue("owned cache must qualify for smart sync before the transition", ownedEngine.recordCacheReady.value)
        val flag = RecordSyncEngine::class.java.getDeclaredField("switchingBackend")
        flag.isAccessible = true
        flag.setBoolean(ownedEngine, true)
        try {
            ownedEngine.clearDatabase()
            ownedEngine.smartSync()
            Mockito.verifyNoInteractions(recordProvider)
            assertEquals(listOf(19), db.recordedProgramDao().getAllIds())
            val meta = db.syncMetaDao().getSyncMeta()
            assertEquals(18, meta?.lastSyncedPage)
            assertEquals(true, meta?.isInitialBuildCompleted)
        } finally {
            flag.setBoolean(ownedEngine, false)
        }
    }


    @Test
    fun syncQueuedBehindHeldMutexIsRejectedWhenActualBackendSwitchStarts() = runBlocking {
        val provider = Mockito.mock(RecordProvider::class.java)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val actual = RecordSyncEngine(provider, db, settings, db.aiSeriesDictionaryDao(), context)
        val initialization = RecordSyncEngine::class.java.getDeclaredField("ownerInitialized")
            .apply { isAccessible = true }
            .get(actual) as CompletableDeferred<*>
        withTimeout(10_000L) { initialization.await() }
        val mutex = RecordSyncEngine::class.java.getDeclaredField("syncMutex")
            .apply { isAccessible = true }.get(actual) as Mutex
        mutex.lock()
        try {
            // Undispatched start runs until the suspended lock acquisition.
            val oldSync = async(start = CoroutineStart.UNDISPATCHED) { actual.syncAllRecords() }
            assertFalse(oldSync.isCompleted)
            val switching = async(Dispatchers.Default) {
                actual.switchBackend { selectedBackend.value = "EDCB" }
            }
            val flag = RecordSyncEngine::class.java.getDeclaredField("switchingBackend")
                .apply { isAccessible = true }
            withTimeout(10_000L) {
                while (!flag.getBoolean(actual)) delay(10L)
            }
            mutex.unlock()
            withTimeout(15_000L) {
                oldSync.await()
                switching.await()
            }
            Mockito.verifyNoInteractions(provider)
            assertEquals("EDCB", selectedBackend.value)
        } finally {
            if (mutex.isLocked) mutex.unlock()
        }
    }


    @Test
    fun cancellingActiveDictionaryBeforeFailedSwitchPreservesPublishedCacheAndRestoresReady() = runBlocking {
        seedIndependentData()
        db.syncMetaDao().upsert(SyncMetaEntity(1, 6, 44L, true))
        assertTrue(context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
            .edit().putString("backend", "KONOMITV").putBoolean("pending", false).commit())
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val actual = RecordSyncEngine(
            Mockito.mock(RecordProvider::class.java), db, settings, db.aiSeriesDictionaryDao(), context
        )
        val ready = RecordSyncEngine::class.java.getDeclaredField("ownerInitialized")
            .apply { isAccessible = true }.get(actual) as CompletableDeferred<*>
        withTimeout(10_000L) { ready.await() }
        assertTrue(actual.recordCacheReady.value)
        val workerReady = CompletableDeferred<Unit>()
        val workerCancelled = CompletableDeferred<Unit>()
        val allowWorkerExit = CompletableDeferred<Unit>()
        val callbackEntered = java.util.concurrent.atomic.AtomicBoolean(false)
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val worker = scope.launch {
            workerReady.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                workerCancelled.complete(Unit)
                withContext(NonCancellable) { allowWorkerExit.await() }
            }
        }
        val field = RecordSyncEngine::class.java.getDeclaredField("dictionaryJob")
            .apply { isAccessible = true }
        workerReady.await()
        field.set(actual, worker)
        try {
            val switching = async(Dispatchers.Default) {
                runCatching {
                    actual.switchBackend {
                        assertTrue("settings callback must enter only after old dictionary Job fully completes", worker.isCompleted)
                        callbackEntered.set(true)
                        throw IllegalStateException("injected setting failure")
                    }
                }.exceptionOrNull()
            }
            withTimeout(10_000L) { workerCancelled.await() }
            assertEquals(listOf(19), db.recordedProgramDao().getAllIds())
            assertFalse("dictionary is cancelled but must not finish until released", worker.isCompleted)
            assertFalse("settings must not be written while old dictionary job is still finishing",
                callbackEntered.get())
            allowWorkerExit.complete(Unit)
            val error = withTimeout(15_000L) { switching.await() }
            assertTrue(error is IllegalStateException)
            assertTrue("settings callback must run only after dictionary job has exited",
                callbackEntered.get())
            assertEquals(listOf(19), db.recordedProgramDao().getAllIds())
            assertTrue("published ready state must be restored after failed setting save",
                actual.recordCacheReady.value)
            assertFalse(context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
                .getBoolean("pending", true))
        } finally {
            allowWorkerExit.complete(Unit)
            worker.cancel()
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun clearQueuedBehindMutexSkipsDestructionWhenSwitchBeginsDuringWait() = runBlocking {
        seedIndependentData()
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val provider = Mockito.mock(RecordProvider::class.java)
        val actual = RecordSyncEngine(provider, db, settings, db.aiSeriesDictionaryDao(), context)
        val lockField = RecordSyncEngine::class.java.getDeclaredField("syncMutex")
            .apply { isAccessible = true }
        val mutex = lockField.get(actual) as Mutex
        val switchReachedLock = CompletableDeferred<Unit>()
        val allowRealSwitchClear = CompletableDeferred<Unit>()
        val lockCalls = java.util.concurrent.atomic.AtomicInteger()
        lockField.set(actual, object : Mutex by mutex {
            override suspend fun lock(owner: Any?) {
                if (lockCalls.incrementAndGet() == 2) {
                    switchReachedLock.complete(Unit)
                    allowRealSwitchClear.await()
                }
                mutex.lock(owner)
            }
        })
        mutex.lock()
        try {
            val clear = async(start = CoroutineStart.UNDISPATCHED) { actual.clearDatabase() }
            assertFalse(clear.isCompleted)
            val switching = async(Dispatchers.Default) {
                actual.switchBackend { selectedBackend.value = "EDCB" }
            }
            val flag = RecordSyncEngine::class.java.getDeclaredField("switchingBackend")
                .apply { isAccessible = true }
            withTimeout(10_000L) { switchReachedLock.await() }
            assertTrue(flag.getBoolean(actual))
            mutex.unlock()
            withTimeout(15_000L) { clear.await() }
            assertEquals("queued clear must not wipe old recording before actual switch", listOf(19),
                db.recordedProgramDao().getAllIds())
            assertEquals("sync meta must remain unchanged until switch itself clears",
                null, db.syncMetaDao().getSyncMeta())
            allowRealSwitchClear.complete(Unit)
            withTimeout(15_000L) { switching.await() }
            assertEquals("EDCB", selectedBackend.value)
            Mockito.verifyNoInteractions(provider)
            assertEquals("history", db.watchHistoryDao().getById(19)?.title)
            assertEquals("epg", db.epgCacheDao().getCache("KONOMITV_GR")?.dataJson)
        } finally {
            allowRealSwitchClear.complete(Unit)
            if (mutex.isLocked) mutex.unlock()
        }
    }


    @Test
    fun smartSyncFindsLockedSyncMutexAndNeverQueuesOldBackendProviderRead() = runBlocking {
        seedIndependentData()
        db.syncMetaDao().upsert(SyncMetaEntity(1, 18, 44L, true))
        assertTrue(context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
            .edit().putString("backend", "KONOMITV").putBoolean("pending", false).commit())
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val provider = Mockito.mock(RecordProvider::class.java)
        val actual = RecordSyncEngine(provider, db, settings, db.aiSeriesDictionaryDao(), context)
        val ready = RecordSyncEngine::class.java.getDeclaredField("ownerInitialized")
            .apply { isAccessible = true }.get(actual) as CompletableDeferred<*>
        ready.await()
        assertTrue(actual.recordCacheReady.value)
        val lock = RecordSyncEngine::class.java.getDeclaredField("syncMutex")
            .apply { isAccessible = true }.get(actual) as Mutex
        lock.lock()
        try {
            withTimeout(10_000L) { actual.smartSync() }
            Mockito.verifyNoInteractions(provider)
            assertEquals(listOf(19), db.recordedProgramDao().getAllIds())
        } finally {
            lock.unlock()
        }
    }


    @Test
    fun backendSettingCallbackWaitsForActiveRecordedSyncJobToExit() = runBlocking {
        seedIndependentData()
        db.syncMetaDao().upsert(
            SyncMetaEntity(id = 1, lastSyncedPage = 0, lastSyncedAt = 20L,
                isInitialBuildCompleted = true)
        )
        assertTrue(context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
            .edit().putString("backend", "KONOMITV").putBoolean("pending", false).commit())
        val provider = Mockito.mock(RecordProvider::class.java)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Mockito.doAnswer {
            entered.countDown()
            check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
            com.beeregg2001.komorebi.data.model.RecordedApiResponse(
                total = 0, recordedPrograms = emptyList()
            )
        }.`when`(provider).getRecordedPrograms(Mockito.anyInt(), Mockito.anyInt())
        val actual = RecordSyncEngine(provider, db, settings, db.aiSeriesDictionaryDao(), context)
        val callbackEntered = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val oldSync = async(Dispatchers.IO) {
                runCatching { actual.syncAllRecords(forceFullSync = false) }
            }
            assertTrue("normal sync must reach actual Provider", entered.await(15, java.util.concurrent.TimeUnit.SECONDS))
            val switching = async(Dispatchers.Default) {
                actual.switchBackend {
                    callbackEntered.set(true)
                    selectedBackend.value = "EDCB"
                }
            }
            val flag = RecordSyncEngine::class.java.getDeclaredField("switchingBackend")
                .apply { isAccessible = true }
            withTimeout(10_000L) { while (!flag.getBoolean(actual)) delay(10) }
            assertFalse("settings must not be written before old Provider sync has exited",
                callbackEntered.get())
            assertEquals(listOf(19), db.recordedProgramDao().getAllIds())
            release.countDown()
            withTimeout(15_000L) { oldSync.join(); switching.await() }
            assertTrue("active old sync must be cancelled before switching", oldSync.isCancelled)
            assertTrue(callbackEntered.get())
            assertEquals("EDCB", selectedBackend.value)
            assertTrue(db.recordedProgramDao().getAllIds().isEmpty())
        } finally { release.countDown() }
    }


    @Test
    fun smartSyncPassingOuterLockCheckMustRecheckSwitchAfterWaitingForMutex() = runBlocking {
        seedIndependentData()
        db.syncMetaDao().upsert(SyncMetaEntity(1, 18, 44L, true))
        assertTrue(context.getSharedPreferences("record_cache_backend_owner", Context.MODE_PRIVATE)
            .edit().putString("backend", "KONOMITV").putBoolean("pending", false).commit())
        val provider = Mockito.mock(RecordProvider::class.java)
        val settings = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settings.backendType).thenReturn(selectedBackend)
        val actual = RecordSyncEngine(provider, db, settings, db.aiSeriesDictionaryDao(), context)
        val ready = RecordSyncEngine::class.java.getDeclaredField("ownerInitialized")
            .apply { isAccessible = true }.get(actual) as CompletableDeferred<*>
        withTimeout(10_000L) { ready.await() }
        assertTrue(actual.recordCacheReady.value)

        val field = RecordSyncEngine::class.java.getDeclaredField("syncMutex")
            .apply { isAccessible = true }
        val raw = field.get(actual) as Mutex
        val checked = CountDownLatch(1)
        val smartLockEntered = CompletableDeferred<Unit>()
        val switchLockEntered = CompletableDeferred<Unit>()
        val releaseSwitchLock = CompletableDeferred<Unit>()
        val gateCalls = java.util.concurrent.atomic.AtomicInteger()

        // The outer check saw a free lock, but a competing request acquired
        // the underlying mutex before smartSync attempted its inner lock.
        field.set(actual, object : Mutex by raw {
            override val isLocked: Boolean
                get() {
                    val wasLocked = raw.isLocked
                    if (!wasLocked) check(raw.tryLock())
                    checked.countDown()
                    return wasLocked
                }

            override suspend fun lock(owner: Any?) {
                when (gateCalls.incrementAndGet()) {
                    1 -> smartLockEntered.complete(Unit)
                    2 -> {
                        switchLockEntered.complete(Unit)
                        releaseSwitchLock.await()
                    }
                }
                raw.lock(owner)
            }
        })
        var fixtureOwnsRaw = false
        try {
            val smart = async(Dispatchers.IO) { actual.smartSync() }
            assertTrue("outer check must be reached", checked.await(15, TimeUnit.SECONDS))
            fixtureOwnsRaw = true
            // This signal is from smartSync's own lock(), not from switchBackend.
            withTimeout(15_000L) { smartLockEntered.await() }
            assertFalse("smartSync must actually be suspended on raw lock", smart.isCompleted)
            val switching = async(Dispatchers.IO) {
                actual.switchBackend { selectedBackend.value = "EDCB" }
            }
            withTimeout(15_000L) { switchLockEntered.await() }
            val flag = RecordSyncEngine::class.java.getDeclaredField("switchingBackend")
                .apply { isAccessible = true }
            assertTrue(flag.getBoolean(actual))
            raw.unlock()
            fixtureOwnsRaw = false
            withTimeout(15_000L) { smart.await() }
            Mockito.verifyNoInteractions(provider)
            assertEquals("old recording rows may not be touched before the legitimate switch", listOf(19),
                db.recordedProgramDao().getAllIds())
            releaseSwitchLock.complete(Unit)
            withTimeout(15_000L) { switching.await() }
            assertEquals("EDCB", selectedBackend.value)
        } finally {
            releaseSwitchLock.complete(Unit)
            if (fixtureOwnsRaw) raw.unlock()
        }
    }

}
