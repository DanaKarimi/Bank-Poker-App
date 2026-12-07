package com.bankpoker.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.bankpoker.app.data.local.entity.CachedGroupMember

@Dao
interface CachedGroupMemberDao {
    @Query("SELECT * FROM cached_group_members WHERE groupId = :groupId ORDER BY displayName ASC")
    suspend fun getMembersByGroupId(groupId: String): List<CachedGroupMember>

    @Query("DELETE FROM cached_group_members WHERE groupId = :groupId")
    suspend fun deleteByGroupId(groupId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(members: List<CachedGroupMember>)

    @Transaction
    suspend fun replaceGroupMembers(groupId: String, members: List<CachedGroupMember>) {
        deleteByGroupId(groupId)
        if (members.isNotEmpty()) {
            insertAll(members)
        }
    }
}
