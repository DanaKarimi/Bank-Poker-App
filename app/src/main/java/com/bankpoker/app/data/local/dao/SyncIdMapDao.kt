package com.bankpoker.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bankpoker.app.data.local.entity.SyncIdMapEntity

@Dao
interface SyncIdMapDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(mapping: SyncIdMapEntity)

    @Query("SELECT serverId FROM sync_id_map WHERE localId = :localId LIMIT 1")
    suspend fun getServerId(localId: String): String?

    @Query("SELECT * FROM sync_id_map")
    suspend fun getAll(): List<SyncIdMapEntity>

    @Query("SELECT localId FROM sync_id_map")
    suspend fun getAllLocalIds(): List<String>
}
