package id.tmpa.telegramautobackup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

enum class MediaAccessStatus {
    DENIED,
    PARTIAL_SELECTED,
    FULL_GRANTED
}

object MediaPermissionHelper {

    fun requiredMediaPermissions(): Array<String> {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    fun getMediaAccessStatus(context: Context): MediaAccessStatus {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                val images = isGranted(context, Manifest.permission.READ_MEDIA_IMAGES)
                val videos = isGranted(context, Manifest.permission.READ_MEDIA_VIDEO)
                val audio = isGranted(context, Manifest.permission.READ_MEDIA_AUDIO)
                val selected = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

                when {
                    images && videos && audio -> MediaAccessStatus.FULL_GRANTED
                    images || videos || audio || selected -> MediaAccessStatus.PARTIAL_SELECTED
                    else -> MediaAccessStatus.DENIED
                }
            }
            else -> {
                if (isGranted(context, Manifest.permission.READ_EXTERNAL_STORAGE)) {
                    MediaAccessStatus.FULL_GRANTED
                } else {
                    MediaAccessStatus.DENIED
                }
            }
        }
    }

    fun hasAnyMediaAccess(context: Context): Boolean =
        getMediaAccessStatus(context) != MediaAccessStatus.DENIED

    fun isNotificationPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            isGranted(context, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        }
    }

    private fun isGranted(context: Context, permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }
}
