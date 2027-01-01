package id.tmpa.telegramautobackup.data.db

enum class UploadStatus {
    PENDING,
    UPLOADING,
    UPLOADED,
    FAILED,
    SKIPPED
}

enum class MediaKind {
    PHOTO,
    VIDEO
}
