package com.ljyh.mei.di.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.ljyh.mei.data.model.room.LocalSource
import kotlinx.coroutines.flow.Flow

@Dao
interface LocalSourceDao {
    @Query("SELECT * FROM local_source WHERE songId = :songId")
    suspend fun get(songId: String): LocalSource?

    @Query("SELECT * FROM local_source")
    fun observeAll(): Flow<List<LocalSource>>

    @Query("SELECT * FROM local_source WHERE state != 'OK'")
    suspend fun broken(): List<LocalSource>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(source: LocalSource)

    @Query("DELETE FROM local_source WHERE songId = :songId")
    suspend fun delete(songId: String)

    @Query("UPDATE local_source SET state = :state, detail = :detail, checkedAt = :time WHERE songId = :songId")
    suspend fun markState(songId: String, state: String, detail: String, time: Long)
}
