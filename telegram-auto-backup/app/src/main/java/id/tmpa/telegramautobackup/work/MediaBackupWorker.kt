package id.tmpa.telegramautobackup.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.TelegramBackupApp
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.data.db.UploadErrorCategory
import id.tmpa.telegramautobackup.data.db.UploadQueueDao
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import id.tmpa.telegramautobackup.tdlib.MediaUploadFileHelper
import id.tmpa.telegramautobackup.tdlib.TdAuthState
import id.tmpa.telegramautobackup.tdlib.TdClientManager
import id.tmpa.telegramautobackup.tdlib.TdException
import id.tmpa.telegramautobackup.tdlib.TdMessageCheckResult
import id.tmpa.telegramautobackup.tdlib.TdTimeoutWithMessageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/**
 * Smart Upload Worker (WorkManager + Foreground Service dataSync).
 *
 * Fitur keandalan:
 * - Tidak memblokir scanner offline (pemindaian dilakukan oleh MediaScanWorker tanpa constraint jaringan).
 * - Prioritas antrean ketat: PENDING terlebih dahulu, baru FAILED yang jadwal backoff-nya tiba.
 * - Satu file gagal tidak pernah menghentikan file lain dalam batch yang sama.
 * - Memeriksa status pesan TDLib (GetMessageLocally/GetMessage) sebelum kirim ulang agar tidak duplikat.
 * - Menghormati FLOOD_WAIT Telegram secara global dan memakai exponential backoff per file.
 * - Melanjutkan antrean besar (1.700+ media) lewat continuation worker terpisah, bukan sekadar Result.retry().
 */
class MediaBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // Cegah dua worker upload berjalan bersamaan secara paralel.
        if (!uploadMutex.tryLock()) {
            return Result.success()
        }

        try {
            return executeUploadRun()
        } finally {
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

        if (!MediaPermissionHelper.hasAnyMediaAccess(applicationContext)) {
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
            title = "Telegram Auto Backup",
            text = "Menyiapkan upload ke Saved Messages ($unfinishedBeforeRun tersisa)..."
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
                    // Coba kembali secara terjadwal bila menunggu koneksi/inisialisasi TDLib (bukan menunggu login user).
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
        val skippedThisPassIds = mutableSetOf<Long>()
        var processedInBatch = 0
        var uploadedInBatch = 0
        var pausedForNetwork = false
        var pausedForFloodWait = false
        var pausedForPermission = false

        while (processedInBatch < MAX_ITEMS_PER_BATCH &&
            System.currentTimeMillis() - runStartedAt < MAX_RUN_DURATION_MS
        ) {
            val liveSettings = settingsRepo.current()
            if (isStopped || liveSettings.isPaused) {
                break
            }
            if (!MediaPermissionHelper.hasAnyMediaAccess(applicationContext)) {
                pausedForPermission = true
                break
            }
            if (!app.networkMonitor.isAllowed(liveSettings.networkMode)) {
                pausedForNetwork = true
                break
            }

            val loopNow = System.currentTimeMillis()
            val next = pickNextEligible(dao, skippedThisPassIds, loopNow) ?: break

            processedInBatch++
            val remainingEstimate = dao.countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
            dao.markUploading(next.id, loopNow)

            setForegroundSafe(
                title = "Mengunggah ke Saved Messages ($processedInBatch · $remainingEstimate tersisa)",
                text = next.displayName,
                progress = 0,
                maxProgress = 100
            )

            // 1. Sebelum mengirim ulang item yang punya tdLocalMessageId, cek status pesan TDLib dulu!
            if (next.tdLocalMessageId != null) {
                val handled = try {
                    handleExistingTdMessage(
                        dao = dao,
                        tdManager = tdManager,
                        settingsRepo = settingsRepo,
                        item = next,
                        indexDisplay = processedInBatch,
                        remainingEstimate = remainingEstimate
                    )
                } catch (ce: CancellationException) {
                    withContext(NonCancellable) {
                        dao.resetStuckUploading(System.currentTimeMillis())
                    }
                    throw ce
                }
                when (handled) {
                    ExistingMessageAction.COMPLETED_UPLOADED -> {
                        uploadedInBatch++
                        continue
                    }
                    ExistingMessageAction.SKIP_THIS_PASS -> {
                        skippedThisPassIds.add(next.id)
                        continue
                    }
                    ExistingMessageAction.PAUSE_FLOOD_WAIT -> {
                        pausedForFloodWait = true
                        break
                    }
                    ExistingMessageAction.PAUSE_NETWORK -> {
                        pausedForNetwork = true
                        break
                    }
                    ExistingMessageAction.PROCEED_FRESH_SEND -> {
                        // tdLocalMessageId sudah dibersihkan; lanjut unggah baru.
                    }
                }
            }

            var stagedFile: File? = null
            try {
                val isVideo = next.mediaKind == MediaKind.VIDEO.name
                val staged = MediaUploadFileHelper.stageForUpload(
                    context = applicationContext,
                    uriString = next.contentUri,
                    displayName = next.displayName,
                    mimeType = next.mimeType,
                    isVideo = isVideo,
                    knownWidth = next.width,
                    knownHeight = next.height,
                    knownDurationMillis = next.durationMillis
                )
                stagedFile = staged.file

                val workerScope = CoroutineScope(coroutineContext)
                val onQueued: (Long, Int?) -> Unit = { localMsgId, fileId ->
                    workerScope.launch {
                        dao.linkTdMessage(next.id, localMsgId, fileId, System.currentTimeMillis())
                    }
                }

                val lastNotifiedPct = AtomicInteger(-1)
                val onProgress: (Long) -> Unit = { uploadedBytes ->
                    val pct = if (next.sizeBytes > 0L) {
                        ((uploadedBytes * 100L) / next.sizeBytes).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    val prev = lastNotifiedPct.get()
                    if ((pct - prev >= 5 || pct == 100) && lastNotifiedPct.compareAndSet(prev, pct)) {
                        workerScope.launch {
                            dao.updateUploadedBytes(next.id, uploadedBytes, System.currentTimeMillis())
                            setForegroundSafe(
                                title = "Mengunggah ke Saved Messages ($processedInBatch · $remainingEstimate tersisa)",
                                text = "${next.displayName} ($pct%)",
                                progress = pct,
                                maxProgress = 100
                            )
                        }
                    }
                }

                val result = if (isVideo) {
                    tdManager.uploadVideoToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = next.displayName,
                        durationSeconds = staged.durationSeconds,
                        width = staged.width,
                        height = staged.height,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                } else {
                    tdManager.uploadPhotoToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = next.displayName,
                        width = staged.width,
                        height = staged.height,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                }

                dao.markUploaded(next.id, result.remoteMessageId, System.currentTimeMillis())
                uploadedInBatch++
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    dao.resetStuckUploading(System.currentTimeMillis())
                }
                throw ce
            } catch (timeoutErr: TdTimeoutWithMessageException) {
                // Jangan langsung dianggap gagal tanpa verifikasi; simpan link pesan untuk dicek ulang.
                val now = System.currentTimeMillis()
                dao.linkTdMessage(next.id, timeoutErr.localMessageId, timeoutErr.tdFileId, now)
                val decision = SmartBackupPolicy.classifyUploadFailure(
                    message = timeoutErr.message,
                    isTimeout = true,
                    currentRetryCount = next.retryCount
                )
                dao.markFailedWithBackoff(
                    id = next.id,
                    errorCategory = decision.category.name,
                    errorMessage = decision.displayMessage,
                    nextRetryAtMillis = now + decision.delayMillis,
                    nowMillis = now
                )
                skippedThisPassIds.add(next.id)
            } catch (fnf: FileNotFoundException) {
                val now = System.currentTimeMillis()
                val decision = SmartBackupPolicy.classifyUploadFailure(
                    message = fnf.message,
                    isFileMissing = true,
                    currentRetryCount = next.retryCount
                )
                dao.markSkipped(next.id, decision.category.name, decision.displayMessage, now)
            } catch (se: SecurityException) {
                val now = System.currentTimeMillis()
                val decision = SmartBackupPolicy.classifyUploadFailure(
                    message = se.message,
                    isPermissionRevoked = true,
                    currentRetryCount = next.retryCount
                )
                dao.deferToPending(next.id, decision.category.name, decision.displayMessage, now)
                pausedForPermission = true
                break
            } catch (tdErr: TdException) {
                val now = System.currentTimeMillis()
                val offlineNow = !app.networkMonitor.isAllowed(liveSettings.networkMode)
                val decision = SmartBackupPolicy.classifyUploadFailure(
                    errorCode = tdErr.code,
                    message = tdErr.message,
                    retryAfterSeconds = tdErr.retryAfterSeconds,
                    isDeviceOfflineOrDisallowed = offlineNow,
                    currentRetryCount = next.retryCount
                )
                when {
                    decision.category == UploadErrorCategory.FLOOD_WAIT -> {
                        val until = now + decision.delayMillis
                        settingsRepo.setFloodWaitUntil(until)
                        dao.markFailedWithBackoff(
                            id = next.id,
                            errorCategory = decision.category.name,
                            errorMessage = decision.displayMessage,
                            nextRetryAtMillis = until,
                            nowMillis = now
                        )
                        pausedForFloodWait = true
                        break
                    }
                    decision.shouldDeferWithoutRetryPenalty -> {
                        dao.deferToPending(next.id, decision.category.name, decision.displayMessage, now)
                        if (decision.shouldPauseQueue) {
                            pausedForNetwork = true
                            break
                        }
                        skippedThisPassIds.add(next.id)
                    }
                    else -> {
                        // Kesalahan TDLib non-flood pada satu file: tandai FAILED lalu lanjut file berikutnya!
                        dao.clearTdMessageLink(next.id, now)
                        dao.markFailedWithBackoff(
                            id = next.id,
                            errorCategory = decision.category.name,
                            errorMessage = decision.displayMessage,
                            nextRetryAtMillis = now + decision.delayMillis,
                            nowMillis = now
                        )
                        skippedThisPassIds.add(next.id)
                    }
                }
            } catch (t: Throwable) {
                val now = System.currentTimeMillis()
                val offlineNow = !app.networkMonitor.isAllowed(liveSettings.networkMode)
                val decision = SmartBackupPolicy.classifyUploadFailure(
                    message = t.message,
                    isDeviceOfflineOrDisallowed = offlineNow,
                    currentRetryCount = next.retryCount
                )
                if (decision.shouldDeferWithoutRetryPenalty) {
                    dao.deferToPending(next.id, decision.category.name, decision.displayMessage, now)
                    if (decision.shouldPauseQueue) {
                        pausedForNetwork = true
                        break
                    }
                } else {
                    dao.markFailedWithBackoff(
                        id = next.id,
                        errorCategory = decision.category.name,
                        errorMessage = decision.displayMessage,
                        nextRetryAtMillis = now + decision.delayMillis,
                        nowMillis = now
                    )
                }
                skippedThisPassIds.add(next.id)
            } finally {
                MediaUploadFileHelper.cleanup(stagedFile)
            }
        }

        // Jadwalkan continuation / delayed retry secara eksplisit berdasarkan kondisi Room terkini.
        scheduleNextWorkIfNeeded(
            app = app,
            dao = dao,
            pausedForNetwork = pausedForNetwork,
            pausedForFloodWait = pausedForFloodWait,
            pausedForPermission = pausedForPermission
        )

        return Result.success()
    }

    private enum class ExistingMessageAction {
        COMPLETED_UPLOADED,
        SKIP_THIS_PASS,
        PAUSE_FLOOD_WAIT,
        PAUSE_NETWORK,
        PROCEED_FRESH_SEND
    }

    private suspend fun handleExistingTdMessage(
        dao: UploadQueueDao,
        tdManager: TdClientManager,
        settingsRepo: id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository,
        item: UploadQueueEntity,
        indexDisplay: Int,
        remainingEstimate: Int
    ): ExistingMessageAction {
        val localMsgId = item.tdLocalMessageId ?: return ExistingMessageAction.PROCEED_FRESH_SEND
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
            return ExistingMessageAction.SKIP_THIS_PASS
        }

        return when (status) {
            is TdMessageCheckResult.Sent -> {
                dao.markUploaded(item.id, status.remoteMessageId, now)
                ExistingMessageAction.COMPLETED_UPLOADED
            }
            is TdMessageCheckResult.StillSending -> {
                try {
                    val result = tdManager.awaitPendingMessageUpload(
                        localMessageId = status.localMessageId,
                        tdFileId = status.tdFileId,
                        onProgress = { uploadedBytes ->
                            setForegroundSafeNoSuspend(uploadedBytes, item.sizeBytes, indexDisplay, remainingEstimate, item.displayName)
                        }
                    )
                    dao.markUploaded(item.id, result.remoteMessageId, System.currentTimeMillis())
                    ExistingMessageAction.COMPLETED_UPLOADED
                } catch (ce: CancellationException) {
                    throw ce
                } catch (timeoutErr: TdTimeoutWithMessageException) {
                    val tNow = System.currentTimeMillis()
                    val decision = SmartBackupPolicy.classifyUploadFailure(
                        message = timeoutErr.message,
                        isTimeout = true,
                        currentRetryCount = item.retryCount
                    )
                    dao.markFailedWithBackoff(
                        id = item.id,
                        errorCategory = decision.category.name,
                        errorMessage = decision.displayMessage,
                        nextRetryAtMillis = tNow + decision.delayMillis,
                        nowMillis = tNow
                    )
                    ExistingMessageAction.SKIP_THIS_PASS
                } catch (tdErr: TdException) {
                    handleCheckedTdFailure(dao, settingsRepo, item, tdErr.code, tdErr.message, tdErr.retryAfterSeconds)
                }
            }
            is TdMessageCheckResult.Failed -> {
                handleCheckedTdFailure(dao, settingsRepo, item, status.code, status.message, status.retryAfterSeconds)
            }
            is TdMessageCheckResult.NotFound -> {
                dao.clearTdMessageLink(item.id, now)
                ExistingMessageAction.PROCEED_FRESH_SEND
            }
        }
    }

    private suspend fun handleCheckedTdFailure(
        dao: UploadQueueDao,
        settingsRepo: id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository,
        item: UploadQueueEntity,
        code: Int,
        message: String,
        retryAfterSeconds: Double
    ): ExistingMessageAction {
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
                dao.markFailedWithBackoff(
                    id = item.id,
                    errorCategory = decision.category.name,
                    errorMessage = decision.displayMessage,
                    nextRetryAtMillis = until,
                    nowMillis = now
                )
                ExistingMessageAction.PAUSE_FLOOD_WAIT
            }
            decision.shouldDeferWithoutRetryPenalty -> {
                dao.deferToPending(item.id, decision.category.name, decision.displayMessage, now)
                ExistingMessageAction.PAUSE_NETWORK
            }
            else -> {
                dao.clearTdMessageLink(item.id, now)
                dao.markFailedWithBackoff(
                    id = item.id,
                    errorCategory = decision.category.name,
                    errorMessage = decision.displayMessage,
                    nextRetryAtMillis = now + decision.delayMillis,
                    nowMillis = now
                )
                ExistingMessageAction.SKIP_THIS_PASS
            }
        }
    }

    /**
     * Prioritas antrean ketat:
     * 1) PENDING yang belum dicoba pada pass ini.
     * 2) Hanya jika tidak ada PENDING lagi, ambil FAILED yang retryCount < MAX_RETRIES dan jadwal retry-nya tiba.
     */
    private suspend fun pickNextEligible(
        dao: UploadQueueDao,
        excludedIds: Set<Long>,
        nowMillis: Long
    ): UploadQueueEntity? {
        val pendingCount = dao.countPending()
        if (pendingCount > 0) {
            val nextPending = if (excludedIds.isEmpty()) {
                dao.getNextPending()
            } else {
                dao.getNextPendingExcluding(excludedIds.toList())
            }
            if (nextPending != null) return nextPending
            // Masih ada PENDING namun semuanya sudah dicoba/ditunda pada pass ini;
            // jangan langsung lompat ke FAILED jika masih ada PENDING tersisa!
            return null
        }

        return if (excludedIds.isEmpty()) {
            dao.getNextRetryableFailed(SmartBackupPolicy.MAX_RETRIES, nowMillis)
        } else {
            dao.getNextRetryableFailedExcluding(
                SmartBackupPolicy.MAX_RETRIES,
                nowMillis,
                excludedIds.toList()
            )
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
            // Biarkan constraint jaringan + NetworkMonitor membangkitkan ulang saat internet tersedia.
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

    private fun setForegroundSafeNoSuspend(
        uploadedBytes: Long,
        totalBytes: Long,
        indexDisplay: Int,
        remainingEstimate: Int,
        displayName: String
    ) {
        // Progress untuk await pesan yang sudah ada tidak memblokir thread callback TDLib.
        if (totalBytes <= 0L) return
        val pct = ((uploadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        if (pct == 100) {
            runCatching {
                setForegroundAsync(
                    BackupNotificationHelper.buildForegroundInfo(
                        context = applicationContext,
                        title = "Mengunggah ke Saved Messages ($indexDisplay · $remainingEstimate tersisa)",
                        text = "$displayName ($pct%)",
                        progress = pct,
                        maxProgress = 100
                    )
                )
            }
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
        private val uploadMutex = Mutex()
        private const val MAX_ITEMS_PER_BATCH = 50
        private const val MAX_RUN_DURATION_MS = 8L * 60L * 1000L
        private const val CONTINUATION_DELAY_MS = 2_000L
        private const val RETRY_CONTINUATION_DELAY_MS = 5_000L
        private const val AUTH_READY_WAIT_MS = 20_000L
        private const val AUTH_RETRY_DELAY_MS = 30_000L
    }
}
