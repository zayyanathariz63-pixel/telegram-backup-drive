package id.tmpa.telegramautobackup.tdlib

import android.content.Context
import android.os.Build
import id.tmpa.telegramautobackup.BuildConfig
import id.tmpa.telegramautobackup.security.SecureKeyStore
import id.tmpa.telegramautobackup.security.TelegramApiCredentials
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pengelola resmi TDLib (org.drinkless.tdlib.Client & TdApi).
 *
 * - Database & file TDLib disimpan di noBackupFilesDir internal aplikasi.
 * - Kunci enkripsi database dibuat secara acak dan dilindungi Android Keystore.
 * - Chat Saved Messages ditemukan melalui GetMe() -> CreatePrivateChat(user.id, true).
 * - Status Ready hanya dipancarkan setelah TDLib benar-benar mencapai AuthorizationStateReady.
 */
class TdClientManager(
    private val context: Context,
    private val keyStore: SecureKeyStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _authState = MutableStateFlow<TdAuthState>(TdAuthState.Initializing)
    val authState: StateFlow<TdAuthState> = _authState.asStateFlow()

    private val _connectionStatus = MutableStateFlow<TdConnectionStatus>(TdConnectionStatus.Unknown)
    val connectionStatus: StateFlow<TdConnectionStatus> = _connectionStatus.asStateFlow()

    private val _accountInfo = MutableStateFlow<TelegramAccountInfo?>(null)
    val accountInfo: StateFlow<TelegramAccountInfo?> = _accountInfo.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile
    private var client: Client? = null

    @Volatile
    private var currentCredentials: TelegramApiCredentials? = null

    @Volatile
    private var rawAuthState: TdApi.AuthorizationState? = null

    private val initializing = AtomicBoolean(false)
    private val accountMutex = Mutex()

    private data class PendingMessageUpload(
        val deferred: CompletableDeferred<TdApi.Message>,
        val onProgress: (Long) -> Unit
    )

    private val pendingByMessageId = ConcurrentHashMap<Long, PendingMessageUpload>()
    private val fileIdToMessageId = ConcurrentHashMap<Int, Long>()

    private val tdlibDbDir: File
        get() = File(context.noBackupFilesDir, "tdlib/db").apply { mkdirs() }

    private val tdlibFilesDir: File
        get() = File(context.noBackupFilesDir, "tdlib/files").apply { mkdirs() }

    fun hasCredentials(): Boolean {
        val creds = keyStore.loadApiCredentials(
            BuildConfig.TELEGRAM_API_ID,
            BuildConfig.TELEGRAM_API_HASH
        )
        return creds?.isValid() == true
    }

    fun getCredentialsSource(): TelegramApiCredentials.Source? {
        return keyStore.loadApiCredentials(
            BuildConfig.TELEGRAM_API_ID,
            BuildConfig.TELEGRAM_API_HASH
        )?.source
    }

    fun clearError() {
        _lastError.value = null
    }

    @Synchronized
    fun startIfReady() {
        val credentials = keyStore.loadApiCredentials(
            BuildConfig.TELEGRAM_API_ID,
            BuildConfig.TELEGRAM_API_HASH
        )
        if (credentials == null || !credentials.isValid()) {
            _authState.value = TdAuthState.WaitingCredentials
            return
        }
        currentCredentials = credentials

        if (client != null) {
            rawAuthState?.let { handleAuthorizationState(it) }
            return
        }
        if (!initializing.compareAndSet(false, true)) return

        try {
            // Hindari menulis metadata sensitif ke file log atau logcat
            runCatching {
                Client.execute(TdApi.SetLogVerbosityLevel(1))
                Client.execute(TdApi.SetLogStream(TdApi.LogStreamEmpty()))
            }

            _authState.value = TdAuthState.Initializing
            _lastError.value = null

            client = Client.create(
                { update -> handleUpdate(update) },
                { error -> _lastError.value = error.message ?: "Kesalahan pembaruan TDLib" },
                { error -> _lastError.value = error.message ?: "Kesalahan internal TDLib" }
            )
        } catch (ule: UnsatisfiedLinkError) {
            client = null
            _authState.value = TdAuthState.Error(
                "Library native libtdjni.so tidak ditemukan di APK ini. " +
                    "Pastikan APK dibangun melalui pipeline GitHub Actions TDLib (scripts/build-tdlib-arm64.sh)."
            )
        } catch (t: Throwable) {
            client = null
            _authState.value = TdAuthState.Error(
                t.message ?: "Gagal menginisialisasi TDLib."
            )
        } finally {
            initializing.set(false)
        }
    }

    fun saveCredentialsAndStart(apiId: Int, apiHash: String) {
        try {
            keyStore.saveApiCredentials(apiId, apiHash)
            _lastError.value = null
            currentCredentials = keyStore.loadApiCredentials(
                BuildConfig.TELEGRAM_API_ID,
                BuildConfig.TELEGRAM_API_HASH
            )
            if (client == null) {
                startIfReady()
            } else if (rawAuthState is TdApi.AuthorizationStateWaitTdlibParameters) {
                sendTdlibParameters()
            }
        } catch (t: Throwable) {
            _lastError.value = t.message ?: "Kredensial API tidak valid."
        }
    }

    suspend fun submitPhoneNumber(phoneNumber: String) {
        val cleaned = phoneNumber.trim()
        require(cleaned.startsWith("+") && cleaned.length >= 8) {
            "Masukkan nomor telepon internasional dengan kode negara, misalnya +628123456789."
        }
        _lastError.value = null
        sendRequest(
            TdApi.SetAuthenticationPhoneNumber(
                cleaned,
                TdApi.PhoneNumberAuthenticationSettings()
            )
        )
    }

    suspend fun submitEmailAddress(emailAddress: String) {
        val cleaned = emailAddress.trim()
        require(cleaned.contains("@")) { "Masukkan alamat email yang valid." }
        _lastError.value = null
        sendRequest(TdApi.SetAuthenticationEmailAddress(cleaned))
    }

    suspend fun submitEmailCode(code: String) {
        val cleaned = code.trim()
        require(cleaned.isNotEmpty()) { "Kode verifikasi email tidak boleh kosong." }
        _lastError.value = null
        sendRequest(
            TdApi.CheckAuthenticationEmailCode(
                TdApi.EmailAddressAuthenticationCode(cleaned)
            )
        )
    }

    suspend fun submitAuthCode(code: String) {
        val cleaned = code.trim()
        require(cleaned.isNotEmpty()) { "Kode login Telegram tidak boleh kosong." }
        _lastError.value = null
        sendRequest(TdApi.CheckAuthenticationCode(cleaned))
    }

    suspend fun submitPassword(password: String) {
        require(password.isNotEmpty()) { "Password 2FA tidak boleh kosong." }
        _lastError.value = null
        sendRequest(TdApi.CheckAuthenticationPassword(password))
    }

    suspend fun logOut() {
        _lastError.value = null
        _accountInfo.value = null
        sendRequest(TdApi.LogOut())
    }

    fun isAuthorizedReady(): Boolean = _authState.value is TdAuthState.Ready

    suspend fun ensureAccountAndSavedMessages(): TelegramAccountInfo {
        _accountInfo.value?.let { return it }
        return accountMutex.withLock {
            _accountInfo.value?.let { return@withLock it }
            if (!isAuthorizedReady()) {
                throw IllegalStateException("TDLib belum mencapai AuthorizationStateReady.")
            }
            val me = sendRequest(TdApi.GetMe())
            val savedChat = sendRequest(TdApi.CreatePrivateChat(me.id, true))
            val fullName = listOf(me.firstName, me.lastName)
                .filter { !it.isNullOrBlank() }
                .joinToString(" ")
                .ifBlank { "Akun Telegram" }
            val username = me.usernames?.editableUsername?.takeIf { it.isNotBlank() }

            val info = TelegramAccountInfo(
                userId = me.id,
                displayName = fullName,
                username = username,
                phoneNumber = me.phoneNumber.orEmpty(),
                savedMessagesChatId = savedChat.id
            )
            _accountInfo.value = info
            _authState.value = TdAuthState.Ready(info)
            info
        }
    }

    suspend fun uploadPhotoToSavedMessages(
        localPath: String,
        caption: String,
        width: Int,
        height: Int,
        onMessageQueued: (localMessageId: Long, tdFileId: Int?) -> Unit,
        onProgress: (uploadedBytes: Long) -> Unit
    ): MediaUploadResult {
        val account = ensureAccountAndSavedMessages()
        val inputPhoto = TdApi.InputPhoto().apply {
            photo = TdApi.InputFileLocal(localPath)
            thumbnail = null
            video = null
            addedStickerFileIds = IntArray(0)
            this.width = width.coerceAtLeast(0)
            this.height = height.coerceAtLeast(0)
        }
        val content = TdApi.InputMessagePhoto().apply {
            photo = inputPhoto
            this.caption = TdApi.FormattedText(caption, emptyArray())
            showCaptionAboveMedia = false
            selfDestructType = null
            hasSpoiler = false
        }
        return sendMediaMessage(
            chatId = account.savedMessagesChatId,
            content = content,
            onMessageQueued = onMessageQueued,
            onProgress = onProgress
        )
    }

    suspend fun uploadVideoToSavedMessages(
        localPath: String,
        caption: String,
        durationSeconds: Int,
        width: Int,
        height: Int,
        onMessageQueued: (localMessageId: Long, tdFileId: Int?) -> Unit,
        onProgress: (uploadedBytes: Long) -> Unit
    ): MediaUploadResult {
        val account = ensureAccountAndSavedMessages()
        val inputVideo = TdApi.InputVideo().apply {
            video = TdApi.InputFileLocal(localPath)
            thumbnail = null
            cover = null
            startTimestamp = 0
            addedStickerFileIds = IntArray(0)
            duration = durationSeconds.coerceAtLeast(0)
            this.width = width.coerceAtLeast(0)
            this.height = height.coerceAtLeast(0)
            supportsStreaming = true
        }
        val content = TdApi.InputMessageVideo().apply {
            video = inputVideo
            this.caption = TdApi.FormattedText(caption, emptyArray())
            showCaptionAboveMedia = false
            selfDestructType = null
            hasSpoiler = false
        }
        return sendMediaMessage(
            chatId = account.savedMessagesChatId,
            content = content,
            onMessageQueued = onMessageQueued,
            onProgress = onProgress
        )
    }

    /**
     * Mengunggah file jenis apa pun (PDF, DOCX, PPTX, XLSX, ZIP, RAR, 7Z, MP3, WAV, APK, AAB,
     * JSON, XML, HTML, CSS, JS, SQL, GIF, HEIC, MKV, AVI, WEBM, file tanpa ekstensi, dll.)
     * sebagai dokumen Telegram asli agar nama file, ekstensi, dan isi biner tetap utuh.
     */
    suspend fun uploadDocumentToSavedMessages(
        localPath: String,
        caption: String,
        onMessageQueued: (localMessageId: Long, tdFileId: Int?) -> Unit,
        onProgress: (uploadedBytes: Long) -> Unit
    ): MediaUploadResult {
        val account = ensureAccountAndSavedMessages()
        val inputDocument = TdApi.InputDocument().apply {
            document = TdApi.InputFileLocal(localPath)
            thumbnail = null
            disableContentTypeDetection = true
        }
        val content = TdApi.InputMessageDocument().apply {
            document = inputDocument
            this.caption = TdApi.FormattedText(caption, emptyArray())
        }
        return sendMediaMessage(
            chatId = account.savedMessagesChatId,
            content = content,
            onMessageQueued = onMessageQueued,
            onProgress = onProgress
        )
    }

    private suspend fun sendMediaMessage(
        chatId: Long,
        content: TdApi.InputMessageContent,
        onMessageQueued: (localMessageId: Long, tdFileId: Int?) -> Unit,
        onProgress: (uploadedBytes: Long) -> Unit
    ): MediaUploadResult {
        val request = TdApi.SendMessage().apply {
            this.chatId = chatId
            topicId = null
            replyTo = null
            options = TdApi.MessageSendOptions().apply {
                disableNotification = true
                fromBackground = true
            }
            replyMarkup = null
            inputMessageContent = content
        }

        val initialMessage = sendRequest(request)
        val localMessageId = initialMessage.id
        val tdFileId = extractUploadingFileId(initialMessage.content)

        onMessageQueued(localMessageId, tdFileId)

        val sendingState = initialMessage.sendingState
        if (sendingState == null) {
            return MediaUploadResult(
                localMessageId = localMessageId,
                remoteMessageId = initialMessage.id,
                tdFileId = tdFileId
            )
        }
        if (sendingState is TdApi.MessageSendingStateFailed) {
            throw TdException(
                code = sendingState.error.code,
                message = sendingState.error.message,
                retryAfterSeconds = sendingState.retryAfter
            )
        }

        return awaitMessageCompletion(
            chatId = accountChatIdOrNull(chatId),
            localMessageId = localMessageId,
            tdFileId = tdFileId,
            timeoutMs = UPLOAD_TIMEOUT_MS,
            onProgress = onProgress
        )
    }

    private fun accountChatIdOrNull(chatId: Long): Long? = chatId.takeIf { it != 0L }

    /**
     * Memeriksa status pesan TDLib secara resmi sebelum mengirim ulang,
     * untuk mencegah duplikasi upload setelah timeout atau proses aplikasi terhenti.
     */
    suspend fun checkMessageStatus(localMessageId: Long): TdMessageCheckResult {
        val account = ensureAccountAndSavedMessages()
        val message = try {
            sendRequest(TdApi.GetMessageLocally(account.savedMessagesChatId, localMessageId))
        } catch (tdErr: TdException) {
            if (tdErr.code == 404) {
                return TdMessageCheckResult.NotFound
            }
            try {
                sendRequest(TdApi.GetMessage(account.savedMessagesChatId, localMessageId))
            } catch (remoteErr: TdException) {
                return if (remoteErr.code == 404) {
                    TdMessageCheckResult.NotFound
                } else {
                    TdMessageCheckResult.Failed(
                        code = remoteErr.code,
                        message = remoteErr.message,
                        retryAfterSeconds = remoteErr.retryAfterSeconds
                    )
                }
            }
        }

        return when (val state = message.sendingState) {
            null -> TdMessageCheckResult.Sent(remoteMessageId = message.id)
            is TdApi.MessageSendingStatePending -> TdMessageCheckResult.StillSending(
                localMessageId = message.id,
                tdFileId = extractUploadingFileId(message.content)
            )
            is TdApi.MessageSendingStateFailed -> TdMessageCheckResult.Failed(
                code = state.error.code,
                message = state.error.message,
                retryAfterSeconds = state.retryAfter
            )
            else -> TdMessageCheckResult.StillSending(
                localMessageId = message.id,
                tdFileId = extractUploadingFileId(message.content)
            )
        }
    }

    /**
     * Menunggu penyelesaian pesan yang masih berstatus sending di TDLib tanpa mengirim ulang.
     */
    suspend fun awaitPendingMessageUpload(
        localMessageId: Long,
        tdFileId: Int?,
        onProgress: (uploadedBytes: Long) -> Unit,
        timeoutMs: Long = PENDING_RECHECK_TIMEOUT_MS
    ): MediaUploadResult {
        val chatId = _accountInfo.value?.savedMessagesChatId
        return awaitMessageCompletion(
            chatId = chatId,
            localMessageId = localMessageId,
            tdFileId = tdFileId,
            timeoutMs = timeoutMs,
            onProgress = onProgress
        )
    }

    private suspend fun awaitMessageCompletion(
        chatId: Long?,
        localMessageId: Long,
        tdFileId: Int?,
        timeoutMs: Long,
        onProgress: (uploadedBytes: Long) -> Unit
    ): MediaUploadResult {
        val deferred = CompletableDeferred<TdApi.Message>()
        val pending = PendingMessageUpload(deferred, onProgress)
        pendingByMessageId[localMessageId] = pending
        if (tdFileId != null) {
            fileIdToMessageId[tdFileId] = localMessageId
        }

        // Tutup race window antara kembalinya SendMessage dan registrasi listener di map
        // apabila TDLib sudah menyelesaikan/menggagalkan pesan pada thread callback lain.
        if (chatId != null && !deferred.isCompleted) {
            scope.launch {
                if (deferred.isCompleted) return@launch
                val snapshot = runCatching {
                    sendRequest(TdApi.GetMessageLocally(chatId, localMessageId))
                }.getOrNull() ?: return@launch

                when (val state = snapshot.sendingState) {
                    null -> {
                        pendingByMessageId.remove(localMessageId, pending)
                        deferred.complete(snapshot)
                    }
                    is TdApi.MessageSendingStateFailed -> {
                        pendingByMessageId.remove(localMessageId, pending)
                        deferred.completeExceptionally(
                            TdException(
                                code = state.error.code,
                                message = state.error.message,
                                retryAfterSeconds = state.retryAfter
                            )
                        )
                    }
                    else -> Unit
                }
            }
        }

        return try {
            val completed = withTimeout(timeoutMs) {
                deferred.await()
            }
            MediaUploadResult(
                localMessageId = localMessageId,
                remoteMessageId = completed.id,
                tdFileId = tdFileId
            )
        } catch (tce: TimeoutCancellationException) {
            throw TdTimeoutWithMessageException(
                localMessageId = localMessageId,
                tdFileId = tdFileId,
                message = tce.message ?: "Batas waktu menunggu konfirmasi upload TDLib tercapai."
            )
        } finally {
            pendingByMessageId.remove(localMessageId, pending)
            if (tdFileId != null) {
                fileIdToMessageId.remove(tdFileId, localMessageId)
            }
        }
    }

    private fun extractUploadingFileId(content: TdApi.MessageContent?): Int? {
        return when (content) {
            is TdApi.MessagePhoto -> content.photo.sizes.maxByOrNull {
                it.width.toLong() * it.height.toLong()
            }?.photo?.id
            is TdApi.MessageVideo -> content.video.video.id
            is TdApi.MessageDocument -> content.document.document.id
            is TdApi.MessageAudio -> content.audio.audio.id
            else -> null
        }
    }

    private fun handleUpdate(update: TdApi.Object) {
        when (update) {
            is TdApi.UpdateAuthorizationState -> {
                handleAuthorizationState(update.authorizationState)
            }
            is TdApi.UpdateConnectionState -> {
                _connectionStatus.value = when (update.state) {
                    is TdApi.ConnectionStateWaitingForNetwork -> TdConnectionStatus.WaitingForNetwork
                    is TdApi.ConnectionStateConnecting,
                    is TdApi.ConnectionStateConnectingToProxy -> TdConnectionStatus.Connecting
                    is TdApi.ConnectionStateUpdating -> TdConnectionStatus.Updating
                    is TdApi.ConnectionStateReady -> TdConnectionStatus.Ready
                    else -> TdConnectionStatus.Unknown
                }
            }
            is TdApi.UpdateFile -> {
                val file = update.file
                val messageId = fileIdToMessageId[file.id] ?: return
                val pending = pendingByMessageId[messageId] ?: return
                val uploaded = file.remote?.uploadedSize ?: 0L
                pending.onProgress(uploaded)
            }
            is TdApi.UpdateMessageSendSucceeded -> {
                val pending = pendingByMessageId.remove(update.oldMessageId)
                pending?.deferred?.complete(update.message)
            }
            is TdApi.UpdateMessageSendFailed -> {
                val pending = pendingByMessageId.remove(update.oldMessageId)
                val failedState = update.message?.sendingState as? TdApi.MessageSendingStateFailed
                pending?.deferred?.completeExceptionally(
                    TdException(
                        code = update.error.code,
                        message = update.error.message,
                        retryAfterSeconds = failedState?.retryAfter ?: 0.0
                    )
                )
            }
        }
    }

    private fun handleAuthorizationState(state: TdApi.AuthorizationState) {
        rawAuthState = state
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                _authState.value = TdAuthState.WaitingParameters
                sendTdlibParameters()
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                _accountInfo.value = null
                _authState.value = TdAuthState.WaitingPhoneNumber
            }
            is TdApi.AuthorizationStateWaitEmailAddress -> {
                _authState.value = TdAuthState.WaitingEmailAddress
            }
            is TdApi.AuthorizationStateWaitEmailCode -> {
                _authState.value = TdAuthState.WaitingEmailCode(
                    emailPattern = state.codeInfo?.emailAddressPattern.orEmpty()
                )
            }
            is TdApi.AuthorizationStateWaitCode -> {
                _authState.value = TdAuthState.WaitingCode(
                    phoneNumberHint = state.codeInfo?.phoneNumber.orEmpty()
                )
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                _authState.value = TdAuthState.WaitingPassword(
                    passwordHint = state.passwordHint.orEmpty(),
                    recoveryEmailPattern = state.recoveryEmailAddressPattern.orEmpty()
                )
            }
            is TdApi.AuthorizationStateWaitRegistration -> {
                _authState.value = TdAuthState.WaitingRegistrationUnsupported
            }
            is TdApi.AuthorizationStateReady -> {
                // Baru emit Ready setelah TDLib benar-benar berada pada AuthorizationStateReady
                _authState.value = TdAuthState.Ready(_accountInfo.value)
                scope.launch {
                    runCatching { ensureAccountAndSavedMessages() }
                        .onFailure { err ->
                            _lastError.value = err.message
                                ?: "Gagal membaca identitas akun atau chat Saved Messages."
                        }
                }
            }
            is TdApi.AuthorizationStateLoggingOut -> {
                _accountInfo.value = null
                _authState.value = TdAuthState.LoggingOut
            }
            is TdApi.AuthorizationStateClosing -> {
                failAllPendingUploads("Sesi TDLib sedang ditutup.")
                _authState.value = TdAuthState.Closing
            }
            is TdApi.AuthorizationStateClosed -> {
                failAllPendingUploads("Sesi TDLib telah ditutup.")
                _accountInfo.value = null
                client = null
                _authState.value = TdAuthState.Closed
                // Re-inisialisasi otomatis agar pengguna dapat login kembali setelah logout
                if (hasCredentials()) {
                    scope.launch { startIfReady() }
                }
            }
        }
    }

    private fun sendTdlibParameters() {
        val creds = currentCredentials ?: keyStore.loadApiCredentials(
            BuildConfig.TELEGRAM_API_ID,
            BuildConfig.TELEGRAM_API_HASH
        )
        if (creds == null || !creds.isValid()) {
            _authState.value = TdAuthState.WaitingCredentials
            return
        }
        currentCredentials = creds

        val keyBytes = try {
            keyStore.getOrCreateTdlibDatabaseKey()
        } catch (t: Throwable) {
            _authState.value = TdAuthState.Error(
                "Gagal membuat kunci enkripsi Android Keystore: ${t.message}"
            )
            return
        }

        val params = TdApi.SetTdlibParameters().apply {
            useTestDc = false
            databaseDirectory = tdlibDbDir.absolutePath
            filesDirectory = tdlibFilesDir.absolutePath
            databaseEncryptionKey = keyBytes
            useFileDatabase = true
            useChatInfoDatabase = true
            useMessageDatabase = true
            useSecretChats = false
            apiId = creds.apiId
            apiHash = creds.apiHash
            systemLanguageCode = Locale.getDefault().toLanguageTag().ifBlank { "id" }
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" }
            systemVersion = "Android ${Build.VERSION.RELEASE}"
            applicationVersion = BuildConfig.VERSION_NAME
        }

        scope.launch {
            runCatching { sendRequest(params) }
                .onFailure { err ->
                    _lastError.value = err.message ?: "Gagal mengirim parameter TDLib."
                }
        }
    }

    private fun failAllPendingUploads(reason: String) {
        val iterator = pendingByMessageId.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            entry.value.deferred.completeExceptionally(IllegalStateException(reason))
            iterator.remove()
        }
        fileIdToMessageId.clear()
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : TdApi.Object> sendRequest(function: TdApi.Function<T>): T {
        val activeClient = client
            ?: throw IllegalStateException("Client TDLib belum siap.")

        return suspendCancellableCoroutine { continuation ->
            activeClient.send(
                function,
                { result ->
                    if (!continuation.isActive) return@send
                    if (result is TdApi.Error) {
                        continuation.resumeWithException(TdException(result.code, result.message))
                    } else {
                        continuation.resume(result as T)
                    }
                },
                { exception ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(exception)
                    }
                }
            )
        }
    }

    companion object {
        private const val UPLOAD_TIMEOUT_MS = 10L * 60L * 1000L
        private const val PENDING_RECHECK_TIMEOUT_MS = 90L * 1000L
    }
}
