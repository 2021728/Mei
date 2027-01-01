package com.ljyh.mei.data.model.room

enum class SourceType { STREAM, DOWNLOAD, LOCAL }

enum class DownloadStatus {
    PENDING, WAITING_QUOTA, WAITING_NETWORK, WAITING_RETRY, RESOLVING, DOWNLOADING,
    VERIFYING, PUBLISHING, PAUSED, COMPLETED, FAILED;

    /** Stages a running or queued worker can be in; the UI treats them as active. */
    val isActive: Boolean
        get() = this == PENDING || this == WAITING_QUOTA || this == WAITING_NETWORK ||
            this == WAITING_RETRY || this == RESOLVING || this == DOWNLOADING ||
            this == VERIFYING || this == PUBLISHING
}

/** Whether a locally stored download is still usable as a playback source. */
enum class LocalSourceState { OK, MISSING, CORRUPT }

enum class PlaylistType {
    USER, NETEAST, AUTO_RECENT, AUTO_DOWNLOAD, AUTO_MOST, FOLDER, LOCAL_ALL, FAVORITES, LOSSLESS
}
