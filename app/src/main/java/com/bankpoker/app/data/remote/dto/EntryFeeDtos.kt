package com.bankpoker.app.data.remote.dto

import com.google.gson.annotations.SerializedName

data class GroupEntryFeesResponse(
    @SerializedName("entryFees") val entryFees: List<RemoteEntryFeeDto> = emptyList(),
    @SerializedName("canManage") val canManage: Boolean = false,
    @SerializedName("isAdmin") val isAdmin: Boolean = false
)

data class RemoteEntryFeeDto(
    @SerializedName("id") val id: String,
    @SerializedName("groupId") val groupId: String,
    @SerializedName("tableId") val tableId: String? = null,
    @SerializedName("tableName") val tableName: String? = null,
    @SerializedName("userId") val userId: String? = null,
    @SerializedName("playerName") val playerName: String,
    @SerializedName("displayName") val displayName: String? = null,
    @SerializedName("username") val username: String? = null,
    @SerializedName("avatarId") val avatarId: String? = null,
    @SerializedName("amount") val amount: Long = 0L,
    @SerializedName("paid") val paid: Boolean = false,
    @SerializedName("timestamp") val timestamp: Long = 0L
)

data class UpdateEntryFeeRequest(
    @SerializedName("paid") val paid: Boolean,
    @SerializedName("amount") val amount: Long? = null,
    @SerializedName("userId") val userId: String? = null
)

data class UpdateEntryFeeResponse(
    @SerializedName("message") val message: String,
    @SerializedName("entryFee") val entryFee: RemoteEntryFeeDto? = null
)
