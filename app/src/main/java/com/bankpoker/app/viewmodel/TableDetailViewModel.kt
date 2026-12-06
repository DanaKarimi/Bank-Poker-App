package com.bankpoker.app.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bankpoker.app.data.local.entity.BuyIn
import com.bankpoker.app.data.local.entity.ExitRecord
import com.bankpoker.app.data.local.entity.Player
import com.bankpoker.app.data.local.entity.PokerTable
import com.bankpoker.app.repository.PokerRepository
import com.bankpoker.app.repository.RemoteRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID

class TableDetailViewModel(
    private val repository: PokerRepository,
    private val tableId: String,
    private val onRefreshCounts: (() -> Unit)? = null,
    private val remoteRepository: RemoteRepository? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(TableDetailUiState())
    val uiState: StateFlow<TableDetailUiState> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private var debouncedRefreshJob: Job? = null
    private var inFlightRefreshJob: Job? = null

    /**
     * Coalesce rapid Socket.IO / action refreshes into at most 1 network sync per 500ms.
     */
    fun scheduleRefreshFromServer(delayMs: Long = 500L) {
        if (remoteRepository == null) return
        debouncedRefreshJob?.cancel()
        debouncedRefreshJob = viewModelScope.launch {
            if (delayMs > 0L) delay(delayMs)
            refreshTableFromServer()
        }
    }

    val players: Flow<List<Player>> = repository.getPlayersByTableId(tableId).map { list ->
        list.distinctBy { it.id }
    }
    val buyIns: Flow<List<BuyIn>> = repository.getBuyInsByTableId(tableId)
    val exitRecords: Flow<List<ExitRecord>> = repository.getExitRecordsByTableId(tableId)
    val savedPlayerNames: Flow<List<String>> = MutableStateFlow<List<String>>(emptyList()).also { flow ->
        viewModelScope.launch {
            val names = repository.getAllSavedPlayerNames()
            flow.value = names
        }
    }

    init {
        loadTableData()
        viewModelScope.launch {
            if (isTableOnline()) {
                Log.d("TableDetail", "ONLINE mode detected: Auto-refreshing table from server on init.")
                refreshTableFromServer()
            } else {
                Log.d("TableDetail", "Using local only for OFFLINE group on init: zero server interaction.")
            }
        }
        viewModelScope.launch {
            com.bankpoker.app.data.sync.NetworkMonitor.syncCompleted.collect {
                if (isTableOnline()) {
                    scheduleRefreshFromServer(delayMs = 250L)
                }
            }
        }
    }

    /**
     * Check whether this table belongs to an ONLINE group or is an online quick table with an active remote connection.
     * Only explicit OFFLINE groups return false.
     */
    suspend fun isTableOnline(): Boolean {
        if (remoteRepository == null) return false
        val table = _uiState.value.table ?: repository.getTableById(tableId)
        val groupId = table?.groupId
        if (groupId.isNullOrBlank()) {
            Log.d("TableDetail", "isTableOnline: table $tableId has no groupId -> ONLINE quick table")
            return true
        }
        val group = repository.getGroupById(groupId)
        val isOnline = group?.mode?.equals("OFFLINE", ignoreCase = true) != true
        Log.d("TableDetail", "isTableOnline check: tableId=$tableId, groupId=$groupId, mode=${group?.mode}, result=$isOnline")
        return isOnline
    }

    fun loadTableData() {
        viewModelScope.launch {
            var table = repository.getTableById(tableId)
            var isHostOrAdmin = true
            var myBuyIns = 0L
            var myExits = 0L
            var myNet = 0L

            val currentUser = remoteRepository?.tokenManager?.getUser()
            val currentUserId = currentUser?.id
            val currentUsername = currentUser?.displayName ?: currentUser?.username
            val currentUserAvatarId = currentUser?.avatarId ?: "avatar_1"

            if (remoteRepository != null && isTableOnline()) {
                try {
                    val tableRes = remoteRepository.getTableDetail(tableId)
                    if (tableRes.isSuccess) {
                        val dto = tableRes.getOrNull()
                        if (dto != null) {
                            if (table == null) {
                                table = repository.createTable(
                                    name = dto.name,
                                    chipValue = dto.chipValue,
                                    groupId = dto.groupId,
                                    hasEntryFee = dto.hasEntryFee,
                                    entryFee = dto.entryFee,
                                    customId = dto.id
                                )
                            }
                            if (currentUser?.role.equals("SUPER_ADMIN", ignoreCase = true)) {
                                isHostOrAdmin = true
                            } else if (dto.isHostOrAdmin != null) {
                                isHostOrAdmin = dto.isHostOrAdmin == true
                            } else if (dto.canManage != null) {
                                isHostOrAdmin = dto.canManage == true
                            } else if (!currentUserId.isNullOrBlank() && dto.creatorUserId == currentUserId) {
                                isHostOrAdmin = true
                            } else {
                                isHostOrAdmin = false
                            }

                            if (dto.myStats != null) {
                                myBuyIns = dto.myStats.totalBuyIns
                                myExits = dto.myStats.totalExits
                                myNet = dto.myStats.netBalance
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w("TableDetail", "Failed to fetch table details: ${e.message}")
                }
            }

            // Fallback computation for personal stats if not returned directly by server
            if (myBuyIns == 0L && myExits == 0L && !currentUsername.isNullOrBlank()) {
                val matchingPlayer = repository.getPlayersForTableOnce(tableId).firstOrNull {
                    it.name.equals(currentUsername, ignoreCase = true) || (!currentUserId.isNullOrBlank() && it.id == currentUserId)
                }
                if (matchingPlayer != null) {
                    myBuyIns = repository.getTotalBuyInsForPlayer(matchingPlayer.id)
                    myExits = repository.getTotalExitsForPlayer(matchingPlayer.id)
                    myNet = myExits - myBuyIns
                }
            }

            val group = table?.groupId?.let { repository.getGroupById(it) }
            val isOnline = (group == null || group.mode?.equals("OFFLINE", ignoreCase = true) != true) && remoteRepository != null
            val totalBuyIns = repository.getTotalBuyInsForTable(tableId)
            val totalExits = repository.getTotalExitsForTable(tableId)
            _uiState.value = _uiState.value.copy(
                table = table,
                isOnline = isOnline,
                totalBuyIns = totalBuyIns,
                totalExits = totalExits,
                remainingBalance = totalBuyIns - totalExits,
                isHostOrAdmin = isHostOrAdmin,
                currentUserId = currentUserId,
                currentUsername = currentUsername,
                currentUserAvatarId = currentUserAvatarId,
                myTotalBuyIns = myBuyIns,
                myTotalExits = myExits,
                myNetBalance = myNet
            )
        }
    }

    /**
     * Refresh and sync table players, buy-ins, and exits from server into local Room database.
     * Skips completely if table is in an OFFLINE group.
     */
    fun refreshTableFromServer(onComplete: ((Boolean, String?) -> Unit)? = null) {
        if (remoteRepository == null) {
            Log.d("TableDetail", "Using local only for OFFLINE group (remoteRepository is null)")
            onComplete?.invoke(true, null)
            return
        }
        if (inFlightRefreshJob?.isActive == true) {
            onComplete?.invoke(true, null)
            return
        }
        inFlightRefreshJob = viewModelScope.launch {
            if (!isTableOnline()) {
                Log.d("TableDetail", "Using local only for OFFLINE group: table $tableId is OFFLINE. Skipping server sync.")
                onComplete?.invoke(true, null)
                return@launch
            }

            // Refresh barrier: never overwrite local Room state while unsynced outbox operations exist
            if (repository.getPendingOutboxCount() > 0) {
                Log.d("TableDetail", "Refresh barrier: skipping server pull while outbox has pending ops")
                loadTableData()
                onComplete?.invoke(true, null)
                return@launch
            }

            _isRefreshing.value = true
            try {
                Log.d("TableDetail", "Refreshing table data from server for ONLINE table: $tableId")

                // 1. Fetch and sync Players
                val playersResult = remoteRepository.getTablePlayers(tableId)
                if (playersResult.isSuccess) {
                    val remotePlayers = playersResult.getOrNull() ?: emptyList()
                    Log.d("TableDetail", "Fetched ${remotePlayers.size} players from server")

                    val roomPlayers = remotePlayers.map { dto ->
                        val player = Player(
                            id = dto.id,
                            tableId = tableId,
                            name = dto.name,
                            status = if (dto.status.equals("EXITED", ignoreCase = true)) "EXITED" else "PLAYING",
                            createdAt = if (dto.resolvedCreatedAt > 0) dto.resolvedCreatedAt else System.currentTimeMillis(),
                            entryFeePaid = dto.entryFeePaid || dto.entryFeePaidInt > 0
                        )
                        Log.d("Room", "Inserted player: ${player.name} (id: ${player.id})")
                        player
                    }
                    if (roomPlayers.isNotEmpty()) {
                        val localPlayers = repository.getPlayersForTableOnce(tableId)
                        val serverIds = roomPlayers.map { it.id }.toSet()
                        val serverNames = roomPlayers.map { it.name.trim().lowercase() }.toSet()
                        localPlayers.forEach { localP ->
                            if (!serverIds.contains(localP.id) && serverNames.contains(localP.name.trim().lowercase())) {
                                Log.d("TableDetail", "Removing duplicate local player ${localP.name} (${localP.id}) in favor of server player")
                                repository.deletePlayer(localP.id)
                            }
                        }
                        repository.insertOrUpdatePlayers(roomPlayers.distinctBy { it.id })
                    }
                } else {
                    Log.w("TableDetail", "Failed to fetch players: ${playersResult.exceptionOrNull()?.message}")
                }

                // 1.5 Flush pending transaction edits before pulling, or preserve them
                val pendingEdits = repository.getPendingOutbox().filter {
                    it.operationType == "EDIT_EXIT" || it.operationType == "EDIT_BUY_IN"
                }
                for (op in pendingEdits) {
                    try {
                        val payload = org.json.JSONObject(op.payloadJson)
                        val tId = payload.optString("tableId", tableId)
                        val amt = payload.optLong("amount", 0L)
                        val nt = if (payload.has("note") && !payload.isNull("note")) payload.optString("note") else null
                        val res = if (op.operationType == "EDIT_EXIT") {
                            remoteRepository.updateExit(tId, op.targetId, amt, nt)
                        } else {
                            remoteRepository.updateBuyIn(tId, op.targetId, amt, nt)
                        }
                        if (res.isSuccess) {
                            repository.removeOutboxOperation(op.id)
                        } else {
                            val errMsg = res.exceptionOrNull()?.message ?: ""
                            val lower = errMsg.lowercase()
                            val isPermanent = lower.contains("400") || lower.contains("403") || lower.contains("404") ||
                                lower.contains("closed") || lower.contains("forbidden") ||
                                lower.contains("not found") || lower.contains("permission denied")
                            val nextAttempts = op.attempts + 1
                            if (isPermanent || nextAttempts >= 5) {
                                Log.w("TableDetail", "Marking outbox op ${op.id} FAILED (permanent=$isPermanent, attempts=$nextAttempts): $errMsg")
                                repository.updateOutboxOperation(
                                    op.copy(attempts = nextAttempts, status = "FAILED", lastError = errMsg.ifBlank { "Permanent rejection" })
                                )
                            } else {
                                repository.updateOutboxOperation(
                                    op.copy(attempts = nextAttempts, lastError = errMsg)
                                )
                            }
                        }
                    } catch (e: Exception) {
                        Log.w("TableDetail", "Failed to flush pending edit op ${op.id} during refresh: ${e.message}")
                    }
                }

                val stillPendingExitEdits = repository.getPendingOutbox().filter { it.operationType == "EDIT_EXIT" }.map { it.targetId }.toSet()
                val stillPendingBuyInEdits = repository.getPendingOutbox().filter { it.operationType == "EDIT_BUY_IN" }.map { it.targetId }.toSet()

                // 2. Fetch and sync Activity (all Buy-Ins & Exits)
                val activityResult = remoteRepository.getTableActivity(tableId)
                if (activityResult.isSuccess) {
                    val activity = activityResult.getOrNull()
                    val remoteBuyIns = activity?.buyIns ?: emptyList()
                    val remoteExits = activity?.exits ?: emptyList()

                    Log.d("TableDetail", "Fetched ${remoteBuyIns.size} buy-ins and ${remoteExits.size} exits from server")

                    val roomBuyIns = remoteBuyIns
                        .filter { !stillPendingBuyInEdits.contains(it.id) }
                        .map { dto ->
                            BuyIn(
                                id = dto.id,
                                tableId = tableId,
                                playerId = dto.resolvedPlayerId,
                                amount = dto.amount,
                                note = dto.note ?: "Online Buy-In",
                                createdAt = if (dto.resolvedCreatedAt > 0) dto.resolvedCreatedAt else System.currentTimeMillis()
                            )
                        }
                    if (roomBuyIns.isNotEmpty()) {
                        repository.insertOrUpdateBuyIns(roomBuyIns)
                    }

                    val roomExits = remoteExits
                        .filter { !stillPendingExitEdits.contains(it.id) }
                        .map { dto ->
                            ExitRecord(
                                id = dto.id,
                                tableId = tableId,
                                playerId = dto.resolvedPlayerId,
                                amount = dto.amount,
                                note = dto.note ?: "Online Exit",
                                createdAt = if (dto.resolvedCreatedAt > 0) dto.resolvedCreatedAt else System.currentTimeMillis()
                            )
                        }
                    if (roomExits.isNotEmpty()) {
                        repository.insertOrUpdateExitRecords(roomExits)
                    }
                } else {
                    // Fallback to individual endpoints
                    val buyInsResult = remoteRepository.getTableBuyIns(tableId)
                    if (buyInsResult.isSuccess) {
                        val remoteBuyIns = buyInsResult.getOrNull() ?: emptyList()
                        val roomBuyIns = remoteBuyIns
                            .filter { !stillPendingBuyInEdits.contains(it.id) }
                            .map { dto ->
                                BuyIn(
                                    id = dto.id,
                                    tableId = tableId,
                                    playerId = dto.resolvedPlayerId,
                                    amount = dto.amount,
                                    note = dto.note ?: "Online Buy-In",
                                    createdAt = if (dto.resolvedCreatedAt > 0) dto.resolvedCreatedAt else System.currentTimeMillis()
                                )
                            }
                        if (roomBuyIns.isNotEmpty()) {
                            repository.insertOrUpdateBuyIns(roomBuyIns)
                        }
                    }

                    val exitsResult = remoteRepository.getTableExits(tableId)
                    if (exitsResult.isSuccess) {
                        val remoteExits = exitsResult.getOrNull() ?: emptyList()
                        val roomExits = remoteExits
                            .filter { !stillPendingExitEdits.contains(it.id) }
                            .map { dto ->
                                ExitRecord(
                                    id = dto.id,
                                    tableId = tableId,
                                    playerId = dto.resolvedPlayerId,
                                    amount = dto.amount,
                                    note = dto.note ?: "Online Exit",
                                    createdAt = if (dto.resolvedCreatedAt > 0) dto.resolvedCreatedAt else System.currentTimeMillis()
                                )
                            }
                        if (roomExits.isNotEmpty()) {
                            repository.insertOrUpdateExitRecords(roomExits)
                        }
                    }
                }

                loadTableData()
                onRefreshCounts?.invoke()
                onComplete?.invoke(true, null)
            } catch (e: Exception) {
                Log.e("TableDetail", "Error refreshing table from server", e)
                onComplete?.invoke(false, e.message)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    private val _groupMembers = MutableStateFlow<List<com.bankpoker.app.data.remote.dto.GroupMemberDto>>(emptyList())
    val groupMembers: StateFlow<List<com.bankpoker.app.data.remote.dto.GroupMemberDto>> = _groupMembers.asStateFlow()

    fun fetchGroupMembers() {
        val gId = uiState.value.table?.groupId
        if (gId.isNullOrBlank()) return
        viewModelScope.launch {
            // Load cached group members from Room first for instant offline availability
            val cached = repository.getCachedGroupMembers(gId)
            if (cached.isNotEmpty()) {
                _groupMembers.value = cached.map { c ->
                    com.bankpoker.app.data.remote.dto.GroupMemberDto(
                        userId = c.userId,
                        username = c.username,
                        displayName = c.displayName,
                        avatarId = c.avatarId,
                        role = c.role
                    )
                }
            }
            if (remoteRepository == null) return@launch
            val res = remoteRepository.getGroupMembers(gId)
            if (res.isSuccess) {
                val fresh = res.getOrNull() ?: emptyList()
                _groupMembers.value = fresh
                repository.cacheGroupMembers(
                    gId,
                    fresh.map { m ->
                        com.bankpoker.app.data.local.entity.CachedGroupMember(
                            groupId = gId,
                            userId = m.userId,
                            username = m.username,
                            displayName = m.displayName,
                            avatarId = m.avatarId,
                            role = m.role
                        )
                    }
                )
            }
        }
    }

    fun addPlayer(name: String, userId: String? = null, onResult: ((Boolean, String?) -> Unit)? = null) {
        viewModelScope.launch {
            val cleanName = if (userId.isNullOrBlank()) name.trim().uppercase() else name.trim()
            Log.d("TableDetail", "Adding player to table $tableId: $cleanName (userId=$userId)")
            val localPlayer = repository.addPlayer(tableId, cleanName)
            onRefreshCounts?.invoke()

            if (isTableOnline()) {
                val resolvedTableId = repository.resolveServerId(tableId)
                val remoteResult = remoteRepository?.addTablePlayer(resolvedTableId, cleanName, userId)
                if (remoteResult != null && remoteResult.isSuccess) {
                    val serverPlayerObj = remoteResult.getOrNull()?.getAsJsonObject("player")
                    val serverPlayerId = serverPlayerObj?.get("id")?.asString
                    if (serverPlayerId != null) {
                        repository.saveSyncIdMapping(localPlayer.id, serverPlayerId, "PLAYER")
                        val localDuplicates = repository.getPlayersForTableOnce(tableId).filter {
                            it.name.equals(cleanName, ignoreCase = true)
                        }
                        localDuplicates.filter { it.id != serverPlayerId }.forEach {
                            repository.deletePlayer(it.id)
                        }
                        repository.insertOrUpdatePlayers(listOf(
                            Player(
                                id = serverPlayerId,
                                tableId = tableId,
                                name = cleanName,
                                status = "PLAYING",
                                createdAt = System.currentTimeMillis()
                            )
                        ))
                    }
                    onResult?.invoke(true, null)
                } else {
                    val errorMsg = remoteResult?.exceptionOrNull()?.message
                    Log.w("TableDetail", "Server addTablePlayer offline/failed: $errorMsg — queuing ADD_PLAYER in outbox")
                    val payload = org.json.JSONObject().apply {
                        put("tableId", tableId)
                        put("name", cleanName)
                        if (!userId.isNullOrBlank()) put("userId", userId)
                    }
                    repository.enqueueOutbox("ADD_PLAYER", localPlayer.id, payload.toString())
                    onResult?.invoke(true, null)
                }
            } else {
                onResult?.invoke(true, null)
            }
        }
    }

    /**
     * Add Buy-In (with optional playerName auto-seat support)
     */
    fun addBuyIn(
        playerId: String? = null,
        amount: Long,
        note: String? = null,
        playerName: String? = null,
        onResult: ((Boolean, String?) -> Unit)? = null
    ) {
        viewModelScope.launch {
            var targetPlayerId = playerId
            var targetName = playerName?.trim()
            if (targetPlayerId != null && targetName == null) {
                val player = repository.getPlayerById(targetPlayerId)
                targetName = player?.name
            }

            if (isTableOnline()) {
                Log.d("TableDetail", "ONLINE mode: performing direct online buy-in for player: $targetPlayerId / $targetName, amount: $amount")
                val remoteResult = remoteRepository?.directBuyIn(
                    tableId = tableId,
                    playerId = targetPlayerId,
                    username = targetName,
                    name = targetName,
                    amount = amount,
                    note = note
                )

                if (remoteResult != null && remoteResult.isSuccess) {
                    val directRes = remoteResult.getOrNull()
                    val buyInId = directRes?.buyInId ?: UUID.randomUUID().toString()
                    val effectivePlayerId = directRes?.playerId ?: targetPlayerId ?: UUID.randomUUID().toString()
                    val effectivePlayerName = directRes?.playerName ?: targetName ?: "Player"

                    // Ensure player exists in Room with status PLAYING
                    var existingPlayer = repository.getPlayerById(effectivePlayerId)
                    if (existingPlayer == null && targetName != null) {
                        existingPlayer = repository.getPlayersForTableOnce(tableId).find {
                            it.name.equals(targetName, ignoreCase = true)
                        }
                    }
                    val finalPlayerId = if (existingPlayer == null) {
                        val newP = Player(
                            id = effectivePlayerId,
                            tableId = tableId,
                            name = effectivePlayerName,
                            status = "PLAYING",
                            createdAt = System.currentTimeMillis()
                        )
                        repository.insertOrUpdatePlayers(listOf(newP))
                        effectivePlayerId
                    } else {
                        if (existingPlayer.status != "PLAYING") {
                            repository.updatePlayerStatus(existingPlayer.id, "PLAYING")
                        }
                        existingPlayer.id
                    }

                    val buyIn = BuyIn(
                        id = buyInId,
                        tableId = tableId,
                        playerId = finalPlayerId,
                        amount = amount,
                        note = note ?: "Direct Buy-In",
                        createdAt = System.currentTimeMillis()
                    )
                    repository.insertOrUpdateBuyIns(listOf(buyIn))
                    loadTableData()
                    onRefreshCounts?.invoke()
                    onResult?.invoke(true, null)
                } else {
                    val error = remoteResult?.exceptionOrNull()?.message ?: "Direct buy-in failed"
                    if (com.bankpoker.app.data.sync.SyncOutboxManager.isPermanentClientError(error)) {
                        Log.e("TableDetail", "Direct online buy-in rejected: $error")
                        onResult?.invoke(false, error)
                    } else {
                        Log.w("TableDetail", "Offline buy-in fallback: saving locally & enqueueing BUY_IN ($error)")
                        val pId = targetPlayerId ?: run {
                            val p = repository.addPlayer(tableId, targetName ?: "Player")
                            p.id
                        }
                        repository.updatePlayerStatus(pId, "PLAYING")
                        val localBuyInId = UUID.randomUUID().toString()
                        val buyIn = BuyIn(
                            id = localBuyInId,
                            tableId = tableId,
                            playerId = pId,
                            amount = amount,
                            note = note ?: "Offline Buy-In",
                            createdAt = System.currentTimeMillis()
                        )
                        repository.insertOrUpdateBuyIns(listOf(buyIn))
                        val payload = org.json.JSONObject().apply {
                            put("tableId", tableId)
                            put("playerId", pId)
                            if (!targetName.isNullOrBlank()) put("playerName", targetName)
                            put("amount", amount)
                            if (!note.isNullOrBlank()) put("note", note)
                        }
                        repository.enqueueOutbox("BUY_IN", localBuyInId, payload.toString())
                        loadTableData()
                        onRefreshCounts?.invoke()
                        onResult?.invoke(true, null)
                    }
                }
            } else {
                Log.d("TableDetail", "Using local addBuyIn for player: $targetPlayerId / $targetName, amount: $amount")
                try {
                    val pId = targetPlayerId ?: run {
                        val p = repository.addPlayer(tableId, targetName ?: "Player")
                        p.id
                    }
                    repository.addBuyIn(tableId, pId, amount, note)
                    loadTableData()
                    onRefreshCounts?.invoke()
                    onResult?.invoke(true, null)
                } catch (e: Exception) {
                    Log.e("TableDetail", "Local addBuyIn failed", e)
                    onResult?.invoke(false, e.message)
                }
            }
        }
    }

    /**
     * Add Exit (with optional playerName auto-seat support)
     */
    fun addExitRecord(
        playerId: String? = null,
        amount: Long,
        note: String? = null,
        playerName: String? = null,
        onResult: ((Boolean, String?) -> Unit)? = null
    ) {
        viewModelScope.launch {
            var targetPlayerId = playerId
            var targetName = playerName?.trim()
            if (targetPlayerId != null && targetName == null) {
                val player = repository.getPlayerById(targetPlayerId)
                targetName = player?.name
            }

            if (isTableOnline()) {
                Log.d("TableDetail", "ONLINE mode: performing direct online exit for player: $targetPlayerId / $targetName, amount: $amount")
                val remoteResult = remoteRepository?.directExit(
                    tableId = tableId,
                    playerId = targetPlayerId,
                    username = targetName,
                    name = targetName,
                    amount = amount,
                    note = note
                )

                if (remoteResult != null && remoteResult.isSuccess) {
                    val directRes = remoteResult.getOrNull()
                    val exitId = directRes?.exitId ?: UUID.randomUUID().toString()
                    val effectivePlayerId = directRes?.playerId ?: targetPlayerId ?: UUID.randomUUID().toString()
                    val effectivePlayerName = directRes?.playerName ?: targetName ?: "Player"

                    // Ensure player exists in Room with status EXITED
                    var existingPlayer = repository.getPlayerById(effectivePlayerId)
                    if (existingPlayer == null && targetName != null) {
                        existingPlayer = repository.getPlayersForTableOnce(tableId).find {
                            it.name.equals(targetName, ignoreCase = true)
                        }
                    }
                    val finalPlayerId = if (existingPlayer == null) {
                        val newP = Player(
                            id = effectivePlayerId,
                            tableId = tableId,
                            name = effectivePlayerName,
                            status = "EXITED",
                            createdAt = System.currentTimeMillis()
                        )
                        repository.insertOrUpdatePlayers(listOf(newP))
                        effectivePlayerId
                    } else {
                        repository.updatePlayerStatus(existingPlayer.id, "EXITED")
                        existingPlayer.id
                    }

                    val exitRecord = ExitRecord(
                        id = exitId,
                        tableId = tableId,
                        playerId = finalPlayerId,
                        amount = amount,
                        note = note ?: "Direct Exit",
                        createdAt = System.currentTimeMillis()
                    )
                    repository.insertOrUpdateExitRecords(listOf(exitRecord))
                    repository.updatePlayerStatus(finalPlayerId, "EXITED")
                    loadTableData()
                    onRefreshCounts?.invoke()
                    onResult?.invoke(true, null)
                } else {
                    val error = remoteResult?.exceptionOrNull()?.message ?: "Direct exit failed"
                    if (com.bankpoker.app.data.sync.SyncOutboxManager.isPermanentClientError(error)) {
                        Log.e("TableDetail", "Direct online exit rejected: $error")
                        onResult?.invoke(false, error)
                    } else {
                        Log.w("TableDetail", "Offline exit fallback: saving locally & enqueueing EXIT ($error)")
                        val pId = targetPlayerId ?: run {
                            val p = repository.addPlayer(tableId, targetName ?: "Player")
                            p.id
                        }
                        val localExitId = UUID.randomUUID().toString()
                        val exitRecord = ExitRecord(
                            id = localExitId,
                            tableId = tableId,
                            playerId = pId,
                            amount = amount,
                            note = note ?: "Offline Exit",
                            createdAt = System.currentTimeMillis()
                        )
                        repository.insertOrUpdateExitRecords(listOf(exitRecord))
                        repository.updatePlayerStatus(pId, "EXITED")
                        val payload = org.json.JSONObject().apply {
                            put("tableId", tableId)
                            put("playerId", pId)
                            if (!targetName.isNullOrBlank()) put("playerName", targetName)
                            put("amount", amount)
                            if (!note.isNullOrBlank()) put("note", note)
                        }
                        repository.enqueueOutbox("EXIT", localExitId, payload.toString())
                        loadTableData()
                        onRefreshCounts?.invoke()
                        onResult?.invoke(true, null)
                    }
                }
            } else {
                Log.d("TableDetail", "Using local addExitRecord for player: $targetPlayerId / $targetName, amount: $amount")
                try {
                    val pId = targetPlayerId ?: run {
                        val p = repository.addPlayer(tableId, targetName ?: "Player")
                        p.id
                    }
                    repository.addExitRecord(tableId, pId, amount, note)
                    repository.updatePlayerStatus(pId, "EXITED")
                    loadTableData()
                    onRefreshCounts?.invoke()
                    onResult?.invoke(true, null)
                } catch (e: Exception) {
                    Log.e("TableDetail", "Local addExitRecord failed", e)
                    onResult?.invoke(false, e.message)
                }
            }
        }
    }

    /**
     * Close Table (OFFLINE = local Room only, ONLINE = API first then local Room)
     */
    fun closeTable(onResult: ((Boolean, String?) -> Unit)? = null) {
        viewModelScope.launch {
            // Clean up any duplicate players in Room before applying close calculations
            val playersBeforeClose = repository.getPlayersForTableOnce(tableId)
            val uniquePlayers = playersBeforeClose.distinctBy { it.name.trim().lowercase() }
            if (playersBeforeClose.size > uniquePlayers.size) {
                Log.w("TableDetail", "Duplicate players found before close: ${playersBeforeClose.size} -> ${uniquePlayers.size}. Cleaning up.")
                val keepIds = uniquePlayers.map { it.id }.toSet()
                playersBeforeClose.filterNot { keepIds.contains(it.id) }.forEach { dup ->
                    repository.deletePlayer(dup.id)
                }
            }

            if (isTableOnline()) {
                Log.d("TableDetail", "ONLINE mode: closing table on server: $tableId")
                val result = remoteRepository?.closeTable(tableId)
                if (result != null && result.isSuccess) {
                    Log.d("TableDetail", "Server close success. Updating local Room table.")
                    repository.closeTableAndApplyToGroup(tableId)

                    // Post-close assertion: player list has exactly N unique players
                    val playersAfterClose = repository.getPlayersForTableOnce(tableId)
                    val distinctById = playersAfterClose.distinctBy { it.id }
                    assert(playersAfterClose.size == distinctById.size) {
                        "Duplicate players detected after table close! Total: ${playersAfterClose.size}, Unique: ${distinctById.size}"
                    }
                    Log.d("TableDetail", "Table close assertion passed: exactly ${distinctById.size} unique players present.")

                    loadTableData()
                    onRefreshCounts?.invoke()
                    val table = repository.getTableById(tableId)
                    val gId = table?.groupId
                    if (gId != null && remoteRepository != null) {
                        try {
                            val group = repository.getGroupById(gId)
                            val serverGroupId = group?.serverId ?: group?.id ?: gId
                            if (group?.mode == "ONLINE") {
                                android.util.Log.d("SettlementSync", "closeTable requesting server settlement plan for: $serverGroupId")
                                remoteRepository.regenerateSettlementPlan(serverGroupId)
                            }
                        } catch (e: Exception) {
                            Log.e("TableDetail", "Failed to sync settlement after closeTable", e)
                        }
                    }
                    onResult?.invoke(true, null)
                } else {
                    val error = result?.exceptionOrNull()?.message ?: "Failed to close table on server"
                    if (com.bankpoker.app.data.sync.SyncOutboxManager.isPermanentClientError(error)) {
                        Log.e("TableDetail", "Server close rejected: $error")
                        onResult?.invoke(false, error)
                    } else {
                        Log.w("TableDetail", "Offline closeTable fallback: closing locally & enqueueing CLOSE_TABLE ($error)")
                        repository.closeTableAndApplyToGroup(tableId)
                        repository.enqueueOutbox("CLOSE_TABLE", tableId, "{}")
                        loadTableData()
                        onRefreshCounts?.invoke()
                        onResult?.invoke(true, null)
                    }
                }
            } else {
                Log.d("TableDetail", "Using local only for OFFLINE group: closing table locally: $tableId")
                try {
                    repository.closeTableAndApplyToGroup(tableId)

                    // Post-close assertion: player list has exactly N unique players
                    val playersAfterClose = repository.getPlayersForTableOnce(tableId)
                    val distinctById = playersAfterClose.distinctBy { it.id }
                    assert(playersAfterClose.size == distinctById.size) {
                        "Duplicate players detected after table close! Total: ${playersAfterClose.size}, Unique: ${distinctById.size}"
                    }
                    Log.d("TableDetail", "Table close assertion passed: exactly ${distinctById.size} unique players present.")

                    loadTableData()
                    onRefreshCounts?.invoke()
                    onResult?.invoke(true, null)
                } catch (e: Exception) {
                    Log.e("TableDetail", "Local closeTable failed", e)
                    onResult?.invoke(false, e.message)
                }
            }
        }
    }

    suspend fun getPlayerTotalBuyIns(playerId: String): Long {
        return repository.getTotalBuyInsForPlayer(playerId)
    }

    suspend fun getPlayerTotalExits(playerId: String): Long {
        return repository.getTotalExitsForPlayer(playerId)
    }

    suspend fun getPlayingPlayersCount(): Int {
        return repository.getPlayingPlayersCount(tableId)
    }

    fun updateBuyIn(buyIn: BuyIn) {
        viewModelScope.launch {
            repository.updateBuyIn(buyIn)
            loadTableData()

            // If this buy-in was created offline and is still PENDING in outbox, mutate its payload in-place
            val pendingCreate = repository.findPendingOutboxByTargetId(buyIn.id, setOf("BUY_IN", "ADD_BUYIN"))
            if (pendingCreate != null) {
                val existingPayload = org.json.JSONObject(pendingCreate.payloadJson).apply {
                    put("amount", buyIn.amount)
                    put("note", buyIn.note ?: "")
                }
                repository.updateOutboxOperation(pendingCreate.copy(payloadJson = existingPayload.toString()))
                return@launch
            }

            val payload = org.json.JSONObject().apply {
                put("tableId", buyIn.tableId)
                put("buyInId", buyIn.id)
                put("amount", buyIn.amount)
                put("note", buyIn.note ?: "")
            }

            if (isTableOnline() && remoteRepository != null) {
                val resolvedTableId = repository.resolveServerId(buyIn.tableId)
                val resolvedBuyInId = repository.resolveServerId(buyIn.id)
                val result = remoteRepository.updateBuyIn(
                    tableId = resolvedTableId,
                    buyInId = resolvedBuyInId,
                    amount = buyIn.amount,
                    note = buyIn.note
                )
                if (!result.isSuccess) {
                    Log.w("TableDetail", "Direct remote buy-in update failed, queuing in outbox: ${result.exceptionOrNull()?.message}")
                    repository.enqueueOutbox("EDIT_BUY_IN", buyIn.id, payload.toString())
                }
            } else {
                repository.enqueueOutbox("EDIT_BUY_IN", buyIn.id, payload.toString())
            }
        }
    }

    fun deleteBuyIn(buyIn: BuyIn) {
        viewModelScope.launch {
            repository.deleteBuyIn(buyIn)
            val pendingCreate = repository.findPendingOutboxByTargetId(buyIn.id, setOf("BUY_IN", "ADD_BUYIN"))
            if (pendingCreate != null) {
                repository.removeOutboxOperation(pendingCreate.id)
            }
            loadTableData()
        }
    }

    fun updateExitRecord(exitRecord: ExitRecord) {
        viewModelScope.launch {
            repository.updateExitRecord(exitRecord)
            loadTableData()

            // If this exit was created offline and is still PENDING in outbox, mutate its payload in-place
            val pendingCreate = repository.findPendingOutboxByTargetId(exitRecord.id, setOf("EXIT", "ADD_EXIT"))
            if (pendingCreate != null) {
                val existingPayload = org.json.JSONObject(pendingCreate.payloadJson).apply {
                    put("amount", exitRecord.amount)
                    put("note", exitRecord.note ?: "")
                }
                repository.updateOutboxOperation(pendingCreate.copy(payloadJson = existingPayload.toString()))
                return@launch
            }

            val payload = org.json.JSONObject().apply {
                put("tableId", exitRecord.tableId)
                put("exitId", exitRecord.id)
                put("amount", exitRecord.amount)
                put("note", exitRecord.note ?: "")
            }

            if (isTableOnline() && remoteRepository != null) {
                val resolvedTableId = repository.resolveServerId(exitRecord.tableId)
                val resolvedExitId = repository.resolveServerId(exitRecord.id)
                val result = remoteRepository.updateExit(
                    tableId = resolvedTableId,
                    exitId = resolvedExitId,
                    amount = exitRecord.amount,
                    note = exitRecord.note
                )
                if (!result.isSuccess) {
                    Log.w("TableDetail", "Direct remote exit update failed, queuing in outbox: ${result.exceptionOrNull()?.message}")
                    repository.enqueueOutbox("EDIT_EXIT", exitRecord.id, payload.toString())
                }
            } else {
                repository.enqueueOutbox("EDIT_EXIT", exitRecord.id, payload.toString())
            }
        }
    }

    fun deleteExitRecord(exitRecord: ExitRecord, playerId: String) {
        viewModelScope.launch {
            repository.deleteExitRecord(exitRecord)
            val pendingCreate = repository.findPendingOutboxByTargetId(exitRecord.id, setOf("EXIT", "ADD_EXIT"))
            if (pendingCreate != null) {
                repository.removeOutboxOperation(pendingCreate.id)
            }
            // Check if player has any remaining exit records
            val exitCount = repository.getExitCountByPlayer(playerId)
            if (exitCount == 0) {
                // Set player status back to PLAYING
                repository.updatePlayerStatus(playerId, "PLAYING")
            }
            loadTableData()
        }
    }

    fun toggleEntryFee(playerId: String, paid: Boolean) {
        viewModelScope.launch {
            repository.toggleEntryFee(playerId, paid)
            if (isTableOnline() && remoteRepository != null) {
                pushEntryFeeStatusesToServer()
            }
        }
    }

    fun pushEntryFeeStatusesToServer() {
        if (remoteRepository == null) return
        viewModelScope.launch {
            if (!isTableOnline()) return@launch
            val table = _uiState.value.table ?: repository.getTableById(tableId)
            val targetTableId = table?.id ?: tableId
            val currentPlayers = repository.getPlayersForTableOnce(tableId)
            val statuses = currentPlayers.map { Pair(it.name, it.entryFeePaid) }
            try {
                Log.d("TableDetail", "Pushing entry fee statuses to server for table: $targetTableId")
                remoteRepository.syncEntryFeeStatuses(targetTableId, statuses)
            } catch (e: Exception) {
                Log.e("TableDetail", "Failed to sync entry fee statuses to server: ${e.message}", e)
            }
        }
    }

    fun deletePlayer(playerId: String, onResult: ((Boolean, String?) -> Unit)? = null) {
        viewModelScope.launch {
            val buyInsTotal = repository.getTotalBuyInsForPlayer(playerId)
            if (buyInsTotal > 0L) {
                onResult?.invoke(false, "Cannot remove player who has already bought in. Settle their stack with an Exit transaction first.")
                return@launch
            }

            if (isTableOnline()) {
                val remoteResult = remoteRepository?.deleteTablePlayer(tableId, playerId)
                if (remoteResult != null && remoteResult.isSuccess) {
                    repository.deletePlayer(playerId)
                    loadTableData()
                    onRefreshCounts?.invoke()
                    onResult?.invoke(true, null)
                } else {
                    val payload = com.google.gson.JsonObject().apply {
                        addProperty("playerId", playerId)
                    }
                    repository.enqueueOutbox("DELETE_PLAYER", tableId, payload.toString())
                    repository.deletePlayer(playerId)
                    loadTableData()
                    onRefreshCounts?.invoke()
                    onResult?.invoke(true, null)
                }
            } else {
                repository.deletePlayer(playerId)
                loadTableData()
                onRefreshCounts?.invoke()
                onResult?.invoke(true, null)
            }
        }
    }

    fun publishTable(onResult: ((Boolean, String?, String?) -> Unit)? = null) {
        viewModelScope.launch {
            if (remoteRepository != null) {
                val result = remoteRepository.publishTable(tableId)
                if (result.isSuccess) {
                    val resObj = result.getOrNull()
                    val code = resObj?.get("code")?.asString
                    val pubAt = resObj?.get("published_at")?.asLong ?: System.currentTimeMillis()
                    if (!code.isNullOrBlank()) {
                        repository.updateTableCode(tableId, code, pubAt)
                        loadTableData()
                        onResult?.invoke(true, code, null)
                    } else {
                        onResult?.invoke(false, null, "Server did not return a table code")
                    }
                } else {
                    val err = result.exceptionOrNull()?.message ?: "Failed to publish table"
                    repository.enqueueOutbox("PUBLISH_TABLE", tableId, "{}")
                    onResult?.invoke(false, null, err)
                }
            } else {
                repository.enqueueOutbox("PUBLISH_TABLE", tableId, "{}")
                onResult?.invoke(false, null, "Offline: publish queued")
            }
        }
    }
}

data class TableDetailUiState(
    val table: PokerTable? = null,
    val isOnline: Boolean = false,
    val totalBuyIns: Long = 0L,
    val totalExits: Long = 0L,
    val remainingBalance: Long = 0L,
    val isHostOrAdmin: Boolean = true,
    val currentUserId: String? = null,
    val currentUsername: String? = null,
    val currentUserAvatarId: String? = null,
    val myTotalBuyIns: Long = 0L,
    val myTotalExits: Long = 0L,
    val myNetBalance: Long = 0L
)
