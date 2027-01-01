package id.tmpa.telegramautobackup.data.db

enum class UploadStatus {
    PENDING,
    UPLOADING,
    UPLOADED,
    RETRY,
    FAILED,
    SKIPPED
}

enum class MediaKind {
    PHOTO,
    VIDEO
}

enum class UploadErrorCategory {
    NETWORK,
    FLOOD_WAIT,
    TIMEOUT_UNKNOWN,
    FILE_MISSING,
    PERMISSION_REVOKED,
    TDLIB_ERROR,
    UNKNOWN
}
