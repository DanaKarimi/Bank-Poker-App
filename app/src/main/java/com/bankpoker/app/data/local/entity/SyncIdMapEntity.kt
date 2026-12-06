package com.bankpoker.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "sync_id_map")
data class SyncIdMapEntity(
    @PrimaryKey
    val localId: String,
    val serverId: String,
    val entityType: String,
    val createdAt: Long = System.currentTimeMillis()
)
