package com.bankpoker.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index

@Entity(
    tableName = "cached_group_members",
    primaryKeys = ["groupId", "userId"],
    indices = [
        Index(value = ["groupId"], name = "index_cached_group_members_groupId")
    ]
)
data class CachedGroupMember(
    val groupId: String,
    val userId: String,
    val username: String,
    val displayName: String,
    val avatarId: String?,
    val role: String,
    val updatedAt: Long = System.currentTimeMillis()
)
