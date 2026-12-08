package com.bankpoker.app.repository

import com.bankpoker.app.data.remote.ApiClient
import com.bankpoker.app.data.remote.ApiService
import com.bankpoker.app.data.remote.TokenManager
import com.bankpoker.app.data.remote.dto.CreateGroupRequest
import com.bankpoker.app.data.remote.dto.CreateGroupResponse
import com.bankpoker.app.data.remote.dto.CreateTableRequest
import com.bankpoker.app.data.remote.dto.CreateTableResponse
import com.bankpoker.app.data.remote.dto.HealthResponse
import com.bankpoker.app.data.remote.dto.InviteCodeResponse
import com.bankpoker.app.data.remote.dto.LoginRequest
import com.bankpoker.app.data.remote.dto.LoginResponse
import com.bankpoker.app.data.remote.dto.MessageResponse
import com.bankpoker.app.data.remote.dto.PendingRequestsResponse
import com.bankpoker.app.data.remote.dto.RegisterRequest
import com.bankpoker.app.data.remote.dto.RegisterResponse
import com.bankpoker.app.data.remote.dto.DirectBuyInRequest
import com.bankpoker.app.data.remote.dto.DirectBuyInResponse
import com.bankpoker.app.data.remote.dto.DirectExitRequest
import com.bankpoker.app.data.remote.dto.DirectExitResponse
import com.bankpoker.app.data.remote.dto.TableActivityResponse
import com.bankpoker.app.data.remote.dto.TableBuyInDto
import com.bankpoker.app.data.remote.dto.TableExitDto
import com.bankpoker.app.data.remote.dto.TablePlayerDto
import com.bankpoker.app.data.remote.dto.GuestRequest
import com.bankpoker.app.data.remote.dto.ActivateRequest
import com.bankpoker.app.data.remote.dto.UpdateProfileRequest
import com.bankpoker.app.data.remote.dto.LookupResponse
import com.bankpoker.app.data.remote.dto.UserDto
import com.bankpoker.app.data.remote.dto.AdminOverviewResponse
import com.bankpoker.app.data.remote.dto.AdminUserDto
import com.bankpoker.app.data.remote.dto.AdminGroupDto
import com.bankpoker.app.data.remote.dto.AdminTableDto
import com.bankpoker.app.data.remote.dto.AdminTablePlayerDto
import com.bankpoker.app.data.remote.dto.ActiveTableSummaryDto
import com.bankpoker.app.data.remote.dto.TableDetailDto
import com.bankpoker.app.data.remote.dto.RemoteEntryFeeDto
import com.bankpoker.app.data.remote.dto.GroupEntryFeesResponse
import com.bankpoker.app.data.remote.dto.UpdateEntryFeeRequest
import com.bankpoker.app.data.remote.dto.UserGroupSummaryDto
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Repository responsible for all network operations against the Node.js backend server.
 */
class RemoteRepository(
    private var apiService: ApiService,
    val tokenManager: TokenManager
) {
    private val gson = Gson()

    fun updateApiService(newService: ApiService) {
        this.apiService = newService
    }

    private fun getAuthHeader(): String {
        val token = tokenManager.getToken()
        return if (!token.isNullOrBlank()) "Bearer $token" else ""
    }

    /**
     * Test connection against the server /api/health endpoint
     */
    suspend fun healthCheck(): Result<HealthResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.healthCheck()
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Health check failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot reach server. Please check your Base URL and WiFi connection."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Log in a user and save the JWT token
     */
    suspend fun login(username: String, password: String): Result<LoginResponse> = withContext(Dispatchers.IO) {
        try {
            val request = LoginRequest(username.trim(), password)
            val response = apiService.login(request)

            if (response.isSuccessful && response.body() != null) {
                val body = response.body()!!
                body.token?.let { token ->
                    tokenManager.saveToken(token)
                    com.bankpoker.app.service.BankPokerMessagingService.syncCurrentToken(tokenManager.context)
                }
                body.user?.let { user ->
                    tokenManager.saveUser(user)
                }
                Result.success(body)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Login failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Request a password reset by username (notifies group admins + super admins)
     */
    suspend fun forgotPassword(username: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.forgotPassword(
                com.bankpoker.app.data.remote.dto.ForgotPasswordRequest(username.trim())
            )
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.message ?: "Reset request submitted")
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to submit reset request (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Complete password reset with 6-character admin code and save session immediately
     */
    suspend fun resetPasswordWithCode(
        username: String,
        resetCode: String,
        newPassword: String
    ): Result<LoginResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.resetPasswordWithCode(
                com.bankpoker.app.data.remote.dto.ResetPasswordWithCodeRequest(
                    username = username.trim(),
                    resetCode = resetCode.trim().uppercase(),
                    newPassword = newPassword
                )
            )
            if (response.isSuccessful && response.body() != null) {
                val body = response.body()!!
                body.token?.let { token ->
                    tokenManager.saveToken(token)
                    com.bankpoker.app.service.BankPokerMessagingService.syncCurrentToken(tokenManager.context)
                }
                body.user?.let { user ->
                    tokenManager.saveUser(user)
                }
                Result.success(body)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to reset password (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getGroupMembers(
        groupId: String
    ): Result<List<com.bankpoker.app.data.remote.dto.GroupMemberDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupMembers(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.members)
            } else {
                Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed to load group members"))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun removeGroupMember(groupId: String, userId: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.removeGroupMember(groupId, userId, getAuthHeader())
            if (response.isSuccessful) {
                Result.success(response.body()?.message ?: "Member removed")
            } else {
                val raw = response.errorBody()?.string()
                Result.failure(Exception(parseErrorMessage(raw) ?: "Cannot remove member"))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateGroupMemberRole(groupId: String, userId: String, role: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.updateGroupMemberRole(
                groupId,
                userId,
                com.bankpoker.app.data.remote.dto.UpdateMemberRoleRequest(role),
                getAuthHeader()
            )
            if (response.isSuccessful) {
                Result.success(response.body()?.message ?: "Role updated")
            } else {
                Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed to update role"))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getGroupAdminOverview(
        groupId: String
    ): Result<com.bankpoker.app.data.remote.dto.GroupAdminOverviewResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupAdminOverview(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Admin access required"))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getGroupAdminTable(
        groupId: String,
        tableId: String
    ): Result<com.bankpoker.app.data.remote.dto.GroupAdminTableDetailResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupAdminTable(groupId, tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed to load table"))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateGroupAdminTableStatus(
        groupId: String,
        tableId: String,
        status: String? = null,
        isDeleted: Boolean? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.updateGroupAdminTableStatus(
                groupId,
                tableId,
                com.bankpoker.app.data.remote.dto.AdminTableStatusRequest(status, isDeleted),
                getAuthHeader()
            )
            if (response.isSuccessful) Result.success(response.body()?.message ?: "Updated")
            else Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun addGroupAdminTablePlayer(groupId: String, tableId: String, name: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.addGroupAdminTablePlayer(
                groupId,
                tableId,
                com.bankpoker.app.data.remote.dto.AdminTablePlayerRequest(name),
                getAuthHeader()
            )
            if (response.isSuccessful) Result.success("Player added")
            else Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteGroupAdminTablePlayer(groupId: String, tableId: String, playerId: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteGroupAdminTablePlayer(groupId, tableId, playerId, getAuthHeader())
            if (response.isSuccessful) Result.success("Player removed")
            else Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateGroupAdminTableTx(
        groupId: String,
        tableId: String,
        isBuyIn: Boolean,
        txId: String,
        amount: Long,
        note: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val req = com.bankpoker.app.data.remote.dto.AdminTableTxRequest(amount = amount, note = note)
            val response = if (isBuyIn) {
                apiService.updateGroupAdminTableBuyIn(groupId, tableId, txId, req, getAuthHeader())
            } else {
                apiService.updateGroupAdminTableExit(groupId, tableId, txId, req, getAuthHeader())
            }
            if (response.isSuccessful) Result.success("Updated")
            else Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteGroupAdminTableTx(
        groupId: String,
        tableId: String,
        isBuyIn: Boolean,
        txId: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = if (isBuyIn) {
                apiService.deleteGroupAdminTableBuyIn(groupId, tableId, txId, getAuthHeader())
            } else {
                apiService.deleteGroupAdminTableExit(groupId, tableId, txId, getAuthHeader())
            }
            if (response.isSuccessful) Result.success("Deleted")
            else Result.failure(Exception(parseErrorMessage(response.errorBody()?.string()) ?: "Failed"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch chronological leaderboard & rank progression history for a group
     */
    suspend fun getGroupLeaderboard(
        groupId: String
    ): Result<com.bankpoker.app.data.remote.dto.LeaderboardResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupLeaderboard(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to load leaderboard (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch pending password reset requests for a group (Group Admin / Super Admin)
     */
    suspend fun getGroupPasswordResets(
        groupId: String
    ): Result<List<com.bankpoker.app.data.remote.dto.PasswordResetRequestDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupPasswordResets(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.requests)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to load reset requests (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Group Admin / Super Admin: generate a 6-char reset code or set temporary password for a member
     */
    suspend fun resetGroupMemberPassword(
        groupId: String,
        userId: String,
        newPassword: String? = null,
        generateCode: Boolean = true
    ): Result<com.bankpoker.app.data.remote.dto.AdminResetPasswordResponse> = withContext(Dispatchers.IO) {
        try {
            val request = com.bankpoker.app.data.remote.dto.AdminResetPasswordRequest(
                newPassword = newPassword,
                generateCode = if (newPassword.isNullOrBlank()) generateCode else false
            )
            val response = apiService.resetGroupMemberPassword(groupId, userId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to reset member password (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Super Admin: generate a 6-char reset code or set temporary password for any user
     */
    suspend fun resetAdminUserPassword(
        userId: String,
        newPassword: String? = null,
        generateCode: Boolean = true
    ): Result<com.bankpoker.app.data.remote.dto.AdminResetPasswordResponse> = withContext(Dispatchers.IO) {
        try {
            val request = com.bankpoker.app.data.remote.dto.AdminResetPasswordRequest(
                newPassword = newPassword,
                generateCode = if (newPassword.isNullOrBlank()) generateCode else false
            )
            val response = apiService.resetAdminUserPassword(userId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to reset user password (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Register a new user
     */
    suspend fun register(
        username: String,
        password: String,
        displayName: String? = null,
        avatarId: String? = null,
        role: String = "PLAYER"
    ): Result<RegisterResponse> = withContext(Dispatchers.IO) {
        try {
            val request = RegisterRequest(username.trim(), password, displayName?.trim(), avatarId, role)
            val response = apiService.register(request)

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Registration failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Join instantly as a Guest
     */
    suspend fun guestJoin(
        displayName: String,
        avatarId: String? = null
    ): Result<LoginResponse> = withContext(Dispatchers.IO) {
        try {
            val request = GuestRequest(displayName.trim(), avatarId)
            val response = apiService.guestJoin(request)

            if (response.isSuccessful && response.body() != null) {
                val body = response.body()!!
                body.token?.let { token ->
                    tokenManager.saveToken(token)
                    com.bankpoker.app.service.BankPokerMessagingService.syncCurrentToken(tokenManager.context)
                }
                body.user?.let { user ->
                    tokenManager.saveUser(user)
                }
                Result.success(body)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Guest join failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Activate a guest account permanently
     */
    suspend fun activateAccount(
        username: String,
        password: String
    ): Result<LoginResponse> = withContext(Dispatchers.IO) {
        try {
            val request = ActivateRequest(username.trim(), password)
            val response = apiService.activateAccount(request, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                val body = response.body()!!
                body.token?.let { token ->
                    tokenManager.saveToken(token)
                    com.bankpoker.app.service.BankPokerMessagingService.syncCurrentToken(tokenManager.context)
                }
                body.user?.let { user ->
                    tokenManager.saveUser(user)
                }
                Result.success(body)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Account activation failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Update user profile
     */
    suspend fun updateProfile(
        displayName: String?,
        avatarId: String?,
        username: String? = null
    ): Result<UserDto> = withContext(Dispatchers.IO) {
        try {
            val request = UpdateProfileRequest(displayName?.trim(), avatarId, username?.trim())
            val response = apiService.updateProfile(request, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                val updatedUser = response.body()!!
                tokenManager.saveUser(updatedUser)
                Result.success(updatedUser)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Profile update failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Smart code lookup (group or table)
     */
    suspend fun lookupCode(code: String): Result<LookupResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.lookupCode(code.trim().uppercase(), getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Invalid code (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Create a new remote group on the server (Admin only)
     */
    suspend fun createGroup(name: String): Result<CreateGroupResponse> = withContext(Dispatchers.IO) {
        try {
            val request = CreateGroupRequest(name.trim())
            val response = apiService.createGroup(request, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Create group failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Create a new remote table on the server (Admin only)
     */
    suspend fun createTable(
        groupId: String,
        name: String,
        chipValue: Long? = null,
        entryFee: Long? = null
    ): Result<CreateTableResponse> = withContext(Dispatchers.IO) {
        try {
            val request = com.bankpoker.app.data.remote.dto.CreateTableRequest(
                groupId = groupId,
                name = name.trim(),
                chipValue = chipValue,
                entryFee = entryFee
            )
            val response = apiService.createTable(request, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Create table failed (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Retrieve invite code for a group (Admin only)
     */
    suspend fun getInviteCode(groupId: String): Result<InviteCodeResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getInviteCode(groupId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to get invite code (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Get pending requests for an online group (Admin only)
     */
    suspend fun getPendingRequests(groupId: String): Result<PendingRequestsResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getPendingRequests(groupId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch pending requests (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Approve a join request (Admin only)
     */
    suspend fun approveJoinRequest(requestId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.approveJoinRequest(requestId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to approve join request (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Reject a join request (Admin only)
     */
    suspend fun rejectJoinRequest(requestId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.rejectJoinRequest(requestId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to reject join request (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Approve a buy-in request (Admin only)
     */
    suspend fun approveBuyInRequest(requestId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.approveBuyInRequest(requestId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to approve buy-in request (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Reject a buy-in request (Admin only)
     */
    suspend fun rejectBuyInRequest(requestId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.rejectBuyInRequest(requestId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to reject buy-in request (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Approve an exit request (Admin only)
     */
    suspend fun approveExitRequest(requestId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.approveExitRequest(requestId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to approve exit request (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Reject an exit request (Admin only)
     */
    suspend fun rejectExitRequest(requestId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.rejectExitRequest(requestId, getAuthHeader())

            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to reject exit request (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch players for a table from backend
     */
    suspend fun getTablePlayers(tableId: String): Result<List<TablePlayerDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getTablePlayers(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.players)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch table players (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch buy-ins for a table from backend
     */
    suspend fun getTableBuyIns(tableId: String): Result<List<TableBuyInDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getTableBuyIns(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.buyIns)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch table buy-ins (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch exits for a table from backend
     */
    suspend fun getTableExits(tableId: String): Result<List<TableExitDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getTableExits(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.exits)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch table exits (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch all table activity (both Direct and Request Buy-Ins and Exits)
     */
    suspend fun getTableActivity(tableId: String): Result<TableActivityResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getTableActivity(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch table activity (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Get table details by ID
     */
    suspend fun getTableDetail(tableId: String): Result<TableDetailDto> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getTableDetail(tableId, getAuthHeader())
            if (response.isSuccessful && response.body()?.table != null) {
                Result.success(response.body()!!.table!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to get table details (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error: Cannot connect to server."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Add player to an online table by name
     */
    suspend fun addTablePlayer(tableId: String, name: String, userId: String? = null): Result<com.google.gson.JsonObject> = withContext(Dispatchers.IO) {
        try {
            val body = com.google.gson.JsonObject().apply {
                addProperty("name", name.trim())
                if (!userId.isNullOrBlank()) {
                    addProperty("userId", userId)
                }
            }
            val response = apiService.addTablePlayer(tableId, body, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to add player (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Direct Buy-In recorded by Admin (without player request)
     */
    suspend fun directBuyIn(
        tableId: String,
        playerId: String? = null,
        userId: String? = null,
        username: String? = null,
        name: String? = null,
        amount: Long,
        note: String? = null
    ): Result<DirectBuyInResponse> = withContext(Dispatchers.IO) {
        try {
            val targetName = (name ?: username)?.trim()
            val request = DirectBuyInRequest(
                userId = userId,
                playerId = playerId,
                username = targetName,
                name = targetName,
                amount = amount,
                note = note
            )
            val response = apiService.directBuyIn(tableId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: if (response.code() == 404) "Player not in this table"
                    else if (response.code() == 401 || response.code() == 403) "Session expired, please login"
                    else "Failed to record direct buy-in (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Direct Exit recorded by Admin (without player request)
     */
    suspend fun directExit(
        tableId: String,
        playerId: String? = null,
        userId: String? = null,
        username: String? = null,
        name: String? = null,
        amount: Long,
        note: String? = null
    ): Result<DirectExitResponse> = withContext(Dispatchers.IO) {
        try {
            val targetName = (name ?: username)?.trim()
            val request = DirectExitRequest(
                userId = userId,
                playerId = playerId,
                username = targetName,
                name = targetName,
                amount = amount,
                note = note
            )
            val response = apiService.directExit(tableId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: if (response.code() == 404) "Player not in this table"
                    else if (response.code() == 401 || response.code() == 403) "Session expired, please login"
                    else "Failed to record direct exit (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Update an exit record amount and note on server
     */
    suspend fun updateExit(
        tableId: String,
        exitId: String,
        amount: Long,
        note: String? = null
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val request = com.bankpoker.app.data.remote.dto.UpdateTransactionRequest(
                amount = amount,
                note = note
            )
            val response = apiService.updateExit(tableId, exitId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to update exit (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Update a buy-in record amount and note on server
     */
    suspend fun updateBuyIn(
        tableId: String,
        buyInId: String,
        amount: Long,
        note: String? = null
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val request = com.bankpoker.app.data.remote.dto.UpdateTransactionRequest(
                amount = amount,
                note = note
            )
            val response = apiService.updateBuyIn(tableId, buyInId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to update buy-in (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Close an online table on server
     */
    suspend fun closeTable(tableId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.closeTable(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to close table (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Sync calculated settlement plan to server for an online group
     */
    suspend fun syncSettlement(
        groupId: String,
        settlements: List<com.bankpoker.app.ui.screens.Settlement>
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val jsonArray = com.google.gson.JsonArray()
            settlements.forEach { s ->
                val obj = JsonObject().apply {
                    addProperty("debtorName", s.fromPlayer)
                    addProperty("creditorName", s.toPlayer)
                    addProperty("payerName", s.fromPlayer)
                    addProperty("receiverName", s.toPlayer)
                    addProperty("fromPlayer", s.fromPlayer)
                    addProperty("toPlayer", s.toPlayer)
                    addProperty("amount", s.amount)
                    addProperty("isPaid", false)
                    addProperty("paid", false)
                }
                jsonArray.add(obj)
            }
            val root = JsonObject().apply {
                add("settlement", jsonArray)
                add("settlements", jsonArray)
            }
            android.util.Log.d("SettlementSync", "Pushing ${settlements.size} rows to server group: $groupId")
            android.util.Log.d("SettlementSync", "Data: ${com.google.gson.Gson().toJson(root)}")

            val response = apiService.syncSettlement(groupId, root, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                android.util.Log.d("SettlementSync", "SUCCESS: Settlement synced")
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to sync settlement plan (HTTP ${response.code()})"
                android.util.Log.e("SettlementSync", "FAILED: $errorMsg (HTTP ${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            android.util.Log.e("SettlementSync", "FAILED: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Fetch server-computed settlement plan for an online group
     */
    suspend fun getGroupSettlement(
        groupId: String
    ): Result<List<com.bankpoker.app.ui.screens.Settlement>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupSettlement(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                val body = response.body()!!
                val settlementsArr = body.getAsJsonArray("settlement") ?: com.google.gson.JsonArray()
                val list = mutableListOf<com.bankpoker.app.ui.screens.Settlement>()
                settlementsArr.forEach { elem ->
                    if (elem.isJsonObject) {
                        val obj = elem.asJsonObject
                        val id = if (obj.has("id") && !obj.get("id").isJsonNull) obj.get("id").asString else ""
                        val fromPlayer = if (obj.has("debtorName") && !obj.get("debtorName").isJsonNull) obj.get("debtorName").asString
                            else if (obj.has("payerName") && !obj.get("payerName").isJsonNull) obj.get("payerName").asString
                            else if (obj.has("fromPlayer") && !obj.get("fromPlayer").isJsonNull) obj.get("fromPlayer").asString
                            else ""
                        val toPlayer = if (obj.has("creditorName") && !obj.get("creditorName").isJsonNull) obj.get("creditorName").asString
                            else if (obj.has("receiverName") && !obj.get("receiverName").isJsonNull) obj.get("receiverName").asString
                            else if (obj.has("toPlayer") && !obj.get("toPlayer").isJsonNull) obj.get("toPlayer").asString
                            else ""
                        val amount = if (obj.has("amount") && !obj.get("amount").isJsonNull) obj.get("amount").asLong else 0L
                        val isPaid = if (obj.has("isPaid") && !obj.get("isPaid").isJsonNull) {
                            try { obj.get("isPaid").asBoolean } catch (_: Exception) { false }
                        } else if (obj.has("paid") && !obj.get("paid").isJsonNull) {
                            try {
                                val p = obj.get("paid")
                                if (p.isJsonPrimitive && p.asJsonPrimitive.isBoolean) p.asBoolean
                                else p.asInt == 1
                            } catch (_: Exception) { false }
                        } else false

                        if (fromPlayer.isNotBlank() && toPlayer.isNotBlank() && amount > 0) {
                            list.add(com.bankpoker.app.ui.screens.Settlement(
                                fromPlayer = fromPlayer,
                                toPlayer = toPlayer,
                                amount = amount,
                                id = id,
                                isPaid = isPaid
                            ))
                        }
                    }
                }
                Result.success(list)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to get settlement plan (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            android.util.Log.e("SettlementSync", "FAILED getGroupSettlement: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Toggle paid status for a settlement record on the server
     */
    suspend fun toggleSettlementPaid(
        groupId: String,
        recordId: String,
        paid: Boolean
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val req = JsonObject().apply {
                addProperty("paid", paid)
                addProperty("recordId", recordId)
            }
            val response = apiService.toggleSettlementPaid(groupId, recordId, req, getAuthHeader())
            if (response.isSuccessful) {
                Result.success(true)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to toggle settlement status (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            android.util.Log.e("SettlementSync", "FAILED toggleSettlementPaid: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Request server to regenerate settlement plan
     */
    suspend fun regenerateSettlementPlan(
        groupId: String
    ): Result<List<com.bankpoker.app.ui.screens.Settlement>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.regenerateSettlement(groupId, getAuthHeader())
            if (response.isSuccessful) {
                getGroupSettlement(groupId)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to regenerate settlement plan (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            android.util.Log.e("SettlementSync", "FAILED regenerateSettlementPlan: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Fetch all tables for a group from server (both ACTIVE and CLOSED)
     */
    suspend fun getGroupTables(groupId: String): Result<List<com.bankpoker.app.data.remote.dto.GroupTableItemDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupTables(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.tables)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch group tables (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch server-computed balances for a group
     */
    suspend fun getGroupBalances(groupId: String): Result<List<com.bankpoker.app.data.remote.dto.ServerPlayerBalanceDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupBalances(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.balances)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch group balances (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: IOException) {
            Result.failure(Exception("Network error, try again"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Sync group player balances snapshot to server for an online group
     */
    suspend fun syncGroupBalances(
        groupId: String,
        balances: List<com.bankpoker.app.data.local.entity.GroupBalance>
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val jsonArray = com.google.gson.JsonArray()
            balances.forEach { b ->
                val obj = JsonObject().apply {
                    addProperty("username", b.playerName)
                    addProperty("playerName", b.playerName)
                    addProperty("balance", b.balance)
                }
                jsonArray.add(obj)
            }
            val root = JsonObject().apply {
                add("balances", jsonArray)
            }
            android.util.Log.d("SettlementSync", "Pushing ${balances.size} balances to server group: $groupId")
            android.util.Log.d("SettlementSync", "Data: ${com.google.gson.Gson().toJson(root)}")

            val response = apiService.syncGroupBalances(groupId, root, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                android.util.Log.d("SettlementSync", "SUCCESS: Balances synced")
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to sync balances (HTTP ${response.code()})"
                android.util.Log.e("SettlementSync", "FAILED balances sync: $errorMsg (HTTP ${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            android.util.Log.e("SettlementSync", "FAILED balances sync: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Record payment on server for an online group
     */
    suspend fun recordPayment(
        groupId: String,
        fromPlayer: String,
        toPlayer: String,
        amount: Long
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val request = JsonObject().apply {
                addProperty("fromPlayer", fromPlayer)
                addProperty("toPlayer", toPlayer)
                addProperty("amount", amount)
            }
            val response = apiService.recordGroupPayment(groupId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to record payment (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fetch all payments for a group from server (excluding soft-deleted)
     */
    suspend fun getGroupPayments(
        groupId: String
    ): Result<List<com.bankpoker.app.data.remote.dto.GroupPaymentDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupPayments(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.payments)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch payments (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Update an existing payment on server
     */
    suspend fun updateGroupPayment(
        groupId: String,
        paymentId: String,
        amount: Long,
        fromPlayer: String? = null,
        toPlayer: String? = null
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val request = JsonObject().apply {
                addProperty("amount", amount)
                if (!fromPlayer.isNullOrBlank()) addProperty("fromPlayer", fromPlayer)
                if (!toPlayer.isNullOrBlank()) addProperty("toPlayer", toPlayer)
            }
            val response = apiService.updateGroupPayment(groupId, paymentId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to update payment (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Soft delete a payment on server
     */
    suspend fun deleteGroupPayment(
        groupId: String,
        paymentId: String
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteGroupPayment(groupId, paymentId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to delete payment (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Bulk import offline group data to server and convert to online
     */
    suspend fun importGroup(
        request: JsonObject
    ): Result<com.bankpoker.app.data.remote.dto.ImportGroupResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.importGroup(request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to convert group to online (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Sync/Push invite code to server for an online group (self-heal)
     */
    suspend fun syncInviteCode(
        groupId: String,
        inviteCode: String
    ): Result<com.bankpoker.app.data.remote.dto.MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val request = JsonObject().apply {
                addProperty("inviteCode", inviteCode.trim().toUpperCase())
            }
            val response = apiService.syncInviteCode(groupId, request, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to sync invite code (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    data class EntryFeeStatusSyncItem(
        val playerId: String? = null,
        val userId: String? = null,
        val playerName: String,
        val isPaid: Boolean
    )

    /**
     * Sync table entry fee statuses to server for an online table (preferring userId & playerId)
     */
    suspend fun syncEntryFeeStatuses(
        tableId: String,
        statuses: List<Pair<String, Boolean>>
    ): Result<MessageResponse> = syncEntryFeeStatusesDetailed(
        tableId = tableId,
        statuses = statuses.map { (name, paid) -> EntryFeeStatusSyncItem(playerName = name, isPaid = paid) }
    )

    suspend fun syncEntryFeeStatusesDetailed(
        tableId: String,
        statuses: List<EntryFeeStatusSyncItem>
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val jsonArray = com.google.gson.JsonArray()
            statuses.forEach { item ->
                val obj = JsonObject().apply {
                    if (!item.playerId.isNullOrBlank()) addProperty("playerId", item.playerId)
                    if (!item.userId.isNullOrBlank()) addProperty("userId", item.userId)
                    addProperty("playerName", item.playerName)
                    addProperty("isPaid", item.isPaid)
                }
                jsonArray.add(obj)
            }
            val root = JsonObject().apply {
                add("statuses", jsonArray)
            }
            android.util.Log.d("EntryFeeSync", "Pushing ${statuses.size} entry fee statuses to table: $tableId")

            val response = apiService.syncEntryFee(tableId, root, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                android.util.Log.d("EntryFeeSync", "SUCCESS: Entry fee statuses synced")
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to sync entry fee status (HTTP ${response.code()})"
                android.util.Log.e("EntryFeeSync", "FAILED: $errorMsg (HTTP ${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            android.util.Log.e("EntryFeeSync", "FAILED: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun getGroupEntryFeesResponse(groupId: String): Result<GroupEntryFeesResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getGroupEntryFees(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to fetch entry fees (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getGroupEntryFees(groupId: String): Result<List<RemoteEntryFeeDto>> = withContext(Dispatchers.IO) {
        val res = getGroupEntryFeesResponse(groupId)
        if (res.isSuccess) {
            Result.success(res.getOrNull()?.entryFees ?: emptyList())
        } else {
            Result.failure(res.exceptionOrNull() ?: Exception("Failed to fetch entry fees"))
        }
    }

    suspend fun updateEntryFeeRecord(
        groupId: String,
        feeId: String,
        paid: Boolean,
        amount: Long? = null,
        userId: String? = null
    ): Result<RemoteEntryFeeDto> = withContext(Dispatchers.IO) {
        try {
            val request = UpdateEntryFeeRequest(paid = paid, amount = amount, userId = userId)
            val response = apiService.updateEntryFeeRecord(groupId, feeId, request, getAuthHeader())
            if (response.isSuccessful && response.body()?.entryFee != null) {
                Result.success(response.body()!!.entryFee!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to update entry fee (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteEntryFeeRecord(
        groupId: String,
        feeId: String
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteEntryFeeRecord(groupId, feeId, getAuthHeader())
            if (response.isSuccessful) {
                Result.success(true)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to delete entry fee (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteTablePlayer(tableId: String, playerId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteTablePlayer(tableId, playerId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to delete player (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createQuickTable(
        name: String,
        chipValue: Long?,
        entryFee: Long?,
        playerNames: List<String> = emptyList()
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        try {
            val body = JsonObject().apply {
                addProperty("name", name)
                if (chipValue != null) addProperty("chipValue", chipValue)
                if (entryFee != null) addProperty("entryFee", entryFee)
                val arr = com.google.gson.JsonArray()
                playerNames.forEach { arr.add(it) }
                add("playerNames", arr)
            }
            val response = apiService.createQuickTable(body, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to create quick table (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun publishTable(tableId: String): Result<JsonObject> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.publishTable(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string())
                    ?: "Failed to publish table (HTTP ${response.code()})"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getNotifications(): Result<com.bankpoker.app.data.remote.dto.NotificationListResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getNotifications(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to fetch notifications"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun markNotificationRead(id: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.markNotificationRead(id, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to mark notification read"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun markAllNotificationsRead(): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.markAllNotificationsRead(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to mark all read"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getNotificationSettings(): Result<Map<String, Boolean>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getNotificationSettings(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.settings)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get settings"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateNotificationSettings(settings: Map<String, Boolean>): Result<Map<String, Boolean>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.updateNotificationSettings(settings, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.settings)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to update settings"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun registerFcmToken(fcmToken: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.registerFcmToken(
                mapOf("token" to fcmToken, "platform" to "android"),
                getAuthHeader()
            )
            if (response.isSuccessful) {
                Result.success(true)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to register FCM token"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // --- Admin Operations ---

    suspend fun getAdminOverview(): Result<AdminOverviewResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getAdminOverview(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get admin overview"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAdminUsers(): Result<List<AdminUserDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getAdminUsers(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.users)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get admin users"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateAdminUserRole(userId: String, role: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.updateAdminUserRole(userId, mapOf("role" to role), getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to update user role"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteAdminUser(userId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteAdminUser(userId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to delete user"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAdminGroups(): Result<List<AdminGroupDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getAdminGroups(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.groups)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get admin groups"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteAdminGroup(groupId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteAdminGroup(groupId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to delete group"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAdminTables(): Result<List<AdminTableDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getAdminTables(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.tables)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get admin tables"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteAdminTable(tableId: String): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteAdminTable(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to delete table"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAdminTablePlayers(tableId: String): Result<List<AdminTablePlayerDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getAdminTablePlayers(tableId, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.players)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get table players"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateAdminTablePlayer(
        tableId: String,
        playerId: String,
        name: String? = null,
        balanceAdjustment: Long? = null
    ): Result<MessageResponse> = withContext(Dispatchers.IO) {
        try {
            val body = mutableMapOf<String, Any>()
            if (!name.isNullOrBlank()) body["name"] = name.trim()
            if (balanceAdjustment != null) body["balanceAdjustment"] = balanceAdjustment
            val response = apiService.updateAdminTablePlayer(tableId, playerId, body, getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to update table player"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // --- Active Tables & My Groups ---

    suspend fun getActiveTables(): Result<List<ActiveTableSummaryDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getActiveTables(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.tables)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get active tables"
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getMyGroups(): Result<List<UserGroupSummaryDto>> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getMyGroups(getAuthHeader())
            if (response.isSuccessful && response.body() != null) {
                val groups = response.body()!!.groups
                saveCachedUserGroups(groups)
                Result.success(groups)
            } else {
                val cached = getCachedUserGroups()
                if (cached.isNotEmpty()) {
                    Result.success(cached.map { it.copy(isStale = true) })
                } else {
                    val errorMsg = parseErrorMessage(response.errorBody()?.string()) ?: "Failed to get user groups"
                    Result.failure(Exception(errorMsg))
                }
            }
        } catch (e: Exception) {
            val cached = getCachedUserGroups()
            if (cached.isNotEmpty()) {
                Result.success(cached.map { it.copy(isStale = true) })
            } else {
                Result.failure(e)
            }
        }
    }

    private fun saveCachedUserGroups(groups: List<UserGroupSummaryDto>) {
        try {
            val prefs = tokenManager.context.getSharedPreferences("cached_groups_prefs", android.content.Context.MODE_PRIVATE)
            val json = gson.toJson(groups)
            prefs.edit().putString("cached_my_groups", json).putLong("cached_my_groups_time", System.currentTimeMillis()).apply()
        } catch (_: Exception) {}
    }

    fun getCachedUserGroups(): List<UserGroupSummaryDto> {
        return try {
            val prefs = tokenManager.context.getSharedPreferences("cached_groups_prefs", android.content.Context.MODE_PRIVATE)
            val json = prefs.getString("cached_my_groups", null) ?: return emptyList()
            val type = object : com.google.gson.reflect.TypeToken<List<UserGroupSummaryDto>>() {}.type
            gson.fromJson<List<UserGroupSummaryDto>>(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseErrorMessage(errorBody: String?): String? {
        if (errorBody.isNullOrBlank()) return null
        return try {
            val json = gson.fromJson(errorBody, JsonObject::class.java)
            if (json.has("error")) json.get("error").asString
            else if (json.has("message")) json.get("message").asString
            else errorBody
        } catch (e: Exception) {
            errorBody
        }
    }
}
