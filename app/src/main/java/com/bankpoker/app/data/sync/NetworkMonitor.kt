package com.bankpoker.app.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.bankpoker.app.data.local.BankPokerDatabase
import com.bankpoker.app.data.remote.ApiClient
import com.bankpoker.app.data.remote.TokenManager
import com.bankpoker.app.repository.PokerRepository
import com.bankpoker.app.repository.RemoteRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Global connectivity monitor and automatic FIFO Outbox sync coordinator.
 */
object NetworkMonitor {
    private const val TAG = "NetworkMonitor"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _isOnline = MutableStateFlow(true)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    private val _syncCompleted = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val syncCompleted: SharedFlow<Int> = _syncCompleted.asSharedFlow()

    @Volatile
    private var initialized = false

    @Volatile
    private var appContext: Context? = null

    fun initialize(context: Context, database: BankPokerDatabase) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true
            appContext = context.applicationContext

            // Observe live pending outbox count
            scope.launch {
                database.outboxDao().getPendingCount().collect { count ->
                    _pendingCount.value = count
                }
            }

            try {
                val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
                _isOnline.value = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()

                cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val wasOffline = !_isOnline.value
                        _isOnline.value = true
                        Log.d(TAG, "Network available (wasOffline=$wasOffline). Triggering FIFO outbox flush.")
                        triggerSync()
                    }

                    override fun onLost(network: Network) {
                        val active = cm.getNetworkCapabilities(cm.activeNetwork)
                        val stillConnected = active?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                        _isOnline.value = stillConnected
                        Log.d(TAG, "Network lost. stillConnected=$stillConnected")
                    }
                })
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register NetworkCallback: ${e.message}")
            }

            if (_isOnline.value) {
                triggerSync()
            }
        }
    }

    fun triggerSync() {
        val ctx = appContext ?: return
        if (_isSyncing.value) return
        scope.launch {
            val tokenManager = TokenManager.getInstance(ctx)
            if (tokenManager.getToken().isNullOrBlank()) return@launch

            val db = BankPokerDatabase.getDatabase(ctx)
            val pending = db.outboxDao().getPendingOperations()
            if (pending.isEmpty()) return@launch

            _isSyncing.value = true
            try {
                val pokerRepo = PokerRepository(
                    pokerTableDao = db.pokerTableDao(),
                    playerDao = db.playerDao(),
                    buyInDao = db.buyInDao(),
                    exitRecordDao = db.exitRecordDao(),
                    playerGroupDao = db.playerGroupDao(),
                    groupBalanceDao = db.groupBalanceDao(),
                    paymentDao = db.paymentDao(),
                    settlementRecordDao = db.settlementRecordDao(),
                    entryFeeRecordDao = db.entryFeeRecordDao(),
                    database = db
                )
                val remoteRepo = RemoteRepository(ApiClient.getApiService(ctx), tokenManager)
                val outboxManager = SyncOutboxManager(ctx, pokerRepo, remoteRepo)
                val flushed = outboxManager.flushPending()
                val remaining = db.outboxDao().getPendingOperations().size
                _pendingCount.value = remaining
                if (flushed > 0 && remaining == 0) {
                    _syncCompleted.emit(flushed)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Background outbox flush error: ${e.message}")
            } finally {
                _isSyncing.value = false
            }
        }
    }
}
