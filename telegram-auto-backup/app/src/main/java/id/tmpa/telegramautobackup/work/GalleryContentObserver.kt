package id.tmpa.telegramautobackup.work

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import id.tmpa.telegramautobackup.MediaPermissionHelper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mengamati perubahan MediaStore (foto & video baru) selama proses aplikasi aktif.
 * Menggunakan debounce agar rentetan foto burst tidak memicu ratusan scan berulang.
 */
class GalleryContentObserver(
    private val context: Context,
    private val onMediaChanged: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val registered = AtomicBoolean(false)

    private val debouncedScanRunnable = Runnable {
        if (MediaPermissionHelper.hasAnyMediaAccess(context)) {
            onMediaChanged()
        }
    }

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            scheduleDebouncedScan()
        }

        override fun onChange(selfChange: Boolean, uri: Uri?) {
            scheduleDebouncedScan()
        }
    }

    fun registerIfPermitted() {
        if (!MediaPermissionHelper.hasAnyMediaAccess(context)) return
        if (!registered.compareAndSet(false, true)) return
        runCatching {
            val resolver = context.contentResolver
            resolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            resolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
        }.onFailure {
            registered.set(false)
        }
    }

    fun unregister() {
        handler.removeCallbacks(debouncedScanRunnable)
        if (!registered.compareAndSet(true, false)) return
        runCatching {
            context.contentResolver.unregisterContentObserver(observer)
        }
    }

    private fun scheduleDebouncedScan() {
        handler.removeCallbacks(debouncedScanRunnable)
        handler.postDelayed(debouncedScanRunnable, DEBOUNCE_MILLIS)
    }

    companion object {
        private const val DEBOUNCE_MILLIS = 2_000L
    }
}
