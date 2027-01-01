package id.tmpa.telegramautobackup.tdlib

sealed interface TdConnectionStatus {
    data object Unknown : TdConnectionStatus
    data object WaitingForNetwork : TdConnectionStatus
    data object Connecting : TdConnectionStatus
    data object Updating : TdConnectionStatus
    data object Ready : TdConnectionStatus
}

data class TelegramAccountInfo(
    val userId: Long,
    val displayName: String,
    val username: String?,
    val phoneNumber: String,
    val savedMessagesChatId: Long
)

sealed interface TdAuthState {
    data object Initializing : TdAuthState
    data object WaitingCredentials : TdAuthState
    data object WaitingParameters : TdAuthState
    data object WaitingPhoneNumber : TdAuthState
    data object WaitingEmailAddress : TdAuthState
    data class WaitingEmailCode(
        val emailPattern: String
    ) : TdAuthState
    data class WaitingCode(
        val phoneNumberHint: String
    ) : TdAuthState
    data class WaitingPassword(
        val passwordHint: String,
        val recoveryEmailPattern: String
    ) : TdAuthState
    data object WaitingRegistrationUnsupported : TdAuthState
    data class Ready(
        val account: TelegramAccountInfo?
    ) : TdAuthState
    data object LoggingOut : TdAuthState
    data object Closing : TdAuthState
    data object Closed : TdAuthState
    data class Error(
        val message: String,
        val code: Int? = null
    ) : TdAuthState
}

class TdException(
    val code: Int,
    override val message: String,
    val retryAfterSeconds: Double = 0.0
) : RuntimeException("TDLib error ($code): $message")

class TdTimeoutWithMessageException(
    val localMessageId: Long,
    val tdFileId: Int?,
    override val message: String
) : RuntimeException(message)

sealed interface TdMessageCheckResult {
    data class Sent(val remoteMessageId: Long) : TdMessageCheckResult
    data class StillSending(val localMessageId: Long, val tdFileId: Int?) : TdMessageCheckResult
    data class Failed(
        val code: Int,
        val message: String,
        val retryAfterSeconds: Double
    ) : TdMessageCheckResult
    data object NotFound : TdMessageCheckResult
}

data class MediaUploadResult(
    val localMessageId: Long,
    val remoteMessageId: Long,
    val tdFileId: Int?
)
