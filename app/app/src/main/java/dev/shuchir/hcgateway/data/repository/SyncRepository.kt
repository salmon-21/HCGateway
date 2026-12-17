package dev.shuchir.hcgateway.data.repository

import com.google.gson.Gson
import dev.shuchir.hcgateway.data.local.PreferencesRepository
import dev.shuchir.hcgateway.data.remote.ApiService
import dev.shuchir.hcgateway.data.remote.DeleteRequest
import dev.shuchir.hcgateway.data.remote.SyncRequest
import dev.shuchir.hcgateway.domain.model.RECORD_TYPES
import dev.shuchir.hcgateway.domain.model.SyncState
import dev.shuchir.hcgateway.domain.model.TypeSyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import retrofit2.HttpException
import retrofit2.Response
import timber.log.Timber
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

@Singleton
class SyncRepository @Inject constructor(
    private val healthConnectRepository: HealthConnectRepository,
    private val apiService: ApiService,
    private val preferencesRepository: PreferencesRepository,
    private val gson: Gson,
) {
    companion object {
        const val MIN_SYNC_DISPLAY_MS = 1000L
        private const val DEFAULT_LOOKBACK_DAYS = 29L
    }

    private val _syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    // The repository owns every sync, whoever starts it (UI or SyncWorker): an
    // application-lifetime scope means a UI sync survives the Activity, and one
    // job slot means cancel() stops whichever sync is running and a second
    // caller joins it instead of starting a concurrent one.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Guards syncJob, cancelled and every _syncState write made by a run, so a
    // late progress/Done write can't land after cancel() set Cancelled.
    private val lock = Any()
    @Volatile private var syncJob: Deferred<Boolean>? = null
    @Volatile private var currentTypeResults = mutableListOf<TypeSyncResult>()
    @Volatile private var currentRecordCount = 0

    // Identifies a run in its coroutine context (inherited by every child), so a run
    // that was abandoned after a timeout but is still unwinding can't write state
    // over the run that replaced it. Guarded by lock.
    private class RunId(val id: Int) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<RunId>
    }
    private var currentRunId = 0

    val isSyncing: Boolean get() = syncJob?.isActive == true

    /** UI entry point: starts a sync in the repository's scope, or does nothing if one is running. */
    fun startSync(customStartDate: LocalDate? = null, customEndDate: LocalDate? = null) {
        startOrJoin(customStartDate, customEndDate)
    }

    /**
     * Worker entry point: starts a regular sync, or joins the one already running,
     * and waits for it. Returns true if it succeeded, was skipped, or was cancelled
     * via [cancel] (a finished run, not a failure); false if it hit a failure worth
     * retrying. If the *caller* is cancelled (WorkManager stopping the worker), the
     * sync is cancelled too and the CancellationException propagates.
     */
    suspend fun syncAndAwait(): Boolean {
        val job = startOrJoin(null, null)
        return try {
            job.await()
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive) {
                Timber.i("Sync was cancelled; treating as finished")
                true
            } else {
                cancel()
                throw e
            }
        }
    }

    // Check-and-set under the lock so two callers can't both start a sync.
    private fun startOrJoin(customStartDate: LocalDate?, customEndDate: LocalDate?): Deferred<Boolean> {
        synchronized(lock) {
            syncJob?.takeIf { it.isActive }?.let { return it }
            cancelled = false
            currentRunId++
            val job = scope.async(RunId(currentRunId), start = CoroutineStart.LAZY) {
                performSync(customStartDate, customEndDate)
            }
            syncJob = job
            job.start()
            return job
        }
    }

    @Volatile
    private var cancelled = false

    fun cancel() {
        val job = synchronized(lock) {
            cancelled = true
            // typeResults is appended to under its own monitor from IO threads.
            val results = currentTypeResults.let { synchronized(it) { it.toList() } }
            _syncState.value = SyncState.Cancelled(currentRecordCount, results)
            syncJob
        }
        job?.cancel()
    }

    /**
     * Called when the worker's timeout fired: cancels the run, reports Error instead
     * of leaving Syncing/Cancelled behind, and frees the job slot even if the run is
     * stuck in a call that ignores cancellation — otherwise every later sync would
     * join the stuck one and never start.
     */
    fun abandonTimedOut(message: String) {
        val job = synchronized(lock) {
            cancelled = true
            currentRunId++ // orphan the run: any late write it makes is dropped
            _syncState.value = SyncState.Error(message)
            syncJob.also { syncJob = null }
        } ?: return
        job.cancel()
        if (!job.isCompleted) Timber.w("Abandoned a sync that has not stopped yet")
    }

    /** Cancels any running sync and waits until it has fully stopped (no more writes). */
    suspend fun cancelAndJoin() {
        val job = syncJob ?: return
        if (!job.isActive) return
        cancel()
        job.join()
    }

    // Progress updates: dropped once cancelled, including from an old run still
    // unwinding after a new one reset the flag (its coroutine is no longer active).
    private suspend fun updateSyncState(state: SyncState) {
        val context = currentCoroutineContext()
        synchronized(lock) {
            if (context.isActive && !cancelled && context[RunId]?.id == currentRunId) _syncState.value = state
        }
    }

    // Terminal states (Done/Error) are dropped if cancel() already won.
    private suspend fun setFinalState(state: SyncState) {
        val owner = currentCoroutineContext()[RunId]?.id
        synchronized(lock) { if (!cancelled && owner == currentRunId) _syncState.value = state }
    }

    // Retrofit returns a non-2xx Response without throwing, so an HTTP error would
    // otherwise be silently treated as a successful upload — advancing the changes
    // token and dropping records the server never stored. Surface it as an exception
    // so the per-type catch marks the type failed and holds the token.
    private fun Response<Unit>.orThrow() {
        if (!isSuccessful) throw HttpException(this)
    }

    // SecurityException = the type isn't granted/supported by Health Connect, so skip it
    // quietly rather than counting it as a failure.
    private fun Throwable.isUnsupportedType(): Boolean =
        this is SecurityException || cause is SecurityException ||
            message?.contains("SecurityException") == true

    // Connectivity drops and server-side (5xx) errors are transient and retriable —
    // log at warn so they don't pollute Sentry. Client errors (4xx) are real bugs.
    private fun Throwable.isTransientFailure(): Boolean =
        this is IOException || (this is HttpException && code() >= 500) || isQuotaExceeded()

    // Health Connect rate-limits API calls per app; the quota refills over time, so
    // hitting it is transient — stop, keep the progress made, and retry later.
    private fun Throwable.isQuotaExceeded(): Boolean =
        generateSequence(this) { it.cause }.any { it.message?.contains("quota exceeded", ignoreCase = true) == true }

    // Records a per-type sync failure: warn for transient causes, error otherwise.
    // A transient failure also sets [transientFailure], so performSync reports the
    // run as retryable instead of a success.
    private fun logTypeFailure(
        typeName: String,
        e: Throwable,
        failedTypes: MutableList<String>,
        transientFailure: AtomicBoolean,
    ) {
        if (e.isTransientFailure()) {
            Timber.w(e, "$typeName failed (transient)")
            transientFailure.set(true)
        } else {
            Timber.e(e, "$typeName failed")
        }
        synchronized(failedTypes) { failedTypes.add(typeName) }
    }

    private suspend fun performSync(customStartDate: LocalDate?, customEndDate: LocalDate?): Boolean {
        val granted = healthConnectRepository.grantedPermissions()
        if (!healthConnectRepository.hasAllPermissions(granted)) {
            Timber.i("Sync skipped: Health Connect permissions not granted")
            setFinalState(SyncState.Idle)
            return true
        }

        currentTypeResults = mutableListOf()
        currentRecordCount = 0
        updateSyncState(SyncState.Syncing("", 0, RECORD_TYPES.size))
        val typeResults = currentTypeResults
        val failedTypes = mutableListOf<String>()
        val transientFailure = AtomicBoolean(false)
        var totalRecords = 0
        val syncStartTime = System.currentTimeMillis()

        try {
            val settings = preferencesRepository.settings.first()

            if (customStartDate != null) {
                Timber.i("Force sync: $customStartDate → ${customEndDate ?: LocalDate.now()}")
                // Local day boundaries: the picked dates are the user's calendar days
                // (in UTC, JST lost the first 9 hours of the start day).
                val zone = ZoneId.systemDefault()
                val startTime = customStartDate.atStartOfDay(zone).toInstant()
                val endTime = (customEndDate ?: LocalDate.now()).plusDays(1)
                    .atStartOfDay(zone).toInstant()
                // A custom range says nothing about changes outside it, so the
                // changes token is left alone: the next delta sync still picks up
                // whatever was pending.
                totalRecords = fullSync(
                    startTime, endTime, typeResults, failedTypes, transientFailure, granted,
                    refreshToken = false,
                )
            } else if (settings.fullSyncMode) {
                Timber.i("Full sync (${DEFAULT_LOOKBACK_DAYS}d lookback)")
                val startTime = Instant.now().minus(java.time.Duration.ofDays(DEFAULT_LOOKBACK_DAYS))
                totalRecords = fullSync(startTime, Instant.now(), typeResults, failedTypes, transientFailure, granted)
            } else if (settings.changesToken.isNotBlank()) {
                Timber.i("Delta sync")
                totalRecords = deltaSync(settings.changesToken, typeResults, failedTypes, transientFailure, granted)
            } else {
                Timber.i("Initial full sync (no changes token)")
                val startTime = Instant.now().minus(java.time.Duration.ofDays(DEFAULT_LOOKBACK_DAYS))
                totalRecords = fullSync(startTime, Instant.now(), typeResults, failedTypes, transientFailure, granted)
            }

            // Ensure minimum display time for progress animation
            val elapsed = System.currentTimeMillis() - syncStartTime
            if (elapsed < MIN_SYNC_DISPLAY_MS) {
                kotlinx.coroutines.delay(MIN_SYNC_DISPLAY_MS - elapsed)
            }

            // A transient failure (server down, network drop, 5xx) means data is
            // still pending: leave lastSync alone and return false so the worker
            // retries with backoff. 4xx-only failures are permanent for that type,
            // so they count as a finished run — otherwise one bad type would make
            // the worker retry forever.
            val retryable = transientFailure.get()
            if (!retryable) {
                preferencesRepository.updateLastSync(System.currentTimeMillis())
            }
            if (typeResults.isNotEmpty()) {
                preferencesRepository.updateLastSyncResults(gson.toJson(typeResults))
            }
            val totalElapsed = System.currentTimeMillis() - syncStartTime
            Timber.i(
                "Sync done: $totalRecords records in ${totalElapsed}ms, ${failedTypes.size} failed" +
                    if (retryable) " (transient, will retry)" else ""
            )
            // Still Done (not Error) so the UI lists exactly which types failed.
            setFinalState(SyncState.Done(totalRecords, typeResults, failedTypes))
            return !retryable
        } catch (e: CancellationException) {
            Timber.i("Sync cancelled")
            // cancel() normally set Cancelled already; this covers any other path
            // so the state can never stay stuck on Syncing.
            val owner = currentCoroutineContext()[RunId]?.id
            synchronized(lock) {
                if (owner == currentRunId && _syncState.value is SyncState.Syncing) {
                    val results = synchronized(typeResults) { typeResults.toList() }
                    _syncState.value = SyncState.Cancelled(currentRecordCount, results)
                }
            }
            if (typeResults.isNotEmpty()) {
                preferencesRepository.updateLastSyncResults(gson.toJson(typeResults))
            }
            throw e
        } catch (e: Exception) {
            // Transient connectivity / server (5xx) failures are normal and retriable —
            // log at warn so they don't pollute Sentry. Everything else is a real error.
            if (e.isTransientFailure()) {
                Timber.w(e, "Sync error (transient)")
            } else {
                Timber.e(e, "Sync error")
            }
            setFinalState(SyncState.Error(e.message ?: "Sync failed"))
            return false
        }
    }

    private suspend fun fullSync(
        startTime: Instant,
        endTime: Instant,
        typeResults: MutableList<TypeSyncResult>,
        failedTypes: MutableList<String>,
        transientFailure: AtomicBoolean,
        granted: Set<String>,
        refreshToken: Boolean = true,
    ): Int {
        val completed = AtomicInteger(0)
        val totalRecordsAtomic = AtomicInteger(0)

        // Take the token *before* reading: anything written while the read is in
        // flight then shows up in the next delta sync instead of falling between
        // the read and a token taken afterwards.
        val newToken = if (refreshToken) {
            try {
                healthConnectRepository.getChangesToken(granted)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to get changes token")
                null
            }
        } else null

        // Pipeline: for each type, read pages into a channel while a sender coroutine
        // uploads them in parallel. This overlaps HC API reads with API server uploads.
        // All types run concurrently — empty types complete instantly.
        coroutineScope {
            RECORD_TYPES.map { type ->
                async(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        // Capacity 3: with 1 the reader blocked on every page until its
                        // upload finished, serialising read and upload on slow networks.
                        // 3 pages ≈ a few MB of JSON at most — bounded memory, real overlap.
                        val channel = kotlinx.coroutines.channels.Channel<Pair<com.google.gson.JsonElement, Int>>(3)
                        var typeTotal = 0

                        var readerError: Exception? = null

                        // Producer: read pages from Health Connect
                        // Start/end logs per type and side: the 12-10 hang left no
                        // trace of where it stopped, so the next one must.
                        val reader = launch {
                            Timber.d("${type.name}: read start")
                            try {
                                val read = healthConnectRepository.readRecordsPaged(
                                    type.recordClass, startTime, endTime,
                                ) { page ->
                                    coroutineContext.ensureActive()
                                    val json = healthConnectRepository.recordsToJson(page)
                                    typeTotal += page.size
                                    channel.send(json to page.size)
                                }
                                Timber.d("${type.name}: read end ($read records)")
                            } catch (e: CancellationException) {
                                Timber.d("${type.name}: read cancelled")
                                throw e
                            } catch (e: Exception) {
                                Timber.d("${type.name}: read failed: ${e.javaClass.simpleName}")
                                readerError = e
                            } finally {
                                channel.close()
                            }
                        }

                        // Consumer: upload pages to API server
                        Timber.d("${type.name}: upload start")
                        var uploadedPages = 0
                        try {
                            for ((json, pageSize) in channel) {
                                coroutineContext.ensureActive()
                                Timber.d("${type.name}: uploading page ${uploadedPages + 1} ($pageSize records)")
                                apiService.syncRecords(type.name, SyncRequest(json)).orThrow()
                                uploadedPages++
                                val synced = totalRecordsAtomic.addAndGet(pageSize)
                                currentRecordCount = synced
                                updateSyncState(SyncState.Syncing(
                                    type.name, completed.get(), RECORD_TYPES.size, synced,
                                ))
                            }
                            Timber.d("${type.name}: upload end ($uploadedPages pages)")
                        } catch (e: Exception) {
                            Timber.d("${type.name}: upload stopped after $uploadedPages pages: ${e.javaClass.simpleName}")
                            // A failed upload stops consuming, so the reader would block
                            // forever on send() once the channel fills — and this async
                            // (hence awaitAll) waits on its child. Stop it explicitly.
                            reader.cancel()
                            throw e
                        }

                        reader.join()
                        readerError?.let { throw it }

                        if (typeTotal > 0) {
                            Timber.i("${type.name}: $typeTotal records")
                            synchronized(typeResults) {
                                typeResults.add(TypeSyncResult(type.name, typeTotal))
                            }
                        }
                    } catch (e: CancellationException) {
                        // Cancellation isn't a type failure — rethrow so it propagates to
                        // awaitAll() instead of being logged as an error and marked failed.
                        throw e
                    } catch (e: Exception) {
                        if (e.isUnsupportedType()) {
                            Timber.i("${type.name}: skipped (unsupported)")
                        } else {
                            logTypeFailure(type.name, e, failedTypes, transientFailure)
                        }
                    }
                    val done = completed.incrementAndGet()
                    updateSyncState(SyncState.Syncing(
                        type.name, done, RECORD_TYPES.size, totalRecordsAtomic.get(),
                    ))
                }
            }.awaitAll()
        }

        // Only save the token when every supported type succeeded. If we
        // save it after a partial failure, the next delta sync will believe
        // those records are already uploaded and skip them.
        if (newToken == null) {
            // Custom range, or the token couldn't be obtained (logged above).
        } else if (failedTypes.isEmpty()) {
            preferencesRepository.updateChangesToken(newToken)
            Timber.i("Changes token saved")
        } else {
            Timber.w("Skipping changes token update: ${failedTypes.size} types failed (${failedTypes.joinToString()})")
        }

        return totalRecordsAtomic.get()
    }

    private suspend fun deltaSync(
        changesToken: String,
        typeResults: MutableList<TypeSyncResult>,
        failedTypes: MutableList<String>,
        transientFailure: AtomicBoolean,
        granted: Set<String>,
    ): Int {
        val totalRecordsAtomic = AtomicInteger(0)
        // Per-type totals across pages, folded into typeResults at the end.
        val perType = mutableMapOf<String, Int>()
        var pages = 0

        // Unknown total until the last page, so progress reports records only.
        updateSyncState(SyncState.Syncing("", 0, 0))

        // Page by page: upload each page, then save the token that resumes after it.
        // Reading the whole backlog first meant a weeks-old token exhausted the
        // Health Connect API quota before anything was uploaded or saved, so every
        // run restarted from the same token and never finished.
        val expired = try {
            !healthConnectRepository.getChangesPaged(changesToken) { upserts, nextToken, _ ->
                Timber.d("Delta page ${pages + 1} read: ${upserts.entries.joinToString { "${it.key}=${it.value.size}" }}")
                coroutineScope {
                    upserts.map { (typeName, records) ->
                        async {
                            if (records.isEmpty()) return@async
                            try {
                                val json = healthConnectRepository.recordsToJson(records)
                                Timber.d("$typeName: upload start (${records.size} records)")
                                apiService.syncRecords(typeName, SyncRequest(json)).orThrow()
                                Timber.d("$typeName: upload end")
                                currentRecordCount = totalRecordsAtomic.addAndGet(records.size)
                                synchronized(perType) { perType.merge(typeName, records.size, Int::plus) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (e.isUnsupportedType()) {
                                    Timber.i("$typeName: skipped (unsupported)")
                                } else {
                                    logTypeFailure(typeName, e, failedTypes, transientFailure)
                                }
                            }
                            updateSyncState(SyncState.Syncing(typeName, 0, 0, totalRecordsAtomic.get()))
                        }
                    }.awaitAll()
                }
                // Only advance the token when every type on the page succeeded —
                // a failed page must be re-read next time, not silently dropped.
                if (failedTypes.isNotEmpty()) {
                    Timber.w("Stopping delta sync: ${failedTypes.size} types failed (${failedTypes.joinToString()})")
                    false
                } else {
                    if (nextToken.isNotBlank()) preferencesRepository.updateChangesToken(nextToken)
                    pages++
                    Timber.d("Delta page $pages done, token saved")
                    true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!e.isQuotaExceeded()) throw e
            // Pages uploaded so far are saved; the next run resumes from there.
            Timber.w("Health Connect API quota exceeded after $pages pages; will resume")
            transientFailure.set(true)
            synchronized(failedTypes) { failedTypes.add("Health Connect quota") }
            false
        } finally {
            synchronized(typeResults) {
                perType.forEach { (type, count) -> typeResults.add(TypeSyncResult(type, count)) }
            }
        }

        if (expired) {
            preferencesRepository.updateChangesToken("")
            val startTime = Instant.now().minus(java.time.Duration.ofDays(DEFAULT_LOOKBACK_DAYS))
            return fullSync(startTime, Instant.now(), typeResults, failedTypes, transientFailure, granted)
        }

        Timber.i("Delta sync: $pages pages, ${totalRecordsAtomic.get()} records")
        return totalRecordsAtomic.get()
    }

    suspend fun deleteRecords(recordType: String, uuids: List<String>) {
        try {
            apiService.deleteRecords(recordType, DeleteRequest(uuids))
        } catch (_: Exception) { }

        val typeInfo = RECORD_TYPES.find { it.name == recordType } ?: return
        try {
            healthConnectRepository.deleteRecordsByIds(typeInfo.recordClass, uuids)
        } catch (_: Exception) { }
    }

    fun resetState() {
        _syncState.value = SyncState.Idle
    }
}
