package id.tmpa.telegramautobackup

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import id.tmpa.telegramautobackup.data.db.QueueCounts
import id.tmpa.telegramautobackup.data.db.RecoveryReferenceCounts
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.db.UploadStatus
import id.tmpa.telegramautobackup.data.settings.BackupNetworkMode
import id.tmpa.telegramautobackup.data.settings.BackupSettings
import id.tmpa.telegramautobackup.domain.ActiveUploadProgress
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier
import id.tmpa.telegramautobackup.tdlib.TdAuthState
import id.tmpa.telegramautobackup.tdlib.TdConnectionStatus
import id.tmpa.telegramautobackup.work.MediaBackupWorker
import id.tmpa.telegramautobackup.work.NetworkAvailability
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BackupHomeScreen()
                }
            }
        }
    }
}

@Composable
private fun BackupHomeScreen(viewModel: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val authState by viewModel.authState.collectAsStateWithLifecycle()
    val connectionStatus by viewModel.connectionStatus.collectAsStateWithLifecycle()
    val networkAvailability by viewModel.networkAvailability.collectAsStateWithLifecycle()
    val tdError by viewModel.tdError.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val queueCounts by viewModel.queueCounts.collectAsStateWithLifecycle()
    val recentUploads by viewModel.recentUploads.collectAsStateWithLifecycle()
    val activeUploads by viewModel.activeUploads.collectAsStateWithLifecycle()
    val mediaAccess by viewModel.mediaAccessStatus.collectAsStateWithLifecycle()
    val allFilesGranted by viewModel.allFilesAccessGranted.collectAsStateWithLifecycle()
    val actionMessage by viewModel.actionMessage.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()
    val estimatedBackupBytes by viewModel.estimatedBackupBytes.collectAsStateWithLifecycle()
    val lastRestoreReport by viewModel.lastRestoreReport.collectAsStateWithLifecycle()
    val recoveryPreview by viewModel.recoveryPreview.collectAsStateWithLifecycle()
    val lastRecoveryResult by viewModel.lastRecoveryResult.collectAsStateWithLifecycle()
    val recoveryReferenceCounts by viewModel.recoveryReferenceCounts.collectAsStateWithLifecycle()

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            viewModel.exportBackupData(uri)
        }
    }

    val restoreBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.restoreBackupData(uri)
        }
    }

    val importRecoveryJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.prepareRecoveryFromJson(uri)
        }
    }

    val safFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.addSafFolder(treeUri)
        }
    }

    val safFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.addSafFiles(uris)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshPermissions()
        viewModel.onAppResumed()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    val allFilesSettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions()
        viewModel.onAppResumed()
    }

    val notificationGranted = MediaPermissionHelper.isNotificationPermissionGranted(context)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Telegram Auto Backup",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Tujuan: Telegram Saved Messages · TDLib resmi (arm64-v8a)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (!actionMessage.isNullOrBlank() || !tdError.isNullOrBlank()) {
            item {
                MessageCard(
                    message = tdError ?: actionMessage.orEmpty(),
                    onDismiss = { viewModel.dismissMessage() }
                )
            }
        }

        item {
            PermissionCard(
                mediaAccess = mediaAccess,
                allFilesGranted = allFilesGranted,
                notificationGranted = notificationGranted,
                onRequestMedia = {
                    mediaPermissionLauncher.launch(MediaPermissionHelper.requiredMediaPermissions())
                },
                onRequestAllFiles = {
                    runCatching {
                        allFilesSettingsLauncher.launch(
                            MediaPermissionHelper.buildAllFilesAccessIntent(context)
                        )
                    }.onFailure {
                        runCatching {
                            allFilesSettingsLauncher.launch(
                                MediaPermissionHelper.buildAllFilesAccessFallbackIntent()
                            )
                        }
                    }
                },
                onRequestNotification = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            )
        }

        item {
            AuthCard(
                authState = authState,
                connectionStatus = connectionStatus,
                isBusy = isBusy,
                onSaveCredentials = viewModel::saveApiCredentials,
                onSubmitPhone = viewModel::submitPhoneNumber,
                onSubmitEmail = viewModel::submitEmailAddress,
                onSubmitEmailCode = viewModel::submitEmailCode,
                onSubmitCode = viewModel::submitAuthCode,
                onSubmitPassword = viewModel::submitPassword,
                onLogOut = viewModel::logOut,
                onRetryInit = viewModel::retryInitialize
            )
        }

        item {
            ControlsCard(
                settings = settings,
                hasMediaAccess = mediaAccess != MediaAccessStatus.DENIED || allFilesGranted,
                isBusy = isBusy,
                hasFailed = queueCounts.failed > 0 || queueCounts.retry > 0,
                onSelectNetworkMode = viewModel::setNetworkMode,
                onTogglePause = { viewModel.setPaused(!settings.isPaused) },
                onScanAndBackupNow = viewModel::scanAndBackupNow,
                onRetryFailed = viewModel::retryFailed,
                onPickSafFolder = { safFolderLauncher.launch(null) },
                onPickSafFiles = { safFilesLauncher.launch(arrayOf("*/*")) },
                onClearSafSources = viewModel::clearSafSources
            )
        }

        item {
            QueueSummaryCard(
                counts = queueCounts,
                activeUploads = activeUploads,
                settings = settings,
                networkAvailability = networkAvailability
            )
        }

        item {
            val defaultName = remember {
                val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                "telegram-backup-$stamp.zip"
            }
            DataMigrationSettingsCard(
                settings = settings,
                counts = queueCounts,
                estimatedBackupBytes = estimatedBackupBytes,
                lastRestoreReport = lastRestoreReport,
                recoveryPreview = recoveryPreview,
                lastRecoveryResult = lastRecoveryResult,
                referenceCounts = recoveryReferenceCounts,
                isBusy = isBusy,
                onExportClick = { exportBackupLauncher.launch(defaultName) },
                onRestoreClick = {
                    restoreBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
                },
                onImportJsonClick = {
                    importRecoveryJsonLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                },
                onPasteJsonPreviewClick = viewModel::prepareRecoveryFromPastedJson,
                onConfirmRecoveryClick = viewModel::confirmRecoveryPreview,
                onCancelRecoveryClick = viewModel::cancelRecoveryPreview
            )
        }

        if (recentUploads.isNotEmpty()) {
            item {
                Text(
                    text = "Aktivitas Antrean Terbaru",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            items(recentUploads, key = { it.id }) { item ->
                UploadItemRow(item)
            }
        }

        item {
            BackgroundLimitationCard()
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun MessageCard(message: String, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onDismiss) {
                Text("Tutup")
            }
        }
    }
}

@Composable
private fun PermissionCard(
    mediaAccess: MediaAccessStatus,
    allFilesGranted: Boolean,
    notificationGranted: Boolean,
    onRequestMedia: () -> Unit,
    onRequestAllFiles: () -> Unit,
    onRequestNotification: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Izin Media, Semua File & Notifikasi",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
            val mediaLabel = when (mediaAccess) {
                MediaAccessStatus.FULL_GRANTED -> "Izin media (Foto, Video, Audio): diberikan"
                MediaAccessStatus.PARTIAL_SELECTED -> "Izin media (Foto, Video, Audio): sebagian diberikan"
                MediaAccessStatus.DENIED -> "Izin media (Foto, Video, Audio): belum diberikan"
            }
            Text(mediaLabel, style = MaterialTheme.typography.bodyMedium)
            if (mediaAccess != MediaAccessStatus.FULL_GRANTED) {
                OutlinedButton(onClick = onRequestMedia) {
                    Text(
                        if (mediaAccess == MediaAccessStatus.PARTIAL_SELECTED) {
                            "Ubah / Perluas Akses Media"
                        } else {
                            "Izinkan Akses Media"
                        }
                    )
                }
            }

            HorizontalDivider()

            val allFilesLabel = if (allFilesGranted) {
                "Akses Semua File (PDF, DOCX, ZIP, APK, JSON, dll.): diberikan"
            } else {
                "Akses Semua File (PDF, DOCX, ZIP, APK, JSON, dll.): belum diberikan"
            }
            Text(
                text = allFilesLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (allFilesGranted) FontWeight.Normal else FontWeight.Medium,
                color = if (allFilesGranted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
            Text(
                text = "Android 13+/14+/15 tidak menyediakan dialog izin terpisah untuk dokumen/ZIP/APK. Aktifkan \"Akses ke semua file\" agar aplikasi dapat memindai semua format secara otomatis, atau gunakan tombol SAF di bawah.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!allFilesGranted) {
                Button(onClick = onRequestAllFiles) {
                    Text("Izinkan Akses Semua File")
                }
            } else {
                OutlinedButton(onClick = onRequestAllFiles) {
                    Text("Atur Akses Semua File")
                }
            }

            if (!notificationGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                HorizontalDivider()
                OutlinedButton(onClick = onRequestNotification) {
                    Text("Izinkan notifikasi upload")
                }
            }
        }
    }
}

@Composable
private fun AuthCard(
    authState: TdAuthState,
    connectionStatus: TdConnectionStatus,
    isBusy: Boolean,
    onSaveCredentials: (String, String) -> Unit,
    onSubmitPhone: (String) -> Unit,
    onSubmitEmail: (String) -> Unit,
    onSubmitEmailCode: (String) -> Unit,
    onSubmitCode: (String) -> Unit,
    onSubmitPassword: (String) -> Unit,
    onLogOut: () -> Unit,
    onRetryInit: () -> Unit
) {
    var apiIdInput by rememberSaveable { mutableStateOf("") }
    var apiHashInput by rememberSaveable { mutableStateOf("") }
    var phoneInput by rememberSaveable { mutableStateOf("") }
    var emailInput by rememberSaveable { mutableStateOf("") }
    var emailCodeInput by rememberSaveable { mutableStateOf("") }
    var codeInput by rememberSaveable { mutableStateOf("") }
    var passwordInput by rememberSaveable { mutableStateOf("") }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Akun Telegram (TDLib)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium
            )

            // Status koneksi jaringan hanya sebagai info tambahan; status Terhubung/Siap
            // hanya ditampilkan saat TDLib mencapai AuthorizationStateReady.
            val statusText = when (authState) {
                is TdAuthState.Initializing -> "Status: menginisialisasi TDLib..."
                is TdAuthState.WaitingCredentials -> "Status: menunggu konfigurasi API ID & API Hash lokal"
                is TdAuthState.WaitingParameters -> "Status: mengirim parameter TDLib terenkripsi..."
                is TdAuthState.WaitingPhoneNumber -> "Status: belum login (menunggu nomor telepon)"
                is TdAuthState.WaitingEmailAddress -> "Status: menunggu alamat email verifikasi"
                is TdAuthState.WaitingEmailCode -> "Status: menunggu kode verifikasi email"
                is TdAuthState.WaitingCode -> "Status: menunggu kode login Telegram"
                is TdAuthState.WaitingPassword -> "Status: menunggu password 2FA"
                is TdAuthState.WaitingRegistrationUnsupported -> "Status: registrasi akun baru tidak didukung di aplikasi ini"
                is TdAuthState.Ready -> "Status: Ready (terautentikasi di Telegram)"
                is TdAuthState.LoggingOut -> "Status: sedang logout..."
                is TdAuthState.Closing -> "Status: menutup sesi TDLib..."
                is TdAuthState.Closed -> "Status: sesi tertutup"
                is TdAuthState.Error -> "Status: gagal (${authState.message})"
            }
            Text(statusText, style = MaterialTheme.typography.bodyMedium)

            if (authState is TdAuthState.Ready) {
                val netLabel = when (connectionStatus) {
                    TdConnectionStatus.Ready -> "Jaringan TDLib: siap"
                    TdConnectionStatus.Connecting -> "Jaringan TDLib: menghubungkan..."
                    TdConnectionStatus.Updating -> "Jaringan TDLib: menyinkronkan..."
                    TdConnectionStatus.WaitingForNetwork -> "Jaringan TDLib: menunggu koneksi internet"
                    TdConnectionStatus.Unknown -> "Jaringan TDLib: memeriksa..."
                }
                Text(
                    text = netLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isBusy) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Text("Memproses...", style = MaterialTheme.typography.bodySmall)
                }
            }

            when (authState) {
                is TdAuthState.WaitingCredentials -> {
                    Text(
                        text = "Masukkan API ID dan API Hash pribadi dari my.telegram.org. Disimpan terenkripsi di perangkat menggunakan Android Keystore (tidak pernah di-commit).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = apiIdInput,
                        onValueChange = { apiIdInput = it.filter(Char::isDigit) },
                        label = { Text("API ID") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiHashInput,
                        onValueChange = { apiHashInput = it },
                        label = { Text("API Hash") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = !isBusy,
                        onClick = {
                            onSaveCredentials(apiIdInput, apiHashInput)
                            apiHashInput = ""
                        }
                    ) {
                        Text("Simpan & Mulai TDLib")
                    }
                }

                is TdAuthState.WaitingPhoneNumber -> {
                    OutlinedTextField(
                        value = phoneInput,
                        onValueChange = { phoneInput = it },
                        label = { Text("Nomor telepon (+62812...)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = !isBusy,
                        onClick = { onSubmitPhone(phoneInput) }
                    ) {
                        Text("Kirim Kode Login")
                    }
                }

                is TdAuthState.WaitingEmailAddress -> {
                    OutlinedTextField(
                        value = emailInput,
                        onValueChange = { emailInput = it },
                        label = { Text("Alamat email verifikasi") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = !isBusy,
                        onClick = { onSubmitEmail(emailInput) }
                    ) {
                        Text("Kirim Kode Email")
                    }
                }

                is TdAuthState.WaitingEmailCode -> {
                    if (authState.emailPattern.isNotBlank()) {
                        Text(
                            text = "Kode dikirim ke: ${authState.emailPattern}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedTextField(
                        value = emailCodeInput,
                        onValueChange = { emailCodeInput = it.filter(Char::isDigit) },
                        label = { Text("Kode verifikasi email") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = !isBusy,
                        onClick = {
                            onSubmitEmailCode(emailCodeInput)
                            emailCodeInput = ""
                        }
                    ) {
                        Text("Verifikasi Email")
                    }
                }

                is TdAuthState.WaitingCode -> {
                    if (authState.phoneNumberHint.isNotBlank()) {
                        Text(
                            text = "Kode dikirim ke: ${authState.phoneNumberHint}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedTextField(
                        value = codeInput,
                        onValueChange = { codeInput = it.filter(Char::isDigit) },
                        label = { Text("Kode login Telegram") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = !isBusy,
                        onClick = {
                            onSubmitCode(codeInput)
                            codeInput = ""
                        }
                    ) {
                        Text("Verifikasi Kode")
                    }
                }

                is TdAuthState.WaitingPassword -> {
                    if (authState.passwordHint.isNotBlank()) {
                        Text(
                            text = "Petunjuk password: ${authState.passwordHint}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text("Password 2FA Telegram") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = !isBusy,
                        onClick = {
                            onSubmitPassword(passwordInput)
                            passwordInput = ""
                        }
                    ) {
                        Text("Masuk")
                    }
                }

                is TdAuthState.Ready -> {
                    val account = authState.account
                    if (account != null) {
                        Text(
                            text = "Akun: ${account.displayName}" +
                                (account.username?.let { " (@$it)" } ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "ID Pengguna: ${account.userId} · Saved Messages siap (chat ID ditemukan dari akun aktif)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            text = "Memuat identitas akun dan chat Saved Messages...",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedButton(enabled = !isBusy, onClick = onLogOut) {
                        Text("Logout Akun Telegram")
                    }
                }

                is TdAuthState.Error -> {
                    OutlinedButton(onClick = onRetryInit) {
                        Text("Coba Inisialisasi Ulang")
                    }
                }

                else -> Unit
            }
        }
    }
}

@Composable
private fun ControlsCard(
    settings: BackupSettings,
    hasMediaAccess: Boolean,
    isBusy: Boolean,
    hasFailed: Boolean,
    onSelectNetworkMode: (BackupNetworkMode) -> Unit,
    onTogglePause: () -> Unit,
    onScanAndBackupNow: () -> Unit,
    onRetryFailed: () -> Unit,
    onPickSafFolder: () -> Unit,
    onPickSafFiles: () -> Unit,
    onClearSafSources: () -> Unit
) {
    val hasSafSources = settings.safFolderUris.isNotEmpty() || settings.safFileUris.isNotEmpty()
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Pengaturan Universal Backup",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = settings.networkMode == BackupNetworkMode.WIFI_ONLY,
                    onClick = { onSelectNetworkMode(BackupNetworkMode.WIFI_ONLY) },
                    label = { Text("Wi-Fi saja") }
                )
                FilterChip(
                    selected = settings.networkMode == BackupNetworkMode.WIFI_AND_MOBILE,
                    onClick = { onSelectNetworkMode(BackupNetworkMode.WIFI_AND_MOBILE) },
                    label = { Text("Wi-Fi + Seluler") }
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = (hasMediaAccess || hasSafSources) && !isBusy,
                    onClick = onScanAndBackupNow
                ) {
                    Text("Scan & Backup")
                }
                OutlinedButton(onClick = onTogglePause) {
                    Text(if (settings.isPaused) "Lanjutkan" else "Jeda")
                }
            }
            HorizontalDivider()
            Text(
                text = "Alternatif manual (SAF): pilih folder atau file PDF, DOCX, PPTX, XLSX, ZIP, APK, Audio, JSON, & lainnya tanpa mengaktifkan Akses Semua File.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = onPickSafFolder
                ) {
                    Text("Pilih Folder Backup (SAF)")
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = onPickSafFiles
                ) {
                    Text("Pilih File Apa Saja (SAF)")
                }
            }
            if (hasSafSources) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Sumber SAF: ${settings.safFolderUris.size} folder · ${settings.safFileUris.size} file",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(enabled = !isBusy, onClick = onClearSafSources) {
                        Text("Bersihkan daftar SAF")
                    }
                }
            }
            if (hasFailed) {
                TextButton(onClick = onRetryFailed) {
                    Text("Ulangi item yang gagal")
                }
            }
        }
    }
}

@Composable
private fun QueueSummaryCard(
    counts: QueueCounts,
    activeUploads: List<ActiveUploadProgress>,
    settings: BackupSettings,
    networkAvailability: NetworkAvailability
) {
    val dateFormat = remember { SimpleDateFormat("dd MMM HH:mm:ss", Locale.getDefault()) }
    val now = System.currentTimeMillis()
    val waitingNetwork = !networkAvailability.isAllowedFor(settings.networkMode) &&
        (counts.pending > 0 || counts.retry > 0 || counts.failed > 0)
    val effectiveNextRetryAt = maxOf(
        counts.nextRetryAtMillis,
        if (settings.floodWaitUntilMillis > now) settings.floodWaitUntilMillis else 0L
    )

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Monitoring Smart Parallel Upload",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                CountColumn("Total", counts.total)
                CountColumn("Terkirim", counts.uploaded)
                CountColumn("Pending", counts.pending)
                CountColumn("Upload", counts.uploading)
                CountColumn("Retry", counts.retry)
                CountColumn("Gagal", counts.failed)
            }

            HorizontalDivider()
            Text(
                text = "Upload aktif: ${activeUploads.size}/${MediaBackupWorker.MAX_CONCURRENCY} (prioritas ukuran terbesar)",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = if (activeUploads.isNotEmpty()) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            if (activeUploads.isNotEmpty()) {
                activeUploads.forEachIndexed { idx, slot ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Slot ${idx + 1}: ${slot.displayName}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = if (slot.hasKnownSize) {
                                    "${formatBytes(slot.sizeBytes)} · ${slot.progressPercent}%"
                                } else {
                                    "ukuran tidak diketahui"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (slot.hasKnownSize) {
                            LinearProgressIndicator(
                                progress = { (slot.progressPercent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            if (counts.skipped > 0) {
                Text(
                    text = "Dilewati (file hilang/tidak terbaca): ${counts.skipped}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            HorizontalDivider()

            val networkLabel = when {
                networkAvailability == NetworkAvailability.OFFLINE ->
                    "Jaringan: offline (antrean aman, menunggu jaringan)"
                waitingNetwork && settings.networkMode == BackupNetworkMode.WIFI_ONLY ->
                    "Jaringan: menunggu Wi-Fi unmetered (saat ini data seluler)"
                networkAvailability == NetworkAvailability.WIFI_UNMETERED ->
                    "Jaringan: Wi-Fi siap untuk upload"
                else ->
                    "Jaringan: terhubung (sesuai mode)"
            }
            Text(
                text = networkLabel,
                style = MaterialTheme.typography.bodySmall,
                color = if (waitingNetwork) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            val waitingQueueText = if (waitingNetwork) {
                "Menunggu jaringan: ${counts.pending + counts.retry + counts.failed} media siap dilanjutkan otomatis"
            } else {
                "Menunggu jaringan: 0"
            }
            Text(
                text = waitingQueueText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val retryText = when {
                settings.floodWaitUntilMillis > now ->
                    "Retry berikutnya (FLOOD_WAIT): ${dateFormat.format(Date(settings.floodWaitUntilMillis))}"
                effectiveNextRetryAt > 0L ->
                    "Retry berikutnya: ${dateFormat.format(Date(effectiveNextRetryAt))}"
                else ->
                    "Retry berikutnya: tidak ada"
            }
            Text(
                text = retryText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val scanInfo = if (settings.lastScanAtMillis > 0L) {
                "Pemindaian terakhir: ${dateFormat.format(Date(settings.lastScanAtMillis))} · ${settings.lastScanFoundCount} media ditemukan (${settings.lastScanNewCount} baru)"
            } else {
                "Pemindaian terakhir: belum tercatat."
            }
            Text(
                text = scanInfo,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text(
                text = if (settings.isPaused) {
                    "Penjadwalan upload: dijeda (scan offline tetap aktif)"
                } else {
                    "Penjadwalan: aktif (scan offline + continuation upload)"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (!counts.lastError.isNullOrBlank()) {
                Text(
                    text = "Error terakhir: ${counts.lastError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun CountColumn(label: String, value: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value.toString(),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun UploadItemRow(item: UploadQueueEntity) {
    val statusLabel = when (item.status) {
        UploadStatus.PENDING.name -> "Menunggu"
        UploadStatus.UPLOADING.name -> "Mengunggah"
        UploadStatus.UPLOADED.name -> "Terkirim"
        UploadStatus.RETRY.name -> "Menunggu retry (percobaan ${item.retryCount})"
        UploadStatus.FAILED.name -> "Gagal (percobaan ${item.retryCount})"
        UploadStatus.SKIPPED.name -> "Dilewati"
        else -> item.status
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = item.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val extSuffix = item.fileExtension.takeIf { it.isNotBlank() }?.let { " (.$it)" }.orEmpty()
            val sourceLabel = when (item.sourceType) {
                UniversalFileClassifier.SOURCE_SAF -> "SAF"
                UniversalFileClassifier.SOURCE_ALL_FILES -> "AllFiles"
                else -> "MediaStore"
            }
            Text(
                text = "${item.mediaKind}$extSuffix · $sourceLabel · $statusLabel · ${formatBytes(item.sizeBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (item.status == UploadStatus.UPLOADING.name && item.sizeBytes > 0L) {
                val fraction = (item.uploadedBytes.toFloat() / item.sizeBytes.toFloat())
                    .coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (!item.lastError.isNullOrBlank()) {
                Text(
                    text = item.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun BackgroundLimitationCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "Catatan Latar Belakang (Android & HyperOS)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Android Doze dan penghemat baterai vendor (termasuk Xiaomi HyperOS) dapat menunda atau menghentikan pekerjaan latar belakang. Backup instan tidak selalu dijamin; untuk hasil lebih stabil, atur mode baterai aplikasi ke Tanpa Pembatasan dan aktifkan Autostart bila tersedia.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DataMigrationSettingsCard(
    settings: BackupSettings,
    counts: QueueCounts,
    estimatedBackupBytes: Long,
    lastRestoreReport: id.tmpa.telegramautobackup.data.migration.RestoreBackupResult?,
    recoveryPreview: id.tmpa.telegramautobackup.data.recovery.RecoveryPreviewState?,
    lastRecoveryResult: id.tmpa.telegramautobackup.data.recovery.RecoveryApplyResult?,
    referenceCounts: RecoveryReferenceCounts,
    isBusy: Boolean,
    onExportClick: () -> Unit,
    onRestoreClick: () -> Unit,
    onImportJsonClick: () -> Unit,
    onPasteJsonPreviewClick: (String) -> Unit,
    onConfirmRecoveryClick: () -> Unit,
    onCancelRecoveryClick: () -> Unit
) {
    val dateFormat = remember { SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault()) }
    val unfinished = counts.pending + counts.uploading + counts.retry + counts.failed
    var showPasteJsonBox by rememberSaveable { mutableStateOf(false) }
    var pastedJsonText by rememberSaveable { mutableStateOf("") }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Recovery Center",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Cadangkan database antrean aplikasi atau pulihkan status media yang sudah terunggah dari daftar JSON Telegram Drive (bekerja 100% offline).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Estimasi ukuran backup: ${formatBytes(estimatedBackupBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val lastBackupText = if (settings.lastBackupAtMillis > 0L) {
                "Backup terakhir: ${dateFormat.format(Date(settings.lastBackupAtMillis))} (${formatBytes(settings.lastBackupSizeBytes)})"
            } else {
                "Backup terakhir: belum pernah dibuat"
            }
            Text(
                text = lastBackupText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val verifyLabel = when (settings.lastBackupVerificationStatus) {
                "VERIFIED" -> "Status verifikasi backup: TERVERIFIKASI (SHA-256 cocok)"
                "FAILED" -> "Status verifikasi backup: GAGAL — ulangi export"
                else -> "Status verifikasi backup: belum ada backup"
            }
            Text(
                text = verifyLabel,
                style = MaterialTheme.typography.bodySmall,
                color = when (settings.lastBackupVerificationStatus) {
                    "VERIFIED" -> MaterialTheme.colorScheme.primary
                    "FAILED" -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Text(
                text = "Media sudah di-backup: ${counts.uploaded} · Antrean belum selesai: $unfinished",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = if (BuildConfig.PERSISTENT_SIGNING_CONFIGURED) {
                    "Status signing APK: persistent keystore aktif"
                } else {
                    "Status signing APK: belum terkonfigurasi"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (referenceCounts.total > 0) {
                Text(
                    text = "Referensi JSON tersimpan: ${referenceCounts.total} " +
                        "(terverifikasi: ${referenceCounts.verified}, NEEDS_REVIEW: ${referenceCounts.needsReview}, " +
                        "uncertain: ${referenceCounts.uncertainSource}, duplikat potensial: ${referenceCounts.possibleDuplicates})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = onExportClick
                ) {
                    Text("Download File Cadangan")
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = onImportJsonClick
                ) {
                    Text("Impor Daftar Media JSON")
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = { showPasteJsonBox = !showPasteJsonBox }
                ) {
                    Text(if (showPasteJsonBox) "Tutup Kolom Tempel JSON" else "Tempel JSON Langsung")
                }
                if (showPasteJsonBox) {
                    OutlinedTextField(
                        value = pastedJsonText,
                        onValueChange = { pastedJsonText = it },
                        label = { Text("Tempel isi JSON (files & uncertain)") },
                        placeholder = {
                            Text("{\n  \"version\": 1,\n  \"files\": [],\n  \"uncertain\": [\n    { \"file_name\": \"Photo.jpg\", \"file_size\": null, \"displayed_size\": \"780.89 KB\" }\n  ]\n}")
                        },
                        minLines = 5,
                        maxLines = 10,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            modifier = Modifier.weight(1f),
                            enabled = !isBusy && pastedJsonText.isNotBlank(),
                            onClick = { onPasteJsonPreviewClick(pastedJsonText) }
                        ) {
                            Text("Pratinjau JSON")
                        }
                        OutlinedButton(
                            enabled = !isBusy && pastedJsonText.isNotEmpty(),
                            onClick = { pastedJsonText = "" }
                        ) {
                            Text("Bersihkan")
                        }
                    }
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = onRestoreClick
                ) {
                    Text("Restore File Cadangan ZIP")
                }
            }

            if (recoveryPreview != null) {
                val plan = recoveryPreview.plan
                HorizontalDivider()
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "Preview Pemulihan (${recoveryPreview.sourceDisplayName})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Berhasil dibaca: ${plan.totalJsonEntries} entri (files: ${plan.exactFilesCount}, uncertain: ${plan.uncertainCount}, unik: ${plan.uniqueValidJsonEntries})",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "File lokal cocok eksak (kandidat UPLOADED): ${plan.matchedCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Perlu diperiksa (NEEDS_REVIEW): ${plan.needsReviewCount} · Duplikat potensial: ${plan.possibleDuplicatesCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (plan.needsReviewCount > 0 || plan.possibleDuplicatesCount > 0) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        if (plan.alreadyUploadedProtectedCount > 0 || plan.currentlyUploadingProtectedCount > 0) {
                            Text(
                                text = "Dilindungi: ${plan.alreadyUploadedProtectedCount} sudah UPLOADED · ${plan.currentlyUploadingProtectedCount} sedang UPLOADING",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "Belum ditemukan di lokal: ${plan.notFoundCount}" +
                                if (plan.sizeMismatchCount > 0) " · Ukuran berbeda (tidak ditandai UPLOADED): ${plan.sizeMismatchCount}" else "",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "File ambigu (duplikat nama & ukuran): ${plan.ambiguousEntryCount} entri (${plan.ambiguousItems.size} file lokal)",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (plan.ambiguousEntryCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Entri JSON invalid: ${plan.invalidJsonEntriesCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (plan.invalidJsonEntriesCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "File lokal tidak ada dalam JSON: ${plan.localNotInJsonCount}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (plan.needsReviewEntries.isNotEmpty()) {
                            Text(
                                text = "Contoh NEEDS_REVIEW: " + plan.needsReviewEntries.take(5).joinToString(" | ") { eval ->
                                    val e = eval.entry
                                    val sizeInfo = when {
                                        e.fileSizeBytes != null -> formatBytes(e.fileSizeBytes)
                                        e.estimatedSizeBytes != null -> "${e.displayedSize ?: ""} (~${formatBytes(e.estimatedSizeBytes)} estimasi)".trim()
                                        else -> "ukuran null"
                                    }
                                    val loc = listOfNotNull(
                                        e.screenshot?.let { "ss$it" },
                                        e.row?.let { "row$it" },
                                        e.uploadDate
                                    ).joinToString("/")
                                    "${e.fileName} ($sizeInfo${if (loc.isNotEmpty()) ", $loc" else ""}: ${eval.reviewReason ?: e.reason ?: "perlu cek"})"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 5,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (plan.invalidSamples.isNotEmpty()) {
                            Text(
                                text = "Contoh invalid: " + plan.invalidSamples.joinToString("; ") { "[${it.sourceList}#${it.index + 1}] ${it.reason}" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = "Belum ada perubahan database. Data uncertain, ukuran estimasi, nama terpotong, ukuran berbeda, dan file ambigu tidak akan ditandai UPLOADED secara otomatis.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isBusy,
                                onClick = onConfirmRecoveryClick
                            ) {
                                Text("Konfirmasi Pemulihan")
                            }
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isBusy,
                                onClick = onCancelRecoveryClick
                            ) {
                                Text("Batalkan")
                            }
                        }
                    }
                }
            }

            if (lastRecoveryResult != null) {
                HorizontalDivider()
                Text(
                    text = "Hasil Impor JSON: referensi disimpan=${lastRecoveryResult.savedReferencesCount}, " +
                        "uncertain=${lastRecoveryResult.uncertainCount}, " +
                        "duplikat potensial=${lastRecoveryResult.possibleDuplicatesCount}, " +
                        "NEEDS_REVIEW=${lastRecoveryResult.needsReviewCount}, " +
                        "UPLOADED baru=${lastRecoveryResult.markedUploadedNew}, " +
                        "dipromosikan=${lastRecoveryResult.promotedToUploaded}, " +
                        "PENDING baru=${lastRecoveryResult.enqueuedPending}, " +
                        "dilindungi UPLOADED=${lastRecoveryResult.protectedAlreadyUploaded}, " +
                        "dilindungi UPLOADING=${lastRecoveryResult.protectedCurrentlyUploading}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (lastRestoreReport != null) {
                HorizontalDivider()
                Text(
                    text = "Laporan Restore ZIP (schema v${lastRestoreReport.sourceSchemaVersion}): " +
                        "UPLOADED=${lastRestoreReport.uploadedAfterRestore}, " +
                        "PENDING=${lastRestoreReport.pendingAfterRestore}, " +
                        "FAILED=${lastRestoreReport.failedAfterRestore}, " +
                        "baru=${lastRestoreReport.insertedNew}, " +
                        "dipromosikan=${lastRestoreReport.promotedToUploaded}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            HorizontalDivider()
            Text(
                text = "Peringatan keamanan migrasi: selalu Download File Cadangan dan pastikan status TERVERIFIKASI. " +
                    "Ekspor tidak menyertakan password, API Hash, token, kunci Keystore, maupun sesi TDLib. " +
                    "Jangan menghapus atau uninstall aplikasi lama sebelum strategi migrasi selesai diuji; " +
                    "foto/video asli di Gallery dan media yang sudah terkirim ke Saved Messages tetap aman.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun formatBytes(bytes: Long): String {
    return when {
        bytes <= 0L -> "ukuran tidak diketahui"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
