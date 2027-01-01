package id.tmpa.telegramautobackup.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.TelegramBackupApp
import id.tmpa.telegramautobackup.data.db.UploadErrorCategory
import id.tmpa.telegramautobackup.data.db.UploadQueueDao
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository
import id.tmpa.telegramautobackup.domain.ActiveUploadProgress
import id.tmpa.telegramautobackup.domain.FileUploadRoute
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier
import id.tmpa.telegramautobackup.tdlib.MediaUploadFileHelper
import id.tmpa.telegramautobackup.tdlib.TdAuthState
import id.tmpa.telegramautobackup.tdlib.TdClientManager
import id.tmpa.telegramautobackup.tdlib.TdException
import id.tmpa.telegramautobackup.tdlib.TdMessageCheckResult
import id.tmpa.telegramautobackup.tdlib.TdTimeoutWithMessageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Smart Parallel Upload Worker (WorkManager + Foreground Service dataSync).
 *
 * Fitur keandalan & paralelisme:
 * - Maksimal 2 upload aktif bersamaan (concurrency = 2).
 * - Memprioritaskan file PENDING dengan ukuran byte (sizeBytes) terbesar → terkecil.
 * - File dengan ukuran tidak diketahui (<= 0 byte) diletakkan setelah seluruh ukuran valid.
 * - Klaim baris atomik di dalam transaksi Room sehingga dua slot tidak pernah mengklaim file sama.
 * - Pengisian ulang slot instan: begitu satu slot selesai atau gagal, slot kosong langsung
 *   mengambil file terbesar berikutnya tanpa menunggu slot lain selesai.
 * - Status per-file independen (PENDING, UPLOADING, UPLOADED, RETRY, FAILED, SKIPPED);
 *   kegagalan satu file tidak menghentikan file lain yang sedang berjalan.
 * - Tidak pernah mengunggah ulang item UPLOADED maupun menghapus data antrean/sesi TDLib.
 * - Memeriksa status pesan TDLib (GetMessageLocally/GetMessage) sebelum kirim ulang.
 * - Menghormati FLOOD_WAIT global dan melanjutkan antrean besar melalui continuation worker.
 */
class MediaBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // Cegah dua instance worker berjalan bersamaan.
        if (!uploadMutex.tryLock()) {
            return Result.success()
        }

        try {
            return executeUploadRun()
        } finally {
            clearActiveUploads()
            uploadMutex.unlock()
        }
    }

    private suspend fun executeUploadRun(): Result {
        val app = applicationContext as TelegramBackupApp
        val settingsRepo = app.settingsRepository
        val settings = settingsRepo.current()
        if (settings.isPaused) {
            return Result.success()
        }

        val hasSafSources = settings.safFolderUris.isNotEmpty() || settings.safFileUris.isNotEmpty()
        if (!MediaPermissionHelper.hasAnyMediaAccess(applicationContext) && !hasSafSources) {
            return Result.success()
        }

        val dao = app.database.uploadQueueDao()
        val nowStart = System.currentTimeMillis()
        // Pulihkan item UPLOADING yang tertinggal saat proses/HP berhenti (tdLocalMessageId tetap dipertahankan).
        dao.resetStuckUploading(nowStart)

        // Hormati global FLOOD_WAIT dari Telegram yang masih berlaku.
        if (settings.floodWaitUntilMillis > nowStart) {
            BackupScheduler.enqueueDelayedRetry(
                context = applicationContext,
                networkMode = settings.networkMode,
                delayMillis = settings.floodWaitUntilMillis - nowStart
            )
            return Result.success()
        } else if (settings.floodWaitUntilMillis > 0L) {
            settingsRepo.clearFloodWait()
        }

        // Jika offline atau jaringan tidak sesuai mode (mis. data seluler saat WIFI_ONLY), jangan tandai gagal.
        if (!app.networkMonitor.isAllowed(settings.networkMode)) {
            return Result.success()
        }

        val unfinishedBeforeRun = dao.countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
        if (unfinishedBeforeRun == 0) {
            return Result.success()
        }

        setForegroundSafe(
            title = "Telegram Auto Backup (0/$MAX_CONCURRENCY)",
            text = "Menyiapkan upload prioritas terbesar ($unfinishedBeforeRun tersisa)..."
        )

        MediaUploadFileHelper.cleanupOldStagedFiles(applicationContext)

        val tdManager = app.tdClientManager
        if (!tdManager.hasCredentials()) {
            return Result.success()
        }
        tdManager.startIfReady()

        if (!waitForAuthReady(tdManager)) {
            val state = tdManager.authState.value
            return when (state) {
                is TdAuthState.Error -> Result.success()
                else -> {
                    if (state is TdAuthState.Initializing ||
                        state is TdAuthState.WaitingParameters ||
                        state is TdAuthState.Closing ||
                        state is TdAuthState.Closed
                    ) {
                        BackupScheduler.enqueueDelayedRetry(
                            context = applicationContext,
                            networkMode = settings.networkMode,
                            delayMillis = AUTH_RETRY_DELAY_MS
                        )
                    }
                    Result.success()
                }
            }
        }

        val runStartedAt = System.currentTimeMillis()
        val skippedThisPassIds = ConcurrentHashMap.newKeySet<Long>()
        val activeProgressMap = ConcurrentHashMap<Long, ActiveUploadProgress>()
        val pausedForNetwork = AtomicBoolean(false)
        val pausedForFloodWait = AtomicBoolean(false)
        val pausedForPermission = AtomicBoolean(false)
        val stopLaunchingNew = AtomicBoolean(false)
        val lastNotificationAt = AtomicLong(0L)
        val notificationMutex = Mutex()
        val processedCount = AtomicInteger(0)
        var uploadedInBatch = 0

        suspend fun publishNotification(force: Boolean = false, remainingHint: Int? = null) {
            val now = System.currentTimeMillis()
            val prev = lastNotificationAt.get()
            if (!force && now - prev < NOTIFICATION_THROTTLE_MS) return
            if (!force && !lastNotificationAt.compareAndSet(prev, now)) return
            if (force) lastNotificationAt.set(now)

            notificationMutex.withLock {
                val snapshot = activeProgressMap.values
                    .sortedWith(
                        compareByDescending<ActiveUploadProgress> { it.hasKnownSize }
                            .thenByDescending { it.sizeBytes }
                            .thenBy { it.startedAtMillis }
                    )
                _activeUploads.value = snapshot

                val remaining = remainingHint ?: runCatching {
                    dao.countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
                }.getOrDefault(snapshot.size)

                if (snapshot.isEmpty()) {
                    setForegroundSafe(
                        title = "Telegram Auto Backup (0/$MAX_CONCURRENCY)",
                        text = if (remaining > 0) {
                            "Menyiapkan file berikutnya ($remaining tersisa)..."
                        } else {
                            "Menyelesaikan batch upload..."
                        },
                        progress = null
                    )
                    return@withLock
                }

                val summaryText = snapshot.joinToString(" · ") { slot ->
                    if (slot.hasKnownSize) {
                        "${slot.displayName} (${slot.progressPercent}%)"
                    } else {
                        slot.displayName
                    }
                }
                val knownSlots = snapshot.filter { it.hasKnownSize }
                val avgProgress = if (knownSlots.isNotEmpty()) {
                    knownSlots.sumOf { it.progressPercent } / knownSlots.size
                } else {
                    null
                }
                setForegroundSafe(
                    title = "Mengunggah ${snapshot.size}/$MAX_CONCURRENCY · $remaining tersisa",
                    text = summaryText,
                    progress = avgProgress,
                    maxProgress = 100
                )
            }
        }

        supervisorScope {
            val outcomes = Channel<SlotOutcome>(capacity = Channel.UNLIMITED)
            val activeJobs = mutableMapOf<Long, Job>()

            try {
                while (true) {
                    // 1. Isi slot yang kosong (maksimal 2 aktif bersamaan) selama kondisi masih memungkinkan.
                    while (!stopLaunchingNew.get() &&
                        activeJobs.size < MAX_CONCURRENCY &&
                        processedCount.get() < MAX_ITEMS_PER_BATCH &&
                        System.currentTimeMillis() - runStartedAt < MAX_RUN_DURATION_MS
                    ) {
                        val liveSettings = settingsRepo.current()
                        if (isStopped || liveSettings.isPaused) {
                            stopLaunchingNew.set(true)
                            break
                        }
                        val liveHasSaf = liveSettings.safFolderUris.isNotEmpty() || liveSettings.safFileUris.isNotEmpty()
                        if (!MediaPermissionHelper.hasAnyMediaAccess(applicationContext) && !liveHasSaf) {
                            pausedForPermission.set(true)
                            stopLaunchingNew.set(true)
                            break
                        }
                        if (!app.networkMonitor.isAllowed(liveSettings.networkMode)) {
                            pausedForNetwork.set(true)
                            stopLaunchingNew.set(true)
                            break
                        }

                        val excludedIds = HashSet<Long>(skippedThisPassIds.size + activeJobs.size).apply {
                            addAll(skippedThisPassIds)
                            addAll(activeJobs.keys)
                        }
                        val claimNow = System.currentTimeMillis()
                        val claimed = dao.claimNextEligibleForUpload(
                            excludedIds = excludedIds,
                            maxRetries = SmartBackupPolicy.MAX_RETRIES,
                            nowMillis = claimNow
                        ) ?: break

                        processedCount.incrementAndGet()
                        activeProgressMap[claimed.id] = ActiveUploadProgress(
                            id = claimed.id,
                            displayName = claimed.displayName,
                            sizeBytes = claimed.sizeBytes,
                            uploadedBytes = 0L,
                            mediaKind = claimed.mediaKind,
                            startedAtMillis = claimNow
                        )
                        publishNotification(force = true)

                        val job = launch {
                            val outcome = executeSingleSlot(
                                app = app,
                                dao = dao,
                                tdManager = tdManager,
                                settingsRepo = settingsRepo,
                                item = claimed,
                                onProgressUpdate = { uploadedBytes ->
                                    val safeBytes = uploadedBytes.coerceAtLeast(0L)
                                    activeProgressMap.computeIfPresent(claimed.id) { _, existing ->
                                        existing.copy(uploadedBytes = safeBytes)
                                    }
                                    _activeUploads.value = activeProgressMap.values
                                        .sortedWith(
                                            compareByDescending<ActiveUploadProgress> { it.hasKnownSize }
                                                .thenByDescending { it.sizeBytes }
                                                .thenBy { it.startedAtMillis }
                                        )
                                    dao.updateUploadedBytes(
                                        claimed.id,
                                        safeBytes,
                                        System.currentTimeMillis()
                                    )
                                    publishNotification(force = false)
                                }
                            )
                            outcomes.send(outcome)
                        }
                        activeJobs[claimed.id] = job
                    }

                    // 2. Jika tidak ada job aktif tersisa, selesai.
                    if (activeJobs.isEmpty()) {
                        break
                    }

                    // 3. Tunggu SATU slot saja yang selesai agar slot kosong langsung diisi file terbesar berikutnya.
                    val outcome = outcomes.receive()
                    activeJobs.remove(outcome.itemId)
                    activeProgressMap.remove(outcome.itemId)

                    when (outcome.kind) {
                        SlotOutcomeKind.UPLOADED -> uploadedInBatch++
                        SlotOutcomeKind.SKIPPED_PERMANENT -> Unit
                        SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS -> {
                            skippedThisPassIds.add(outcome.itemId)
                        }
                        SlotOutcomeKind.PAUSE_NETWORK -> {
                            skippedThisPassIds.add(outcome.itemId)
                            pausedForNetwork.set(true)
                            stopLaunchingNew.set(true)
                        }
                        SlotOutcomeKind.PAUSE_FLOOD_WAIT -> {
                            skippedThisPassIds.add(outcome.itemId)
                            pausedForFloodWait.set(true)
                            stopLaunchingNew.set(true)
                        }
                        SlotOutcomeKind.PAUSE_PERMISSION -> {
                            skippedThisPassIds.add(outcome.itemId)
                            pausedForPermission.set(true)
                            stopLaunchingNew.set(true)
                        }
                        SlotOutcomeKind.CANCELLED -> {
                            skippedThisPassIds.add(outcome.itemId)
                            stopLaunchingNew.set(true)
                        }
                    }

                    publishNotification(force = true)
                }
            } finally {
                activeProgressMap.clear()
                clearActiveUploads()
                outcomes.close()
            }
        }

        scheduleNextWorkIfNeeded(
            app = app,
            dao = dao,
            pausedForNetwork = pausedForNetwork.get(),
            pausedForFloodWait = pausedForFloodWait.get(),
            pausedForPermission = pausedForPermission.get()
        )

        return Result.success()
    }

    private enum class SlotOutcomeKind {
        UPLOADED,
        SKIPPED_PERMANENT,
        RETRY_OR_FAILED_THIS_PASS,
        PAUSE_NETWORK,
        PAUSE_FLOOD_WAIT,
        PAUSE_PERMISSION,
        CANCELLED
    }

    private data class SlotOutcome(
        val itemId: Long,
        val kind: SlotOutcomeKind
    )

    private suspend fun executeSingleSlot(
        app: TelegramBackupApp,
        dao: UploadQueueDao,
        tdManager: TdClientManager,
        settingsRepo: BackupSettingsRepository,
        item: UploadQueueEntity,
        onProgressUpdate: suspend (Long) -> Unit
    ): SlotOutcome = coroutineScope {
        // 1. Jika item sudah memiliki tdLocalMessageId, periksa status pesan TDLib terlebih dahulu (cegah duplikasi).
        if (item.tdLocalMessageId != null) {
            val existingOutcome = try {
                handleExistingTdMessage(
                    dao = dao,
                    tdManager = tdManager,
                    settingsRepo = settingsRepo,
                    item = item,
                    onProgressUpdate = { uploadedBytes ->
                        launch { onProgressUpdate(uploadedBytes) }
                    }
                )
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    dao.resetSingleUploadingToPending(item.id, System.currentTimeMillis())
                }
                throw ce
            }
            if (existingOutcome != null) {
                return@coroutineScope existingOutcome
            }
        }

        var stagedFile: File? = null
        var lastLinkJob: Job? = null
        try {
            val route = UniversalFileClassifier.chooseUploadRoute(
                mediaKind = item.mediaKind,
                displayName = item.displayName,
                rawMimeType = item.mimeType,
                sourceType = item.sourceType
            )
            val staged = MediaUploadFileHelper.stageForUpload(
                context = applicationContext,
                uriString = item.contentUri,
                displayName = item.displayName,
                mimeType = item.mimeType,
                route = route,
                knownWidth = item.width,
                knownHeight = item.height,
                knownDurationMillis = item.durationMillis
            )
            stagedFile = staged.file

            val onQueued: (Long, Int?) -> Unit = { localMsgId, fileId ->
                lastLinkJob = launch {
                    dao.linkTdMessage(item.id, localMsgId, fileId, System.currentTimeMillis())
                }
            }

            val lastReportedPct = AtomicInteger(-1)
            val onProgress: (Long) -> Unit = { uploadedBytes ->
                val pct = if (item.sizeBytes > 0L) {
                    ((uploadedBytes * 100L) / item.sizeBytes).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                val prev = lastReportedPct.get()
                if (item.sizeBytes <= 0L || pct - prev >= PROGRESS_STEP_PERCENT || pct == 100) {
                    if (lastReportedPct.compareAndSet(prev, pct)) {
                        launch { onProgressUpdate(uploadedBytes) }
                    }
                }
            }

            val caption = UniversalFileClassifier.buildTelegramCaption(
                displayName = item.displayName,
                mimeType = item.mimeType,
                sizeBytes = item.sizeBytes
            )

            val result = try {
                when (route) {
                    FileUploadRoute.VIDEO -> tdManager.uploadVideoToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = caption,
                        durationSeconds = staged.durationSeconds,
                        width = staged.width,
                        height = staged.height,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                    FileUploadRoute.PHOTO -> tdManager.uploadPhotoToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = caption,
                        width = staged.width,
                        height = staged.height,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                    FileUploadRoute.DOCUMENT -> tdManager.uploadDocumentToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = caption,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                }
            } catch (tdErr: TdException) {
                // Jika Telegram menolak format sebagai foto/video, kirim ulang sebagai dokumen asli tanpa mengubah nama/byte.
                if (route != FileUploadRoute.DOCUMENT &&
                    UniversalFileClassifier.isLikelyUnsupportedTelegramFormatError(tdErr.code, tdErr.message)
                ) {
                    lastLinkJob?.join()
                    dao.clearTdMessageLink(item.id, System.currentTimeMillis())
                    tdManager.uploadDocumentToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = caption,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                } else {
                    throw tdErr
                }
            }

            lastLinkJob?.join()
            dao.markUploaded(item.id, result.remoteMessageId, System.currentTimeMillis())
            SlotOutcome(item.id, SlotOutcomeKind.UPLOADED)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                lastLinkJob?.join()
                dao.resetSingleUploadingToPending(item.id, System.currentTimeMillis())
            }
            SlotOutcome(item.id, SlotOutcomeKind.CANCELLED)
        } catch (timeoutErr: TdTimeoutWithMessageException) {
            val now = System.currentTimeMillis()
            lastLinkJob?.join()
            dao.linkTdMessage(item.id, timeoutErr.localMessageId, timeoutErr.tdFileId, now)
            val decision = SmartBackupPolicy.classifyUploadFailure(
                message = timeoutErr.message,
                isTimeout = true,
                currentRetryCount = item.retryCount
            )
            val status = SmartBackupPolicy.resolveFailureStatus(
                currentRetryCount = item.retryCount,
                maxRetries = SmartBackupPolicy.MAX_RETRIES
            )
            dao.markRetryOrFailedWithBackoff(
                id = item.id,
                status = status,
                errorCategory = decision.category.name,
                errorMessage = decision.displayMessage,
                nextRetryAtMillis = now + decision.delayMillis,
                nowMillis = now
            )
            SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
        } catch (fnf: FileNotFoundException) {
            val now = System.currentTimeMillis()
            val decision = SmartBackupPolicy.classifyUploadFailure(
                message = fnf.message,
                isFileMissing = true,
                currentRetryCount = item.retryCount
            )
            dao.markSkipped(item.id, decision.category.name, decision.displayMessage, now)
            SlotOutcome(item.id, SlotOutcomeKind.SKIPPED_PERMANENT)
        } catch (se: SecurityException) {
            val now = System.currentTimeMillis()
            val decision = SmartBackupPolicy.classifyUploadFailure(
                message = se.message,
                isPermissionRevoked = true,
                currentRetryCount = item.retryCount
            )
            dao.deferToPending(item.id, decision.category.name, decision.displayMessage, now)
            SlotOutcome(item.id, SlotOutcomeKind.PAUSE_PERMISSION)
        } catch (tdErr: TdException) {
            lastLinkJob?.join()
            val now = System.currentTimeMillis()
            val liveSettings = settingsRepo.current()
            val offlineNow = !app.networkMonitor.isAllowed(liveSettings.networkMode)
            val decision = SmartBackupPolicy.classifyUploadFailure(
                errorCode = tdErr.code,
                message = tdErr.message,
                retryAfterSeconds = tdErr.retryAfterSeconds,
                isDeviceOfflineOrDisallowed = offlineNow,
                currentRetryCount = item.retryCount
            )
            when {
                decision.category == UploadErrorCategory.FLOOD_WAIT -> {
                    val until = now + decision.delayMillis
                    settingsRepo.setFloodWaitUntil(until)
                    val status = SmartBackupPolicy.resolveFailureStatus(
                        currentRetryCount = item.retryCount,
                        maxRetries = SmartBackupPolicy.MAX_RETRIES
                    )
                    dao.markRetryOrFailedWithBackoff(
                        id = item.id,
                        status = status,
                        errorCategory = decision.category.name,
                        errorMessage = decision.displayMessage,
                        nextRetryAtMillis = until,
                        nowMillis = now
                    )
                    SlotOutcome(item.id, SlotOutcomeKind.PAUSE_FLOOD_WAIT)
                }
                decision.shouldDeferWithoutRetryPenalty -> {
                    dao.deferToPending(item.id, decision.category.name, decision.displayMessage, now)
                    if (decision.shouldPauseQueue) {
                        SlotOutcome(item.id, SlotOutcomeKind.PAUSE_NETWORK)
                    } else {
                        SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
                    }
                }
                UniversalFileClassifier.isLikelyUnsupportedTelegramFormatError(tdErr.code, tdErr.message) -> {
                    // File/format tidak didukung Telegram: tandai SKIPPED dengan pesan jelas tanpa menghentikan antrean lain.
                    dao.clearTdMessageLink(item.id, now)
                    dao.markSkipped(
                        id = item.id,
                        errorCategory = UploadErrorCategory.TDLIB_ERROR.name,
                        reason = "Format atau file tidak didukung Telegram (${item.mimeType ?: "unknown"}): ${tdErr.message}",
                        nowMillis = now
                    )
                    SlotOutcome(item.id, SlotOutcomeKind.SKIPPED_PERMANENT)
                }
                else -> {
                    // Kesalahan non-flood pada satu file: tandai RETRY/FAILED lalu slot langsung ambil file berikutnya.
                    dao.clearTdMessageLink(item.id, now)
                    val status = SmartBackupPolicy.resolveFailureStatus(
                        currentRetryCount = item.retryCount,
                        maxRetries = SmartBackupPolicy.MAX_RETRIES
                    )
                    dao.markRetryOrFailedWithBackoff(
                        id = item.id,
                        status = status,
                        errorCategory = decision.category.name,
                        errorMessage = decision.displayMessage,
                        nextRetryAtMillis = now + decision.delayMillis,
                        nowMillis = now
                    )
                    SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
                }
            }
        } catch (t: Throwable) {
            lastLinkJob?.join()
            val now = System.currentTimeMillis()
            val liveSettings = settingsRepo.current()
            val offlineNow = !app.networkMonitor.isAllowed(liveSettings.networkMode)
            val decision = SmartBackupPolicy.classifyUploadFailure(
                message = t.message,
                isDeviceOfflineOrDisallowed = offlineNow,
                currentRetryCount = item.retryCount
            )
            if (decision.shouldDeferWithoutRetryPenalty) {
                dao.deferToPending(item.id, decision.category.name, decision.displayMessage, now)
                if (decision.shouldPauseQueue) {
                    SlotOutcome(item.id, SlotOutcomeKind.PAUSE_NETWORK)
                } else {
                    SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
                }
            } else {
                val status = SmartBackupPolicy.resolveFailureStatus(
                    currentRetryCount = item.retryCount,
                    maxRetries = SmartBackupPolicy.MAX_RETRIES
                )
                dao.markRetryOrFailedWithBackoff(
                    id = item.id,
                    status = status,
                    errorCategory = decision.category.name,
                    errorMessage = decision.displayMessage,
                    nextRetryAtMillis = now + decision.delayMillis,
                    nowMillis = now
                )
                SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
            }
        } finally {
            MediaUploadFileHelper.cleanup(stagedFile)
        }
    }

    /**
     * Memeriksa pesan TDLib yang sudah ada.
     * Mengembalikan null jika pesan tidak ditemukan sehingga slot dapat melanjutkan upload baru.
     */
    private suspend fun handleExistingTdMessage(
        dao: UploadQueueDao,
        tdManager: TdClientManager,
        settingsRepo: BackupSettingsRepository,
        item: UploadQueueEntity,
        onProgressUpdate: (Long) -> Unit
    ): SlotOutcome? {
        val localMsgId = item.tdLocalMessageId ?: return null
        val now = System.currentTimeMillis()

        val status = try {
            tdManager.checkMessageStatus(localMsgId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            dao.deferToPending(
                id = item.id,
                errorCategory = UploadErrorCategory.TIMEOUT_UNKNOWN.name,
                reason = "Status pesan TDLib belum dapat diperiksa; ditunda sementara.",
                nowMillis = now
            )
            return SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
        }

        return when (status) {
            is TdMessageCheckResult.Sent -> {
                dao.markUploaded(item.id, status.remoteMessageId, now)
                SlotOutcome(item.id, SlotOutcomeKind.UPLOADED)
            }
            is TdMessageCheckResult.StillSending -> {
                try {
                    val result = tdManager.awaitPendingMessageUpload(
                        localMessageId = status.localMessageId,
                        tdFileId = status.tdFileId,
                        onProgress = onProgressUpdate
                    )
                    dao.markUploaded(item.id, result.remoteMessageId, System.currentTimeMillis())
                    SlotOutcome(item.id, SlotOutcomeKind.UPLOADED)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (timeoutErr: TdTimeoutWithMessageException) {
                    val tNow = System.currentTimeMillis()
                    val decision = SmartBackupPolicy.classifyUploadFailure(
                        message = timeoutErr.message,
                        isTimeout = true,
                        currentRetryCount = item.retryCount
                    )
                    val targetStatus = SmartBackupPolicy.resolveFailureStatus(
                        currentRetryCount = item.retryCount,
                        maxRetries = SmartBackupPolicy.MAX_RETRIES
                    )
                    dao.markRetryOrFailedWithBackoff(
                        id = item.id,
                        status = targetStatus,
                        errorCategory = decision.category.name,
                        errorMessage = decision.displayMessage,
                        nextRetryAtMillis = tNow + decision.delayMillis,
                        nowMillis = tNow
                    )
                    SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
                } catch (tdErr: TdException) {
                    handleCheckedTdFailure(dao, settingsRepo, item, tdErr.code, tdErr.message, tdErr.retryAfterSeconds)
                }
            }
            is TdMessageCheckResult.Failed -> {
                handleCheckedTdFailure(dao, settingsRepo, item, status.code, status.message, status.retryAfterSeconds)
            }
            is TdMessageCheckResult.NotFound -> {
                dao.clearTdMessageLink(item.id, now)
                null
            }
        }
    }

    private suspend fun handleCheckedTdFailure(
        dao: UploadQueueDao,
        settingsRepo: BackupSettingsRepository,
        item: UploadQueueEntity,
        code: Int,
        message: String,
        retryAfterSeconds: Double
    ): SlotOutcome {
        val now = System.currentTimeMillis()
        val decision = SmartBackupPolicy.classifyUploadFailure(
            errorCode = code,
            message = message,
            retryAfterSeconds = retryAfterSeconds,
            currentRetryCount = item.retryCount
        )
        return when {
            decision.category == UploadErrorCategory.FLOOD_WAIT -> {
                val until = now + decision.delayMillis
                settingsRepo.setFloodWaitUntil(until)
                val targetStatus = SmartBackupPolicy.resolveFailureStatus(
                    currentRetryCount = item.retryCount,
                    maxRetries = SmartBackupPolicy.MAX_RETRIES
                )
                dao.markRetryOrFailedWithBackoff(
                    id = item.id,
                    status = targetStatus,
                    errorCategory = decision.category.name,
                    errorMessage = decision.displayMessage,
                    nextRetryAtMillis = until,
                    nowMillis = now
                )
                SlotOutcome(item.id, SlotOutcomeKind.PAUSE_FLOOD_WAIT)
            }
            decision.shouldDeferWithoutRetryPenalty -> {
                dao.deferToPending(item.id, decision.category.name, decision.displayMessage, now)
                SlotOutcome(item.id, SlotOutcomeKind.PAUSE_NETWORK)
            }
            else -> {
                dao.clearTdMessageLink(item.id, now)
                val targetStatus = SmartBackupPolicy.resolveFailureStatus(
                    currentRetryCount = item.retryCount,
                    maxRetries = SmartBackupPolicy.MAX_RETRIES
                )
                dao.markRetryOrFailedWithBackoff(
                    id = item.id,
                    status = targetStatus,
                    errorCategory = decision.category.name,
                    errorMessage = decision.displayMessage,
                    nextRetryAtMillis = now + decision.delayMillis,
                    nowMillis = now
                )
                SlotOutcome(item.id, SlotOutcomeKind.RETRY_OR_FAILED_THIS_PASS)
            }
        }
    }

    private suspend fun scheduleNextWorkIfNeeded(
        app: TelegramBackupApp,
        dao: UploadQueueDao,
        pausedForNetwork: Boolean,
        pausedForFloodWait: Boolean,
        pausedForPermission: Boolean
    ) {
        val settings = app.settingsRepository.current()
        if (settings.isPaused || pausedForPermission) return

        val now = System.currentTimeMillis()
        if (pausedForFloodWait || settings.floodWaitUntilMillis > now) {
            val delayMs = (settings.floodWaitUntilMillis - now).coerceAtLeast(5_000L)
            BackupScheduler.enqueueDelayedRetry(applicationContext, settings.networkMode, delayMs)
            return
        }

        val pendingCount = dao.countPending()
        val retryableNow = dao.countRetryableFailedNow(SmartBackupPolicy.MAX_RETRIES, now)
        val futureRetryAt = dao.getEarliestFutureRetryAt(SmartBackupPolicy.MAX_RETRIES, now)

        if (pausedForNetwork || !app.networkMonitor.isAllowed(settings.networkMode)) {
            if (pendingCount > 0 || retryableNow > 0) {
                BackupScheduler.enqueueContinuationUpload(
                    context = applicationContext,
                    networkMode = settings.networkMode,
                    delayMillis = 5_000L
                )
            }
            return
        }

        when {
            pendingCount > 0 -> {
                BackupScheduler.enqueueContinuationUpload(
                    context = applicationContext,
                    networkMode = settings.networkMode,
                    delayMillis = CONTINUATION_DELAY_MS
                )
            }
            retryableNow > 0 -> {
                BackupScheduler.enqueueContinuationUpload(
                    context = applicationContext,
                    networkMode = settings.networkMode,
                    delayMillis = RETRY_CONTINUATION_DELAY_MS
                )
            }
            futureRetryAt > now -> {
                BackupScheduler.enqueueDelayedRetry(
                    context = applicationContext,
                    networkMode = settings.networkMode,
                    delayMillis = futureRetryAt - now
                )
            }
        }
    }

    private suspend fun setForegroundSafe(
        title: String,
        text: String,
        progress: Int? = null,
        maxProgress: Int = 100
    ) {
        runCatching {
            setForeground(
                BackupNotificationHelper.buildForegroundInfo(
                    context = applicationContext,
                    title = title,
                    text = text,
                    progress = progress,
                    maxProgress = maxProgress
                )
            )
        }
    }

    private suspend fun waitForAuthReady(tdManager: TdClientManager): Boolean {
        val deadline = System.currentTimeMillis() + AUTH_READY_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (isStopped) return false
            when (tdManager.authState.value) {
                is TdAuthState.Ready -> return true
                is TdAuthState.WaitingPhoneNumber,
                is TdAuthState.WaitingEmailAddress,
                is TdAuthState.WaitingEmailCode,
                is TdAuthState.WaitingCode,
                is TdAuthState.WaitingPassword,
                is TdAuthState.WaitingCredentials,
                is TdAuthState.WaitingRegistrationUnsupported,
                is TdAuthState.Error -> return false
                else -> delay(500L)
            }
        }
        return tdManager.authState.value is TdAuthState.Ready
    }

    companion object {
        const val MAX_CONCURRENCY = SmartBackupPolicy.MAX_PARALLEL_UPLOADS

        private val uploadMutex = Mutex()
        private val _activeUploads = MutableStateFlow<List<ActiveUploadProgress>>(emptyList())
        val activeUploads: StateFlow<List<ActiveUploadProgress>> = _activeUploads.asStateFlow()

        private fun clearActiveUploads() {
            _activeUploads.value = emptyList()
        }

        private const val MAX_ITEMS_PER_BATCH = 50
        private const val MAX_RUN_DURATION_MS = 8L * 60L * 1000L
        private const val CONTINUATION_DELAY_MS = 2_000L
        private const val RETRY_CONTINUATION_DELAY_MS = 5_000L
        private const val AUTH_READY_WAIT_MS = 20_000L
        private const val AUTH_RETRY_DELAY_MS = 30_000L
        private const val NOTIFICATION_THROTTLE_MS = 500L
        private const val PROGRESS_STEP_PERCENT = 2
    }
}
