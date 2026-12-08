package com.bankpoker.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.bankpoker.app.data.local.entity.GroupBalance
import com.bankpoker.app.data.local.entity.Payment
import com.bankpoker.app.data.local.entity.PlayerGroup
import com.bankpoker.app.data.local.entity.PokerTable
import com.bankpoker.app.data.local.entity.UnpaidEntryFeeInfo
import com.bankpoker.app.data.local.entity.EntryFeeHistoryInfo
import com.bankpoker.app.data.remote.dto.CreateTableResponse
import com.bankpoker.app.repository.PokerRepository
import com.bankpoker.app.repository.RemoteRepository
import com.bankpoker.app.data.remote.dto.GroupTableItem
import com.bankpoker.app.data.remote.dto.toGroupTableItem
import com.bankpoker.app.data.remote.dto.toPokerTable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class GroupDetailViewModel(
    private val repository: PokerRepository,
    private val groupId: String,
    private val remoteRepository: RemoteRepository? = null,
    private val socketManager: com.bankpoker.app.data.remote.SocketManager? = null
) : ViewModel() {

    private val _group = MutableStateFlow<PlayerGroup?>(null)
    val group: StateFlow<PlayerGroup?> = _group.asStateFlow()

    val tables: Flow<List<PokerTable>> = repository.getTablesByGroupId(groupId)

    private val _serverTables = MutableStateFlow<List<GroupTableItem>>(emptyList())
    val groupTables: Flow<List<GroupTableItem>> = combine(_serverTables, repository.getTablesByGroupId(groupId)) { serverList, localList ->
        if (serverList.isNotEmpty()) {
            serverList
        } else {
            localList.map { it.toGroupTableItem() }
        }
    }
    val balances: Flow<List<GroupBalance>> = repository.getBalancesByGroupId(groupId)
    val payments: Flow<List<Payment>> = repository.getPaymentsByGroupId(groupId)
    val entryFeeDebtors: Flow<List<UnpaidEntryFeeInfo>> = repository.getUnpaidEntryFeeDebtorsByGroupId(groupId)
    val entryFeeHistory: Flow<List<EntryFeeHistoryInfo>> = repository.getEntryFeeHistoryByGroupId(groupId)

    private val _serverSettlement = MutableStateFlow<List<com.bankpoker.app.ui.screens.Settlement>>(emptyList())
    val serverSettlement: StateFlow<List<com.bankpoker.app.ui.screens.Settlement>> = _serverSettlement.asStateFlow()

    private val _isOffline = MutableStateFlow(false)
    val isOffline: StateFlow<Boolean> = _isOffline.asStateFlow()

    private val _passwordResetRequests = MutableStateFlow<List<com.bankpoker.app.data.remote.dto.PasswordResetRequestDto>>(emptyList())
    val passwordResetRequests: StateFlow<List<com.bankpoker.app.data.remote.dto.PasswordResetRequestDto>> = _passwordResetRequests.asStateFlow()

    private val _leaderboard = MutableStateFlow<com.bankpoker.app.data.remote.dto.LeaderboardResponse?>(null)
    val leaderboard: StateFlow<com.bankpoker.app.data.remote.dto.LeaderboardResponse?> = _leaderboard.asStateFlow()

    private val _isLoadingLeaderboard = MutableStateFlow(false)
    val isLoadingLeaderboard: StateFlow<Boolean> = _isLoadingLeaderboard.asStateFlow()

    private val _isGroupAdmin = MutableStateFlow(false)
    val isGroupAdmin: StateFlow<Boolean> = _isGroupAdmin.asStateFlow()

    private val _adminOverview = MutableStateFlow<com.bankpoker.app.data.remote.dto.GroupAdminOverviewResponse?>(null)
    val adminOverview: StateFlow<com.bankpoker.app.data.remote.dto.GroupAdminOverviewResponse?> = _adminOverview.asStateFlow()

    private val _isLoadingAdmin = MutableStateFlow(false)
    val isLoadingAdmin: StateFlow<Boolean> = _isLoadingAdmin.asStateFlow()

    private var debouncedRefreshJob: Job? = null
    private var inFlightTablesJob: Job? = null
    private var inFlightBalancesJob: Job? = null
    private var inFlightSettlementJob: Job? = null

    /**
     * Coalesce rapid Socket.IO / UI refresh triggers into at most 1 network refresh per 500ms.
     * Wave 1 fetches core tables + balances immediately; Wave 2 defers settlement by 400ms.
     */
    fun scheduleGroupRefresh(includeLeaderboard: Boolean = false, delayMs: Long = 500L) {
        if (remoteRepository == null) return
        debouncedRefreshJob?.cancel()
        debouncedRefreshJob = viewModelScope.launch {
            if (delayMs > 0L) delay(delayMs)
            fetchServerTables()
            fetchServerBalances()
            delay(400L)
            fetchServerSettlement()
            if (includeLeaderboard) {
                fetchLeaderboard()
            }
        }
    }

    fun fetchAdminOverview() {
        if (remoteRepository == null) return
        viewModelScope.launch {
            _isLoadingAdmin.value = true
            try {
                val g = _group.value ?: repository.getGroupById(groupId)
                val targetGroupId = g?.serverId ?: groupId
                val res = remoteRepository.getGroupAdminOverview(targetGroupId)
                if (res.isSuccess) {
                    _isGroupAdmin.value = true
                    _adminOverview.value = res.getOrNull()
                }
            } catch (e: Exception) {
                Log.w("GroupDetailVM", "Non-admin or error loading admin overview", e)
            } finally {
                _isLoadingAdmin.value = false
            }
        }
    }

    fun updateGroupMemberRole(userId: String, role: String, onResult: (Result<String>) -> Unit) {
        if (remoteRepository == null) return
        viewModelScope.launch {
            val g = _group.value ?: repository.getGroupById(groupId)
            val res = remoteRepository.updateGroupMemberRole(g?.serverId ?: groupId, userId, role)
            if (res.isSuccess) fetchAdminOverview()
            onResult(res)
        }
    }

    fun removeGroupMember(userId: String, onResult: (Result<String>) -> Unit) {
        if (remoteRepository == null) return
        viewModelScope.launch {
            val g = _group.value ?: repository.getGroupById(groupId)
            val res = remoteRepository.removeGroupMember(g?.serverId ?: groupId, userId)
            if (res.isSuccess) {
                fetchAdminOverview()
                fetchServerBalances()
                fetchLeaderboard()
            }
            onResult(res)
        }
    }

    fun loadAdminTableDetail(tableId: String, onLoaded: (com.bankpoker.app.data.remote.dto.GroupAdminTableDetailResponse?) -> Unit) {
        if (remoteRepository == null) return
        viewModelScope.launch {
            val g = _group.value ?: repository.getGroupById(groupId)
            val res = remoteRepository.getGroupAdminTable(g?.serverId ?: groupId, tableId)
            onLoaded(res.getOrNull())
        }
    }

    fun updateAdminTableStatus(tableId: String, status: String? = null, isDeleted: Boolean? = null, onResult: (Result<String>) -> Unit) {
        if (remoteRepository == null) return
        viewModelScope.launch {
            val g = _group.value ?: repository.getGroupById(groupId)
            val res = remoteRepository.updateGroupAdminTableStatus(g?.serverId ?: groupId, tableId, status, isDeleted)
            if (res.isSuccess) {
                fetchAdminOverview()
                fetchServerTables()
                fetchServerBalances()
                fetchLeaderboard()
            }
            onResult(res)
        }
    }

    fun updateAdminTableTx(tableId: String, isBuyIn: Boolean, txId: String, amount: Long, note: String?, onResult: (Result<String>) -> Unit) {
        if (remoteRepository == null) return
        viewModelScope.launch {
            val g = _group.value ?: repository.getGroupById(groupId)
            val res = remoteRepository.updateGroupAdminTableTx(g?.serverId ?: groupId, tableId, isBuyIn, txId, amount, note)
            if (res.isSuccess) {
                fetchAdminOverview()
                fetchServerBalances()
                fetchLeaderboard()
            }
            onResult(res)
        }
    }

    fun deleteAdminTableTx(tableId: String, isBuyIn: Boolean, txId: String, onResult: (Result<String>) -> Unit) {
        if (remoteRepository == null) return
        viewModelScope.launch {
            val g = _group.value ?: repository.getGroupById(groupId)
            val res = remoteRepository.deleteGroupAdminTableTx(g?.serverId ?: groupId, tableId, isBuyIn, txId)
            if (res.isSuccess) {
                fetchAdminOverview()
                fetchServerBalances()
                fetchLeaderboard()
            }
            onResult(res)
        }
    }

    fun fetchLeaderboard() {
        if (remoteRepository == null) return
        viewModelScope.launch {
            _isLoadingLeaderboard.value = true
            try {
                val g = _group.value ?: repository.getGroupById(groupId)
                val targetGroupId = g?.serverId ?: groupId
                val res = remoteRepository.getGroupLeaderboard(targetGroupId)
                if (res.isSuccess) {
                    _leaderboard.value = res.getOrNull()
                }
            } catch (e: Exception) {
                Log.w("GroupDetailVM", "Non-fatal error fetching leaderboard", e)
            } finally {
                _isLoadingLeaderboard.value = false
            }
        }
    }

    fun fetchPasswordResets() {
        if (remoteRepository == null) return
        viewModelScope.launch {
            try {
                val g = _group.value ?: repository.getGroupById(groupId)
                val targetGroupId = g?.serverId ?: groupId
                val res = remoteRepository.getGroupPasswordResets(targetGroupId)
                if (res.isSuccess) {
                    _passwordResetRequests.value = res.getOrNull() ?: emptyList()
                }
            } catch (e: Exception) {
                Log.w("GroupDetailVM", "Non-fatal error fetching password resets", e)
            }
        }
    }

    fun resetMemberPassword(
        userId: String,
        newPassword: String? = null,
        generateCode: Boolean = true,
        onResult: (Result<com.bankpoker.app.data.remote.dto.AdminResetPasswordResponse>) -> Unit
    ) {
        if (remoteRepository == null) {
            onResult(Result.failure(Exception("Online connection required")))
            return
        }
        viewModelScope.launch {
            val g = _group.value ?: repository.getGroupById(groupId)
            val targetGroupId = g?.serverId ?: groupId
            val res = remoteRepository.resetGroupMemberPassword(
                groupId = targetGroupId,
                userId = userId,
                newPassword = newPassword,
                generateCode = generateCode
            )
            if (res.isSuccess) {
                fetchPasswordResets()
            }
            onResult(res)
        }
    }

    init {
        viewModelScope.launch {
            var g = repository.getGroupById(groupId)
            if (g == null && remoteRepository != null) {
                try {
                    val groupsRes = remoteRepository.getMyGroups()
                    val match = groupsRes.getOrNull()?.find { it.id == groupId }
                    if (match != null) {
                        g = repository.createGroup(
                            name = match.name,
                            mode = "ONLINE",
                            serverId = match.id,
                            customId = match.id
                        )
                    }
                } catch (e: Exception) {
                    Log.w("GroupDetailVM", "Failed to resolve group from server on init", e)
                }
            }
            _group.value = g
            val sId = g?.serverId ?: g?.id ?: groupId
            socketManager?.joinGroup(sId)
            fetchServerTables()
            fetchServerBalances()
            delay(400L)
            fetchServerSettlement()
            fetchLeaderboard()
            fetchAdminOverview()
        }

        viewModelScope.launch {
            com.bankpoker.app.data.sync.NetworkMonitor.syncCompleted.collect {
                scheduleGroupRefresh(delayMs = 200L)
            }
        }

        if (socketManager != null) {
            viewModelScope.launch {
                socketManager.events.collect { event ->
                    when (event.event) {
                        "entry_fee_updated" -> {
                            val eventGroupId = event.payload?.optString("groupId", "")
                            val currentGroup = _group.value ?: repository.getGroupById(groupId)
                            val sId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
                            if (eventGroupId.isNullOrEmpty() || eventGroupId == sId || eventGroupId == groupId) {
                                handleEntryFeeUpdated(event.payload)
                            }
                        }
                        "table_created", "table_closed", "table_updated", "table_published",
                        "buyin_recorded", "buyin_updated", "exit_recorded", "exit_updated",
                        "settlement_done", "group_updated", "payment_created", "payment_updated", "payment_deleted" -> {
                            val eventGroupId = event.payload?.optString("groupId", "")
                            val currentGroup = _group.value ?: repository.getGroupById(groupId)
                            val sId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
                            if (eventGroupId.isNullOrEmpty() || eventGroupId == sId || eventGroupId == groupId) {
                                scheduleGroupRefresh()
                            }
                        }
                    }
                }
            }
        }
    }

    fun handleEntryFeeUpdated(payload: org.json.JSONObject?) {
        if (payload == null) {
            fetchServerTables()
            return
        }
        val tableId = payload.optString("tableId", "")
        val paid = payload.optBoolean("paid", false)
        val playerId = payload.optString("playerId", "")
        val hasPaidCount = payload.has("paidCount") && !payload.isNull("paidCount")
        val paidCount = if (hasPaidCount) payload.optInt("paidCount") else null
        val hasSeatedCount = payload.has("seatedCount") && !payload.isNull("seatedCount")
        val seatedCount = if (hasSeatedCount) payload.optInt("seatedCount") else null

        viewModelScope.launch {
            val matchedTableId = if (tableId.isNotEmpty()) {
                tableId
            } else if (playerId.isNotEmpty()) {
                repository.getPlayerById(playerId)?.tableId
            } else {
                null
            }

            if (!matchedTableId.isNullOrEmpty()) {
                _serverTables.value = _serverTables.value.map { t ->
                    if (t.id == matchedTableId) {
                        t.copy(
                            paidCount = paidCount ?: t.paidCount,
                            seatedCount = seatedCount ?: t.seatedCount
                        )
                    } else {
                        t
                    }
                }
            }
            scheduleGroupRefresh()
        }
    }

    fun fetchServerTables() {
        if (remoteRepository == null) return
        if (inFlightTablesJob?.isActive == true) return
        inFlightTablesJob = viewModelScope.launch {
            if (repository.getPendingOutboxCount() > 0) {
                Log.d("GroupDetailVM", "Refresh barrier: skipping fetchServerTables while outbox has pending ops")
                return@launch
            }
            try {
                val currentGroup = _group.value ?: repository.getGroupById(groupId)
                val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
                var result = remoteRepository.getGroupTables(serverGroupId)
                if (result.isFailure) {
                    delay(500L)
                    result = remoteRepository.getGroupTables(serverGroupId)
                }
                if (result.isSuccess) {
                    val serverList = result.getOrNull() ?: emptyList()
                    val mapped = serverList.map { it.toGroupTableItem() }
                    _serverTables.value = mapped

                    // Authoritative reconciliation in Room (purges stale localId rows when outbox is empty)
                    val roomTables = mapped.map { it.toPokerTable() }
                    repository.reconcileGroupTables(groupId, roomTables)
                } else {
                    Log.w("GroupDetailVM", "Failed to fetch server tables: ${result.exceptionOrNull()?.message}")
                }
            } catch (e: Exception) {
                Log.e("GroupDetailVM", "Error in fetchServerTables: ${e.message}")
            }
        }
    }

    fun fetchServerBalances() {
        if (remoteRepository == null) return
        if (inFlightBalancesJob?.isActive == true) return
        inFlightBalancesJob = viewModelScope.launch {
            if (repository.getPendingOutboxCount() > 0) {
                Log.d("GroupDetailVM", "Refresh barrier: skipping fetchServerBalances while outbox has pending ops")
                return@launch
            }
            try {
                val currentGroup = _group.value ?: repository.getGroupById(groupId)
                val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
                var result = remoteRepository.getGroupBalances(serverGroupId)
                if (result.isFailure) {
                    delay(500L)
                    result = remoteRepository.getGroupBalances(serverGroupId)
                }
                if (result.isSuccess) {
                    val serverList = result.getOrNull() ?: emptyList()
                    val mapped = serverList.map { dto ->
                        GroupBalance(
                            id = "${groupId}_${dto.name.trim().lowercase()}",
                            groupId = groupId,
                            playerName = dto.name.trim(),
                            balance = dto.balance
                        )
                    }
                    repository.replaceGroupBalances(groupId, mapped)
                    _isOffline.value = false
                } else {
                    _isOffline.value = true
                    Log.w("GroupDetailVM", "Failed to fetch server balances: ${result.exceptionOrNull()?.message}")
                }
            } catch (e: Exception) {
                _isOffline.value = true
                Log.e("GroupDetailVM", "Error in fetchServerBalances: ${e.message}")
            }
        }
    }

    fun fetchServerSettlement() {
        if (remoteRepository == null) return
        if (inFlightSettlementJob?.isActive == true) return
        inFlightSettlementJob = viewModelScope.launch {
            if (repository.getPendingOutboxCount() > 0) return@launch
            try {
                val currentGroup = _group.value ?: repository.getGroupById(groupId)
                val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
                val result = remoteRepository.getGroupSettlement(serverGroupId)
                result.onSuccess { list ->
                    _serverSettlement.value = list
                }.onFailure { e ->
                    Log.e("GroupDetailVM", "Failed to fetch server settlement: ${e.message}")
                }
            } catch (e: Exception) {
                Log.e("GroupDetailVM", "Error in fetchServerSettlement: ${e.message}")
            }
        }
    }

    fun markEntryFeePaid(playerId: String) {
        viewModelScope.launch {
            repository.toggleEntryFee(playerId, true)
            val currentGroup = _group.value ?: repository.getGroupById(groupId)
            if (currentGroup?.mode == "ONLINE" && remoteRepository != null) {
                val player = repository.getPlayerById(playerId)
                if (player != null) {
                    val table = repository.getTableById(player.tableId)
                    val tableId = table?.id ?: player.tableId
                    val players = repository.getPlayersForTableOnce(player.tableId)
                    val statuses = players.map { Pair(it.name, if (it.id == playerId) true else it.entryFeePaid) }
                    try {
                        remoteRepository.syncEntryFeeStatuses(tableId, statuses)
                    } catch (e: Exception) {
                        Log.e("GroupDetail", "Failed to sync entry fee status: ${e.message}")
                    }
                }
            }
        }
    }

    fun recordManualPayment(payerName: String, receiverName: String, amount: Long) {
        viewModelScope.launch {
            val localPaymentId = repository.recordManualPayment(groupId, payerName, receiverName, amount)
            val currentGroup = _group.value ?: repository.getGroupById(groupId)
            val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
            if (currentGroup?.mode == "ONLINE" && remoteRepository != null) {
                val res = remoteRepository.recordPayment(serverGroupId, payerName, receiverName, amount)
                if (res.isSuccess) {
                    if (localPaymentId != null) {
                        repository.rekeySyncedPayment(localPaymentId, null)
                    }
                    syncSettlementToServer()
                    syncGroupStatsToServer()
                } else {
                    val payload = org.json.JSONObject().apply {
                        put("groupId", serverGroupId)
                        put("fromPlayer", payerName)
                        put("toPlayer", receiverName)
                        put("amount", amount)
                    }
                    repository.enqueueOutbox("ADD_PAYMENT", localPaymentId ?: java.util.UUID.randomUUID().toString(), payload.toString())
                }
            }
        }
    }

    fun updateGroupName(newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            repository.updateGroupName(groupId, trimmed)
            _group.value = _group.value?.copy(name = trimmed)
        }
    }

    fun deleteGroup() {
        viewModelScope.launch {
            repository.deleteGroupCascade(groupId)
        }
    }

    fun createTable(
        name: String,
        chipValue: Long?,
        hasEntryFee: Boolean,
        entryFee: Long?,
        onSuccess: ((PokerTable) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        viewModelScope.launch {
            val currentGroup = _group.value ?: repository.getGroupById(groupId)
            val isOnline = (currentGroup == null || !currentGroup.mode.equals("OFFLINE", ignoreCase = true)) && remoteRepository != null
            val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
            if (isOnline) {
                // Online group: API call -> Server success -> Room Insert
                val result = remoteRepository!!.createTable(
                    groupId = serverGroupId,
                    name = name.trim(),
                    chipValue = chipValue,
                    entryFee = if (hasEntryFee) entryFee else null
                )
                if (result.isSuccess) {
                    val resObj = result.getOrNull()
                    val serverTableId = resObj?.resolvedTableId?.takeIf { it.isNotBlank() } ?: resObj?.tableId
                    if (serverTableId.isNullOrBlank()) {
                        onError?.invoke("Server failed to return a valid table ID.")
                        return@launch
                    }
                    val table = repository.createTable(
                        name = name.trim(),
                        chipValue = chipValue,
                        groupId = groupId,
                        hasEntryFee = hasEntryFee,
                        entryFee = entryFee,
                        customId = serverTableId
                    )
                    fetchServerTables()
                    onSuccess?.invoke(table)
                } else {
                    val errMsg = result.exceptionOrNull()?.message ?: ""
                    if (com.bankpoker.app.data.sync.SyncOutboxManager.isPermanentClientError(errMsg)) {
                        onError?.invoke(errMsg.ifBlank { "Failed to create online table on server." })
                    } else {
                        // Offline-first fallback: create table locally & enqueue CREATE_TABLE
                        val localTable = repository.createTable(
                            name = name.trim(),
                            chipValue = chipValue,
                            groupId = groupId,
                            hasEntryFee = hasEntryFee,
                            entryFee = entryFee
                        )
                        val payload = org.json.JSONObject().apply {
                            put("groupId", serverGroupId)
                            put("name", name.trim())
                            if (chipValue != null) put("chipValue", chipValue)
                            put("hasEntryFee", hasEntryFee)
                            if (hasEntryFee && entryFee != null) put("entryFee", entryFee)
                        }
                        repository.enqueueOutbox("CREATE_TABLE", localTable.id, payload.toString())
                        _serverTables.value = listOf(localTable.toGroupTableItem()) + _serverTables.value
                        onSuccess?.invoke(localTable)
                    }
                }
            } else {
                // Offline group: Direct local creation in Room
                val table = repository.createTable(
                    name = name.trim(),
                    chipValue = chipValue,
                    groupId = groupId,
                    hasEntryFee = hasEntryFee,
                    entryFee = entryFee
                )
                fetchServerTables()
                onSuccess?.invoke(table)
            }
        }
    }

    fun updateTable(tableId: String, name: String, chipValue: Long?, hasEntryFee: Boolean, entryFee: Long?) {
        viewModelScope.launch {
            repository.updateTable(tableId, name, chipValue, hasEntryFee, entryFee)
            fetchServerTables()
        }
    }

    fun deleteTable(tableId: String) {
        viewModelScope.launch {
            repository.deleteTableCascade(tableId)
            fetchServerTables()
        }
    }

    suspend fun getTableDetailsCount(tableId: String): Pair<Int, Int> {
        return repository.getTableDetailsCount(tableId)
    }

    fun recordPayment(fromPlayer: String, toPlayer: String, amount: Long) {
        viewModelScope.launch {
            val localPaymentId = repository.recordPayment(groupId, fromPlayer, toPlayer, amount)
            val currentGroup = _group.value ?: repository.getGroupById(groupId)
            val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
            if (currentGroup?.mode == "ONLINE" && remoteRepository != null) {
                val res = remoteRepository.recordPayment(serverGroupId, fromPlayer, toPlayer, amount)
                if (res.isSuccess) {
                    if (localPaymentId != null) {
                        repository.rekeySyncedPayment(localPaymentId, null)
                    }
                    fetchServerSettlement()
                    syncGroupStatsToServer()
                } else {
                    val payload = org.json.JSONObject().apply {
                        put("groupId", serverGroupId)
                        put("fromPlayer", fromPlayer)
                        put("toPlayer", toPlayer)
                        put("amount", amount)
                    }
                    repository.enqueueOutbox("ADD_PAYMENT", localPaymentId ?: java.util.UUID.randomUUID().toString(), payload.toString())
                }
            }
        }
    }

    fun toggleSettlementPaid(settlement: com.bankpoker.app.ui.screens.Settlement) {
        viewModelScope.launch {
            val currentGroup = _group.value ?: repository.getGroupById(groupId)
            val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
            val nextPaid = !settlement.isPaid
            if (currentGroup?.mode == "ONLINE" && remoteRepository != null) {
                // Optimistically remove from pending settlements list
                if (nextPaid) {
                    _serverSettlement.value = _serverSettlement.value.filter { it.id != settlement.id }
                    repository.recordPayment(groupId, settlement.fromPlayer, settlement.toPlayer, settlement.amount)
                }
                if (settlement.id.isNotBlank()) {
                    remoteRepository.toggleSettlementPaid(serverGroupId, settlement.id, nextPaid)
                }
                fetchServerSettlement()
                fetchServerBalances()
            } else {
                repository.recordPayment(groupId, settlement.fromPlayer, settlement.toPlayer, settlement.amount)
            }
        }
    }

    fun regenerateSettlement() {
        if (remoteRepository == null) return
        viewModelScope.launch {
            val currentGroup = _group.value ?: repository.getGroupById(groupId)
            if (currentGroup?.mode == "ONLINE") {
                val serverGroupId = currentGroup.serverId ?: currentGroup.id
                val result = remoteRepository.regenerateSettlementPlan(serverGroupId)
                result.onSuccess { list ->
                    _serverSettlement.value = list
                }
            }
        }
    }

    fun syncSettlementToServer() {
        fetchServerSettlement()
    }

    fun syncGroupStatsToServer() {
        if (remoteRepository == null) return
        viewModelScope.launch {
            try {
                val currentGroup = _group.value ?: repository.getGroupById(groupId)
                if (currentGroup?.mode == "ONLINE") {
                    val serverGroupId = currentGroup.serverId ?: currentGroup.id
                    val currentBalances = repository.getBalancesByGroupIdOnce(groupId)
                    android.util.Log.d("SettlementSync", "Pushing ${currentBalances.size} balances to server group: $serverGroupId")
                    remoteRepository.syncGroupBalances(serverGroupId, currentBalances)
                }
            } catch (e: Exception) {
                android.util.Log.e("SettlementSync", "FAILED in syncGroupStatsToServer: ${e.message}", e)
            }
        }
    }

    fun syncSettlementPlan(settlements: List<com.bankpoker.app.ui.screens.Settlement>) {
        fetchServerSettlement()
    }

    private val _isConverting = MutableStateFlow(false)
    val isConverting: StateFlow<Boolean> = _isConverting.asStateFlow()

    fun convertGroupToOnline(
        onSuccess: (inviteCode: String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (remoteRepository == null) {
            onError("Authentication error: please log in to convert groups to online.")
            return
        }

        viewModelScope.launch {
            val currentGroup = _group.value ?: repository.getGroupById(groupId)
            if (currentGroup == null) {
                onError("Group not found")
                return@launch
            }
            if (currentGroup.mode == "ONLINE") {
                onError("Group is already online.")
                return@launch
            }

            _isConverting.value = true
            try {
                val bundle = repository.getGroupExportBundle(groupId)

                val groupObj = com.google.gson.JsonObject().apply {
                    addProperty("id", bundle.group.id)
                    addProperty("name", bundle.group.name)
                    addProperty("createdAt", bundle.group.createdAt)
                }

                val tablesArr = com.google.gson.JsonArray()
                bundle.tables.forEach { t ->
                    val obj = com.google.gson.JsonObject().apply {
                        addProperty("id", t.id)
                        addProperty("groupId", t.groupId ?: groupId)
                        addProperty("name", t.name)
                        if (t.chipValue != null) addProperty("chipValue", t.chipValue)
                        addProperty("status", t.status)
                        addProperty("createdAt", t.createdAt)
                        if (t.closedAt != null) addProperty("closedAt", t.closedAt)
                        addProperty("hasEntryFee", t.hasEntryFee)
                        if (t.entryFee != null) addProperty("entryFee", t.entryFee)
                    }
                    tablesArr.add(obj)
                }

                val playersArr = com.google.gson.JsonArray()
                bundle.players.forEach { p ->
                    val obj = com.google.gson.JsonObject().apply {
                        addProperty("id", p.id)
                        addProperty("tableId", p.tableId)
                        addProperty("name", p.name)
                        addProperty("status", p.status)
                        addProperty("entryFeePaid", p.entryFeePaid)
                        addProperty("createdAt", p.createdAt)
                    }
                    playersArr.add(obj)
                }

                val buyInsArr = com.google.gson.JsonArray()
                bundle.buyIns.forEach { b ->
                    val obj = com.google.gson.JsonObject().apply {
                        addProperty("id", b.id)
                        addProperty("tableId", b.tableId)
                        addProperty("playerId", b.playerId)
                        addProperty("amount", b.amount)
                        addProperty("createdAt", b.createdAt)
                    }
                    buyInsArr.add(obj)
                }

                val exitsArr = com.google.gson.JsonArray()
                bundle.exits.forEach { e ->
                    val obj = com.google.gson.JsonObject().apply {
                        addProperty("id", e.id)
                        addProperty("tableId", e.tableId)
                        addProperty("playerId", e.playerId)
                        addProperty("amount", e.amount)
                        addProperty("createdAt", e.createdAt)
                    }
                    exitsArr.add(obj)
                }

                val paymentsArr = com.google.gson.JsonArray()
                bundle.payments.forEach { pm ->
                    val obj = com.google.gson.JsonObject().apply {
                        addProperty("id", pm.id)
                        addProperty("groupId", pm.groupId)
                        addProperty("fromPlayer", pm.fromPlayer)
                        addProperty("toPlayer", pm.toPlayer)
                        addProperty("amount", pm.amount)
                        addProperty("createdAt", pm.createdAt)
                    }
                    paymentsArr.add(obj)
                }

                val settlementsArr = com.google.gson.JsonArray()
                bundle.settlements.forEach { s ->
                    val obj = com.google.gson.JsonObject().apply {
                        addProperty("id", s.id)
                        addProperty("groupId", s.groupId)
                        addProperty("tableId", s.tableId)
                        addProperty("tableName", s.tableName)
                        addProperty("payerName", s.payerName)
                        addProperty("receiverName", s.receiverName)
                        addProperty("amount", s.amount)
                        addProperty("initialAmount", s.initialAmount)
                        addProperty("paid", s.paid)
                        addProperty("timestamp", s.timestamp)
                    }
                    settlementsArr.add(obj)
                }

                val entryFeesArr = com.google.gson.JsonArray()
                bundle.entryFees.forEach { ef ->
                    val obj = com.google.gson.JsonObject().apply {
                        addProperty("id", ef.id)
                        addProperty("groupId", ef.groupId)
                        addProperty("tableId", ef.tableId)
                        addProperty("tableName", ef.tableName)
                        if (!ef.userId.isNullOrBlank()) addProperty("userId", ef.userId)
                        addProperty("playerName", ef.playerName)
                        addProperty("amount", ef.amount)
                        addProperty("paid", ef.paid)
                        addProperty("timestamp", ef.timestamp)
                    }
                    entryFeesArr.add(obj)
                }

                val root = com.google.gson.JsonObject().apply {
                    add("group", groupObj)
                    add("tables", tablesArr)
                    add("players", playersArr)
                    add("buyIns", buyInsArr)
                    add("exits", exitsArr)
                    add("payments", paymentsArr)
                    add("settlements", settlementsArr)
                    add("entryFees", entryFeesArr)
                }

                val result = remoteRepository.importGroup(root)
                if (result.isSuccess) {
                    val resp = result.getOrNull()!!
                    repository.updateGroupAfterOnlineConversion(
                        groupId = groupId,
                        serverId = resp.groupId,
                        inviteCode = resp.inviteCode
                    )
                    _group.value = _group.value?.copy(
                        mode = "ONLINE",
                        serverId = resp.groupId,
                        inviteCode = resp.inviteCode
                    )
                    // Fire-and-forget sync invite code to guarantee server matches local
                    syncInviteCodeToServer(resp.inviteCode)
                    onSuccess(resp.inviteCode)
                } else {
                    val err = result.exceptionOrNull()?.message ?: "Conversion failed. Data remains local."
                    onError(err)
                }
            } catch (e: Exception) {
                onError(e.message ?: "Failed to convert group to online. Data remains local.")
            } finally {
                _isConverting.value = false
            }
        }
    }

    fun syncInviteCodeToServer(inviteCode: String) {
        if (remoteRepository == null || inviteCode.isBlank()) return
        val currentGroup = _group.value
        val serverGroupId = currentGroup?.serverId ?: currentGroup?.id ?: groupId
        viewModelScope.launch {
            try {
                remoteRepository.syncInviteCode(serverGroupId, inviteCode)
            } catch (e: Exception) {
                android.util.Log.e("GroupDetailViewModel", "Error syncing invite code to server", e)
            }
        }
    }
}

class GroupDetailViewModelFactory(
    private val repository: PokerRepository,
    private val groupId: String,
    private val remoteRepository: RemoteRepository? = null,
    private val socketManager: com.bankpoker.app.data.remote.SocketManager? = null
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(GroupDetailViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return GroupDetailViewModel(repository, groupId, remoteRepository, socketManager) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
