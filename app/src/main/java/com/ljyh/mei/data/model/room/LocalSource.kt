package com.ljyh.mei.data.model.room

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Ledger of locally stored audio files the app may prefer over online sources. A row is updated
 * by [com.ljyh.mei.download.LocalSourceRegistry] whenever a file is downloaded, scanned or found
 * missing, so "local first" never hands the player a URI whose file has vanished.
 */
@Entity(tableName = "local_source")
data class LocalSource(
    @PrimaryKey val songId: String,
    val path: String,
    val sourceType: String,
    /** [LocalSourceState] name. */
    val state: String,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val container: String? = null,
    /** Measured [com.ljyh.mei.playback.source.QualityTier] name. */
    val tier: String? = null,
    val durationMs: Long = 0,
    val checkedAt: Long,
    val detail: String = "",
)
