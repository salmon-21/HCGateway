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
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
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

    private var syncJob: Job? = null
    private var currentTypeResults = mutableListOf<TypeSyncResult>()
    @Volatile private var currentRecordCount = 0

    val isSyncing: Boolean get() = syncJob?.isActive == true

    /** Returns true if the sync succeeded (or was skipped); false if it failed and is worth retrying. */
    suspend fun sync(customStartDate: LocalDate? = null, customEndDate: LocalDate? = null): Boolean {
        if (isSyncing) return true
        return performSync(customStartDate, customEndDate)
    }

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
        syncJob?.cancel()
        syncJob = null
        _syncState.value = SyncState.Cancelled(currentRecordCount, currentTypeResults.toList())
    }

    fun setSyncJob(job: Job) {
        syncJob = job
    }

    private fun updateSyncState(state: SyncState) {
        if (!cancelled) _syncState.value = state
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
        this is IOException || (this is HttpException && code() >= 500)

    // Records a per-type sync failure: warn for transient causes, error otherwise.
    private fun logTypeFailure(typeName: String, e: Throwable, failedTypes: MutableList<String>) {
        if (e.isTransientFailure()) {
            Timber.w(e, "$typeName failed (transient)")
        } else {
            Timber.e(e, "$typeName failed")
        }
        synchronized(failedTypes) { failedTypes.add(typeName) }
    }

    private suspend fun performSync(customStartDate: LocalDate?, customEndDate: LocalDate?): Boolean {
        cancelled = false

        val granted = healthConnectRepository.grantedPermissions()
        if (!healthConnectRepository.hasAllPermissions(granted)) {
            Timber.i("Sync skipped: Health Connect permissions not granted")
            _syncState.value = SyncState.Idle
            return true
        }

        _syncState.value = SyncState.Syncing("", 0, RECORD_TYPES.size)
        currentTypeResults = mutableListOf()
        currentRecordCount = 0
        val typeResults = currentTypeResults
        val failedTypes = mutableListOf<String>()
        var totalRecords = 0
        val syncStartTime = System.currentTimeMillis()

        try {
            val settings = preferencesRepository.settings.first()

            if (customStartDate != null) {
                Timber.i("Force sync: $customStartDate → ${customEndDate ?: LocalDate.now()}")
                val startTime = customStartDate.atStartOfDay(ZoneId.of("UTC")).toInstant()
                val endTime = (customEndDate ?: LocalDate.now()).plusDays(1)
                    .atStartOfDay(ZoneId.of("UTC")).toInstant()
                // A custom range says nothing about changes outside it, so the
                // changes token is left alone: the next delta sync still picks up
                // whatever was pending.
                totalRecords = fullSync(
                    startTime, endTime, typeResults, failedTypes, granted, refreshToken = false,
                )
            } else if (settings.fullSyncMode) {
                Timber.i("Full sync (${DEFAULT_LOOKBACK_DAYS}d lookback)")
                val startTime = Instant.now().minus(java.time.Duration.ofDays(DEFAULT_LOOKBACK_DAYS))
                totalRecords = fullSync(startTime, Instant.now(), typeResults, failedTypes, granted)
            } else if (settings.changesToken.isNotBlank()) {
                Timber.i("Delta sync")
                totalRecords = deltaSync(settings.changesToken, typeResults, failedTypes, granted)
            } else {
                Timber.i("Initial full sync (no changes token)")
                val startTime = Instant.now().minus(java.time.Duration.ofDays(DEFAULT_LOOKBACK_DAYS))
                totalRecords = fullSync(startTime, Instant.now(), typeResults, failedTypes, granted)
            }

            // Ensure minimum display time for progress animation
            val elapsed = System.currentTimeMillis() - syncStartTime
            if (elapsed < MIN_SYNC_DISPLAY_MS) {
                kotlinx.coroutines.delay(MIN_SYNC_DISPLAY_MS - elapsed)
            }

            preferencesRepository.updateLastSync(System.currentTimeMillis())
            if (typeResults.isNotEmpty()) {
                preferencesRepository.updateLastSyncResults(gson.toJson(typeResults))
            }
            val totalElapsed = System.currentTimeMillis() - syncStartTime
            Timber.i("Sync done: $totalRecords records in ${totalElapsed}ms, ${failedTypes.size} failed")
            _syncState.value = SyncState.Done(totalRecords, typeResults, failedTypes)
            return true
        } catch (e: CancellationException) {
            Timber.i("Sync cancelled")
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
            _syncState.value = SyncState.Error(e.message ?: "Sync failed")
            return false
        }
    }

    private suspend fun fullSync(
        startTime: Instant,
        endTime: Instant,
        typeResults: MutableList<TypeSyncResult>,
        failedTypes: MutableList<String> = mutableListOf(),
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
                        val reader = launch {
                            try {
                                healthConnectRepository.readRecordsPaged(
                                    type.recordClass, startTime, endTime,
                                ) { page ->
                                    coroutineContext.ensureActive()
                                    val json = healthConnectRepository.recordsToJson(page)
                                    typeTotal += page.size
                                    channel.send(json to page.size)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                readerError = e
                            } finally {
                                channel.close()
                            }
                        }

                        // Consumer: upload pages to API server
                        try {
                            for ((json, pageSize) in channel) {
                                coroutineContext.ensureActive()
                                apiService.syncRecords(type.name, SyncRequest(json)).orThrow()
                                val synced = totalRecordsAtomic.addAndGet(pageSize)
                                currentRecordCount = synced
                                updateSyncState(SyncState.Syncing(
                                    type.name, completed.get(), RECORD_TYPES.size, synced,
                                ))
                            }
                        } catch (e: Exception) {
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
                            logTypeFailure(type.name, e, failedTypes)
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
        failedTypes: MutableList<String> = mutableListOf(),
        granted: Set<String>,
    ): Int {
        var totalRecords = 0

        val result = healthConnectRepository.getChanges(changesToken)

        if (result.tokenExpired) {
            preferencesRepository.updateChangesToken("")
            val startTime = Instant.now().minus(java.time.Duration.ofDays(DEFAULT_LOOKBACK_DAYS))
            return fullSync(startTime, Instant.now(), typeResults, failedTypes, granted)
        }

        val completed = AtomicInteger(0)
        val totalRecordsAtomic = AtomicInteger(0)
        val totalTypes = result.upsertedRecords.size

        updateSyncState(SyncState.Syncing("", 0, totalTypes))

        coroutineScope {
            result.upsertedRecords.map { (typeName, records) ->
                async {
                    if (records.isNotEmpty()) {
                        try {
                            val json = healthConnectRepository.recordsToJson(records)
                            apiService.syncRecords(typeName, SyncRequest(json)).orThrow()
                            totalRecordsAtomic.addAndGet(records.size)
                            currentRecordCount = totalRecordsAtomic.get()
                            synchronized(typeResults) {
                                typeResults.add(TypeSyncResult(typeName, records.size))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (e.isUnsupportedType()) {
                                Timber.i("$typeName: skipped (unsupported)")
                            } else {
                                logTypeFailure(typeName, e, failedTypes)
                            }
                        }
                    }
                    val done = completed.incrementAndGet()
                    updateSyncState(SyncState.Syncing(
                        typeName, done, totalTypes, totalRecordsAtomic.get(),
                    ))
                }
            }.awaitAll()
        }

        totalRecords = totalRecordsAtomic.get()

        // Only advance the token when every supported type succeeded — partial
        // failures must be retried on the next delta sync, not silently dropped.
        if (result.nextToken.isNotBlank() && failedTypes.isEmpty()) {
            preferencesRepository.updateChangesToken(result.nextToken)
        } else if (failedTypes.isNotEmpty()) {
            Timber.w("Skipping changes token update: ${failedTypes.size} types failed (${failedTypes.joinToString()})")
        }

        return totalRecords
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
