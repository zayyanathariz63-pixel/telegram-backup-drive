package id.tmpa.telegramautobackup.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.MediaScanner
import id.tmpa.telegramautobackup.TelegramBackupApp
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.db.UploadStatus
import id.tmpa.telegramautobackup.tdlib.MediaUploadFileHelper
import id.tmpa.telegramautobackup.tdlib.TdAuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import kotlin.coroutines.coroutineContext

/**
 * Worker latar belakang (WorkManager + Foreground Service dataSync) yang:
 * 1. Memindai foto/video MediaStore dan memasukkan item baru ke antrean Room (deduplikasi).
 * 2. Memastikan TDLib benar-benar berada pada AuthorizationStateReady.
 * 3. Mengunggah item satu per satu ke Saved Messages dengan retry dan pembersihan file staging.
 *
 * Catatan: Android Doze dan pembatasan baterai vendor (mis. Xiaomi HyperOS) tetap dapat
 * menunda atau menghentikan pekerjaan latar belakang meskipun foreground service dipakai.
 */
class MediaBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as TelegramBackupApp
        val settings = app.settingsRepository.current()
        if (settings.isPaused) {
            return Result.success()
        }

        if (!MediaPermissionHelper.hasAnyMediaAccess(applicationContext)) {
            return Result.success()
        }

        setForeground(
            BackupNotificationHelper.buildForegroundInfo(
                context = applicationContext,
                title = "Telegram Auto Backup",
                text = "Memindai foto & video dari Gallery..."
            )
        )

        MediaUploadFileHelper.cleanupOldStagedFiles(applicationContext)

        val dao = app.database.uploadQueueDao()
        val now = System.currentTimeMillis()
        dao.resetStuckUploading(now)

        // 1. Pindai media terbaru dari MediaStore dan masukkan dengan deduplikasi
        val scanned = try {
            MediaScanner(applicationContext.contentResolver).scanAll()
        } catch (se: SecurityException) {
            return Result.success()
        }

        if (scanned.isNotEmpty()) {
            val entities = scanned.map { item ->
                UploadQueueEntity(
                    dedupKey = item.computeDedupKey(),
                    contentUri = item.uri.toString(),
                    displayName = item.displayName,
                    mimeType = item.mimeType,
                    mediaKind = if (item.isVideo) MediaKind.VIDEO.name else MediaKind.PHOTO.name,
                    sizeBytes = item.sizeBytes,
                    dateAddedSeconds = item.dateAddedSeconds,
                    width = item.width,
                    height = item.height,
                    durationMillis = item.durationMillis,
                    status = UploadStatus.PENDING.name,
                    createdAtMillis = now,
                    updatedAtMillis = now
                )
            }
            entities.chunked(200).forEach { batch ->
                dao.insertIgnoringDuplicates(batch)
            }
        }
        app.settingsRepository.recordScan(System.currentTimeMillis(), scanned.size)

        // 2. Pastikan TDLib aktif dan benar-benar mencapai AuthorizationStateReady
        val tdManager = app.tdClientManager
        if (!tdManager.hasCredentials()) {
            return Result.success()
        }
        tdManager.startIfReady()

        val ready = waitForAuthReady(tdManager)
        if (!ready) {
            return if (tdManager.authState.value is TdAuthState.Error) {
                Result.failure()
            } else {
                Result.retry()
            }
        }

        // 3. Unggah item antrean satu per satu
        var uploadedInRun = 0
        var hadRetryableFailure = false
        val totalEligible = dao.countEligible(MAX_RETRIES)

        while (uploadedInRun < MAX_ITEMS_PER_RUN) {
            if (isStopped || app.settingsRepository.current().isPaused) {
                return Result.success()
            }

            val next = dao.getNextEligible(MAX_RETRIES) ?: break
            val indexDisplay = uploadedInRun + 1
            val currentTime = System.currentTimeMillis()
            dao.markUploading(next.id, currentTime)

            setForeground(
                BackupNotificationHelper.buildForegroundInfo(
                    context = applicationContext,
                    title = "Mengunggah ke Saved Messages ($indexDisplay/$totalEligible)",
                    text = next.displayName,
                    progress = 0,
                    maxProgress = 100
                )
            )

            var stagedFile: java.io.File? = null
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

                val workerScope = kotlinx.coroutines.CoroutineScope(coroutineContext)
                val onQueued: (Long, Int?) -> Unit = { localMsgId, fileId ->
                    workerScope.launch {
                        dao.linkTdMessage(next.id, localMsgId, fileId, System.currentTimeMillis())
                    }
                }

                val lastNotifiedPct = java.util.concurrent.atomic.AtomicInteger(-1)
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
                            runCatching {
                                setForeground(
                                    BackupNotificationHelper.buildForegroundInfo(
                                        context = applicationContext,
                                        title = "Mengunggah ke Saved Messages ($indexDisplay/$totalEligible)",
                                        text = "${next.displayName} ($pct%)",
                                        progress = pct,
                                        maxProgress = 100
                                    )
                                )
                            }
                        }
                    }
                }

                val caption = next.displayName
                val result = if (isVideo) {
                    tdManager.uploadVideoToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = caption,
                        durationSeconds = staged.durationSeconds,
                        width = staged.width,
                        height = staged.height,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                } else {
                    tdManager.uploadPhotoToSavedMessages(
                        localPath = staged.file.absolutePath,
                        caption = caption,
                        width = staged.width,
                        height = staged.height,
                        onMessageQueued = onQueued,
                        onProgress = onProgress
                    )
                }

                dao.markUploaded(next.id, result.remoteMessageId, System.currentTimeMillis())
                uploadedInRun++
            } catch (ce: CancellationException) {
                dao.resetStuckUploading(System.currentTimeMillis())
                throw ce
            } catch (fnf: FileNotFoundException) {
                dao.markSkipped(
                    next.id,
                    fnf.message ?: "File media sudah tidak tersedia di perangkat.",
                    System.currentTimeMillis()
                )
            } catch (t: Throwable) {
                hadRetryableFailure = true
                dao.markFailed(
                    next.id,
                    t.message ?: "Gagal mengunggah media ke Telegram.",
                    System.currentTimeMillis()
                )
            } finally {
                MediaUploadFileHelper.cleanup(stagedFile)
            }
        }

        val remaining = dao.countEligible(MAX_RETRIES)
        return when {
            hadRetryableFailure && remaining > 0 -> Result.retry()
            remaining > 0 -> Result.retry()
            else -> Result.success()
        }
    }

    private suspend fun waitForAuthReady(tdManager: id.tmpa.telegramautobackup.tdlib.TdClientManager): Boolean {
        val deadline = System.currentTimeMillis() + AUTH_READY_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (isStopped) return false
            val state = tdManager.authState.value
            when (state) {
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
        const val MAX_RETRIES = 5
        private const val MAX_ITEMS_PER_RUN = 15
        private const val AUTH_READY_WAIT_MS = 20_000L
    }
}
