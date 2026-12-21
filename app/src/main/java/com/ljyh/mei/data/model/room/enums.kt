package com.ljyh.mei.data.model.room

enum class SourceType { STREAM, DOWNLOAD, LOCAL }

enum class DownloadStatus {
    PENDING, WAITING_QUOTA, RESOLVING, DOWNLOADING, VERIFYING, PAUSED, COMPLETED, FAILED;

    /** Stages a running worker can be in; the UI treats them as active. */
    val isActive: Boolean
        get() = this == PENDING || this == WAITING_QUOTA || this == RESOLVING ||
            this == DOWNLOADING || this == VERIFYING
}

/** Whether a locally stored download is still usable as a playback source. */
enum class LocalSourceState { OK, MISSING, CORRUPT }

enum class PlaylistType {
    USER, NETEAST, AUTO_RECENT, AUTO_DOWNLOAD, AUTO_MOST, FOLDER, LOCAL_ALL, FAVORITES, LOSSLESS
}
