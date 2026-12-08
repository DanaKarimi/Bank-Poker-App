package com.bankpoker.app.data.sync

import android.content.Context
import android.util.Log
import com.bankpoker.app.data.local.entity.OutboxRecord
import com.bankpoker.app.data.remote.ApiClient
import com.bankpoker.app.repository.PokerRepository
import com.bankpoker.app.repository.RemoteRepository
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

class SyncOutboxManager(
    private val context: Context,
    private val repository: PokerRepository,
    private val remoteRepository: RemoteRepository
) {
    private val gson = Gson()

    companion object {
        private const val MAX_RETRY_ATTEMPTS = 5
        private val flushMutex = Mutex()

        fun isPermanentClientError(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val m = message.lowercase()
            return m.contains("400") ||
                m.contains("403") ||
                m.contains("404") ||
                m.contains("bad request") ||
                m.contains("forbidden") ||
                m.contains("not found") ||
                m.contains("permission denied") ||
                m.contains("table is closed")
        }

        fun isTransientNetworkError(throwable: Throwable?): Boolean {
            if (throwable == null) return false
            if (throwable is IOException) return true
            val msg = (throwable.message ?: "").lowercase()
            return msg.contains("timeout") ||
                msg.contains("unable to resolve host") ||
                msg.contains("failed to connect") ||
                msg.contains("connection reset") ||
                msg.contains("network") ||
                msg.contains("eof")
        }
    }

    suspend fun flushPending(): Int = flush()

    suspend fun flush(): Int = withContext(Dispatchers.IO) {
        flushMutex.withLock {
            val pending = repository.getPendingOutbox()
            if (pending.isEmpty()) return@withLock 0

            Log.d("SyncOutbox", "Flushing ${pending.size} outbox operations in strict FIFO order")
            var successCount = 0

            for (op in pending) {
                if (op.attempts >= MAX_RETRY_ATTEMPTS) {
                    Log.w("SyncOutbox", "Retiring outbox op ${op.id} (${op.operationType}) after ${op.attempts} failed attempts")
                    repository.updateOutboxOperation(op.copy(status = "FAILED"))
                    continue
                }
                try {
                    val opResult = ApiClient.withIdempotencyKey(op.id) {
                        processOperation(op)
                    }
                    if (opResult.isSuccess) {
                        repository.removeOutboxOperation(op.id)
                        successCount++
                    } else {
                        val err = opResult.exceptionOrNull()
                        val errMsg = err?.message ?: "Server rejected operation"
                        if (isTransientNetworkError(err)) {
                            Log.w("SyncOutbox", "Transient network error on op ${op.id} (${op.operationType}); pausing FIFO flush: $errMsg")
                            break
                        }
                        val nextAttempts = op.attempts + 1
                        val permanent = isPermanentClientError(errMsg)
                        if (permanent || nextAttempts >= MAX_RETRY_ATTEMPTS) {
                            Log.w("SyncOutbox", "Stopping retries for op ${op.id} (${op.operationType}): permanent=$permanent, attempts=$nextAttempts, err=$errMsg")
                            repository.updateOutboxOperation(
                                op.copy(attempts = nextAttempts, status = "FAILED", lastError = errMsg)
                            )
                        } else {
                            repository.updateOutboxOperation(
                                op.copy(attempts = nextAttempts, lastError = errMsg)
                            )
                        }
                    }
                } catch (e: IOException) {
                    Log.w("SyncOutbox", "IOException on op ${op.id} (${op.operationType}); pausing FIFO flush: ${e.message}")
                    break
                } catch (e: Exception) {
                    Log.e("SyncOutbox", "Failed to process op: ${op.id} (${op.operationType})", e)
                    if (isTransientNetworkError(e)) {
                        break
                    }
                    val nextAttempts = op.attempts + 1
                    val permanent = isPermanentClientError(e.message)
                    repository.updateOutboxOperation(
                        op.copy(
                            attempts = nextAttempts,
                            status = if (permanent || nextAttempts >= MAX_RETRY_ATTEMPTS) "FAILED" else op.status,
                            lastError = e.message
                        )
                    )
                    if (!permanent) {
                        break
                    }
                }
            }
            return@withLock successCount
        }
    }

    private suspend fun processOperation(op: OutboxRecord): Result<Unit> {
        return when (op.operationType) {
            "CREATE_TABLE" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val groupId = payload.get("groupId")?.asString ?: ""
                val name = payload.get("name")?.asString ?: "Table"
                val chipValue = if (payload.has("chipValue") && !payload.get("chipValue").isJsonNull) payload.get("chipValue").asLong else null
                val entryFee = if (payload.has("entryFee") && !payload.get("entryFee").isJsonNull) payload.get("entryFee").asLong else null
                val result = remoteRepository.createTable(
                    groupId = groupId,
                    name = name,
                    chipValue = chipValue,
                    entryFee = entryFee
                )
                if (result.isSuccess) {
                    val serverTableId = result.getOrNull()?.resolvedTableId ?: result.getOrNull()?.tableId
                    if (!serverTableId.isNullOrBlank()) {
                        repository.saveSyncIdMapping(op.targetId, serverTableId, "TABLE")
                        repository.rekeySyncedTable(op.targetId, serverTableId)
                    }
                    Result.success(Unit)
                } else Result.failure(result.exceptionOrNull() ?: Exception("createTable failed"))
            }
            "CREATE_QUICK_TABLE" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val result = remoteRepository.createQuickTable(
                    name = payload.get("name")?.asString ?: "Quick Table",
                    chipValue = if (payload.has("chipValue") && !payload.get("chipValue").isJsonNull) payload.get("chipValue").asLong else null,
                    entryFee = if (payload.has("entryFee") && !payload.get("entryFee").isJsonNull) payload.get("entryFee").asLong else null,
                    playerNames = emptyList()
                )
                if (result.isSuccess) {
                    val resObj = result.getOrNull()
                    val serverTableId = resObj?.getAsJsonObject("table")?.get("id")?.asString
                    if (!serverTableId.isNullOrBlank()) {
                        repository.saveSyncIdMapping(op.targetId, serverTableId, "TABLE")
                        repository.rekeySyncedTable(op.targetId, serverTableId)
                    }
                    val code = resObj?.getAsJsonObject("table")?.get("code")?.asString
                    if (!code.isNullOrBlank()) {
                        repository.updateTableCode(serverTableId ?: op.targetId, code, System.currentTimeMillis())
                    }
                    Result.success(Unit)
                } else Result.failure(result.exceptionOrNull() ?: Exception("createQuickTable failed"))
            }
            "PUBLISH_TABLE" -> {
                val resolvedTableId = repository.resolveServerId(op.targetId)
                val result = remoteRepository.publishTable(resolvedTableId)
                if (result.isSuccess) {
                    val code = result.getOrNull()?.get("code")?.asString
                    val pubAt = result.getOrNull()?.get("published_at")?.asLong ?: System.currentTimeMillis()
                    if (!code.isNullOrBlank()) {
                        repository.updateTableCode(resolvedTableId, code, pubAt)
                    }
                    Result.success(Unit)
                } else Result.failure(result.exceptionOrNull() ?: Exception("publishTable failed"))
            }
            "ADD_PLAYER" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val rawTableId = payload.get("tableId")?.asString ?: ""
                val resolvedTableId = repository.resolveServerId(rawTableId)
                val name = payload.get("name")?.asString ?: ""
                val userId = if (payload.has("userId") && !payload.get("userId").isJsonNull) payload.get("userId").asString else null
                val result = remoteRepository.addTablePlayer(resolvedTableId, name, userId)
                if (result.isSuccess) {
                    val serverPlayerId = result.getOrNull()?.getAsJsonObject("player")?.get("id")?.asString
                    if (!serverPlayerId.isNullOrBlank()) {
                        repository.saveSyncIdMapping(op.targetId, serverPlayerId, "PLAYER")
                        repository.rekeySyncedPlayer(op.targetId, serverPlayerId)
                    }
                    Result.success(Unit)
                } else Result.failure(result.exceptionOrNull() ?: Exception("addTablePlayer failed"))
            }
            "BUY_IN", "ADD_BUYIN" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val rawTableId = if (payload.has("tableId") && !payload.get("tableId").isJsonNull) payload.get("tableId").asString else op.targetId
                val resolvedTableId = repository.resolveServerId(rawTableId)
                val rawPlayerId = if (payload.has("playerId") && !payload.get("playerId").isJsonNull) payload.get("playerId").asString else null
                val resolvedPlayerId = rawPlayerId?.let { repository.resolveServerId(it) }
                val playerName = if (payload.has("playerName") && !payload.get("playerName").isJsonNull) payload.get("playerName").asString
                    else if (payload.has("username") && !payload.get("username").isJsonNull) payload.get("username").asString else null
                val result = remoteRepository.directBuyIn(
                    tableId = resolvedTableId,
                    playerId = resolvedPlayerId,
                    username = playerName,
                    amount = payload.get("amount")?.asLong ?: 0L,
                    note = if (payload.has("note") && !payload.get("note").isJsonNull) payload.get("note").asString else null
                )
                if (result.isSuccess) {
                    val dto = result.getOrNull()
                    val serverPlayerId = dto?.playerId
                    if (!rawPlayerId.isNullOrBlank() && !serverPlayerId.isNullOrBlank()) {
                        repository.saveSyncIdMapping(rawPlayerId, serverPlayerId, "PLAYER")
                        repository.rekeySyncedPlayer(rawPlayerId, serverPlayerId)
                    }
                    val serverBuyInId = dto?.buyInId
                    if (!serverBuyInId.isNullOrBlank()) {
                        repository.saveSyncIdMapping(op.targetId, serverBuyInId, "BUY_IN")
                        repository.rekeySyncedBuyIn(op.targetId, serverBuyInId)
                    }
                    Result.success(Unit)
                } else Result.failure(result.exceptionOrNull() ?: Exception("directBuyIn failed"))
            }
            "EXIT", "ADD_EXIT" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val rawTableId = if (payload.has("tableId") && !payload.get("tableId").isJsonNull) payload.get("tableId").asString else op.targetId
                val resolvedTableId = repository.resolveServerId(rawTableId)
                val rawPlayerId = if (payload.has("playerId") && !payload.get("playerId").isJsonNull) payload.get("playerId").asString else null
                val resolvedPlayerId = rawPlayerId?.let { repository.resolveServerId(it) }
                val playerName = if (payload.has("playerName") && !payload.get("playerName").isJsonNull) payload.get("playerName").asString
                    else if (payload.has("username") && !payload.get("username").isJsonNull) payload.get("username").asString else null
                val result = remoteRepository.directExit(
                    tableId = resolvedTableId,
                    playerId = resolvedPlayerId,
                    username = playerName,
                    amount = payload.get("amount")?.asLong ?: 0L,
                    note = if (payload.has("note") && !payload.get("note").isJsonNull) payload.get("note").asString else null
                )
                if (result.isSuccess) {
                    val dto = result.getOrNull()
                    val serverPlayerId = dto?.playerId
                    if (!rawPlayerId.isNullOrBlank() && !serverPlayerId.isNullOrBlank()) {
                        repository.saveSyncIdMapping(rawPlayerId, serverPlayerId, "PLAYER")
                        repository.rekeySyncedPlayer(rawPlayerId, serverPlayerId)
                    }
                    val serverExitId = dto?.exitId
                    if (!serverExitId.isNullOrBlank()) {
                        repository.saveSyncIdMapping(op.targetId, serverExitId, "EXIT")
                        repository.rekeySyncedExit(op.targetId, serverExitId)
                    }
                    Result.success(Unit)
                } else Result.failure(result.exceptionOrNull() ?: Exception("directExit failed"))
            }
            "DELETE_PLAYER" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val resolvedTableId = repository.resolveServerId(op.targetId)
                val rawPlayerId = payload.get("playerId")?.asString ?: ""
                val resolvedPlayerId = repository.resolveServerId(rawPlayerId)
                val result = remoteRepository.deleteTablePlayer(resolvedTableId, resolvedPlayerId)
                result.map { Unit }
            }
            "EDIT_EXIT", "UPDATE_EXIT" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val rawTableId = if (payload.has("tableId") && !payload.get("tableId").isJsonNull) payload.get("tableId").asString else ""
                val resolvedTableId = repository.resolveServerId(rawTableId)
                val resolvedExitId = repository.resolveServerId(op.targetId)
                val amount = payload.get("amount")?.asLong ?: 0L
                val note = if (payload.has("note") && !payload.get("note").isJsonNull) payload.get("note").asString else null
                val result = remoteRepository.updateExit(resolvedTableId, resolvedExitId, amount, note)
                result.map { Unit }
            }
            "EDIT_BUY_IN", "UPDATE_BUYIN" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val rawTableId = if (payload.has("tableId") && !payload.get("tableId").isJsonNull) payload.get("tableId").asString else ""
                val resolvedTableId = repository.resolveServerId(rawTableId)
                val resolvedBuyInId = repository.resolveServerId(op.targetId)
                val amount = payload.get("amount")?.asLong ?: 0L
                val note = if (payload.has("note") && !payload.get("note").isJsonNull) payload.get("note").asString else null
                val result = remoteRepository.updateBuyIn(resolvedTableId, resolvedBuyInId, amount, note)
                result.map { Unit }
            }
            "CLOSE_TABLE" -> {
                val resolvedTableId = repository.resolveServerId(op.targetId)
                val result = remoteRepository.closeTable(resolvedTableId)
                result.map { Unit }
            }
            "ADD_PAYMENT" -> {
                val payload = gson.fromJson(op.payloadJson, JsonObject::class.java)
                val groupId = payload.get("groupId")?.asString ?: ""
                val fromPlayer = payload.get("fromPlayer")?.asString ?: ""
                val toPlayer = payload.get("toPlayer")?.asString ?: ""
                val amount = payload.get("amount")?.asLong ?: 0L
                val result = remoteRepository.recordPayment(groupId, fromPlayer, toPlayer, amount)
                if (result.isSuccess) {
                    repository.rekeySyncedPayment(op.targetId, null)
                    Result.success(Unit)
                } else Result.failure(result.exceptionOrNull() ?: Exception("recordPayment failed"))
            }
            else -> {
                Log.w("SyncOutbox", "Unknown operation type: ${op.operationType}")
                Result.success(Unit)
            }
        }
    }
}
