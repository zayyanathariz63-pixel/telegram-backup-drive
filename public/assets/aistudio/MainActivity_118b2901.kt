package id.tmpa.telegramautobackup

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val requestMediaPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted = result.values.any { it }
            setContent { BackupHome(mediaPermissionGranted = granted) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val permissions = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val alreadyGranted = permissions.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        setContent {
            BackupHome(
                mediaPermissionGranted = alreadyGranted,
                onRequestPermission = { requestMediaPermission.launch(permissions) }
            )
        }
    }
}

@Composable
private fun BackupHome(
    mediaPermissionGranted: Boolean,
    onRequestPermission: () -> Unit = {}
) {
    MaterialTheme {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Telegram Auto Backup", style = MaterialTheme.typography.headlineMedium)
            Text("Tujuan: Telegram Saved Messages")
            Text("Cakupan: semua foto dan video yang dapat dibaca dari Gallery")
            Text(if (mediaPermissionGranted) "Izin media: diberikan" else "Izin media: belum diberikan")
            if (!mediaPermissionGranted) {
                Button(onClick = onRequestPermission) { Text("Izinkan akses Gallery") }
            }
            Text("Status: fondasi aplikasi. Upload Telegram belum aktif.")
            Text("Langkah berikutnya: integrasi TDLib, antrean upload, dan pengaturan backup.")
        }
    }
}
