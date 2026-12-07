package com.bankpoker.app.ui.screens

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Velocity
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*


import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import com.bankpoker.app.ui.components.*
import androidx.compose.material3.ExperimentalMaterial3Api
import com.bankpoker.app.data.local.entity.BuyIn
import com.bankpoker.app.data.local.entity.ExitRecord
import com.bankpoker.app.data.local.entity.Player
import com.bankpoker.app.ui.theme.Amber80
import com.bankpoker.app.ui.theme.AvatarColors
import com.bankpoker.app.ui.theme.CasinoWatermarks
import com.bankpoker.app.ui.theme.Cream
import com.bankpoker.app.ui.theme.FeltBackground
import com.bankpoker.app.ui.theme.FeltCard
import com.bankpoker.app.ui.theme.Gold
import com.bankpoker.app.ui.theme.Green80
import com.bankpoker.app.ui.theme.LoseRed
import com.bankpoker.app.ui.theme.PokerChipAvatar
import com.bankpoker.app.ui.theme.Red80
import com.bankpoker.app.ui.theme.WinGreen
import com.bankpoker.app.ui.theme.Silver
import com.bankpoker.app.ui.theme.Bronze
import com.bankpoker.app.viewmodel.TableDetailUiState
import com.bankpoker.app.viewmodel.TableDetailViewModel
import androidx.compose.foundation.ExperimentalFoundationApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun TableDetailScreen(
    viewModel: TableDetailViewModel,
    onNavigateBack: () -> Unit,
    onPlayerClick: ((String) -> Unit)? = null,
    onNavigateToRequests: ((String, String) -> Unit)? = null
) {
    val uiState by viewModel.uiState.collectAsState()
    val rawPlayers by viewModel.players.collectAsState(initial = emptyList())
    val players = remember(rawPlayers) { rawPlayers.distinctBy { it.id } }
    val buyIns by viewModel.buyIns.collectAsState(initial = emptyList())
    val exitRecords by viewModel.exitRecords.collectAsState(initial = emptyList())
    val context = LocalContext.current
    
    val playerResults = remember(players, buyIns, exitRecords) {
        players.map { player ->
            val totalBuyIns = buyIns.filter { it.playerId == player.id }.sumOf { it.amount }
            val totalExits = exitRecords.filter { it.playerId == player.id }.sumOf { it.amount }
            val netResult = totalExits - totalBuyIns
            PlayerResult(
                player = player,
                totalBuyIns = totalBuyIns,
                totalExits = totalExits,
                netResult = netResult
            )
        }
    }
    val settlements = remember(playerResults) {
        calculateSettlement(playerResults)
    }

    var showAddPlayerDialog by remember { mutableStateOf(false) }
    var showBuyInDialog by remember { mutableStateOf(false) }
    var showExitDialog by remember { mutableStateOf(false) }
    var showCloseTableDialog by remember { mutableStateOf(false) }
    var selectedPlayerForBuyIn by remember { mutableStateOf<Player?>(null) }
    var selectedPlayerForExit by remember { mutableStateOf<Player?>(null) }
    var playerToDelete by remember { mutableStateOf<Player?>(null) }
    var playerDeleteError by remember { mutableStateOf<String?>(null) }
    
    val coroutineScope = rememberCoroutineScope()
    var isHeaderCollapsed by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) }
    val playersListState = rememberLazyListState()
    val historyListState = rememberLazyListState()
    val resultsListState = rememberLazyListState()

    fun isListAtTop(): Boolean {
        val state = when (selectedTab) {
            0 -> playersListState
            1 -> historyListState
            else -> resultsListState
        }
        return state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0
    }

    var pullDownAccumulator by remember { mutableFloatStateOf(0f) }

    val nestedScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val delta = available.y
                val atTop = isListAtTop()

                if (delta < -6f && !isHeaderCollapsed) {
                    // Downward scroll: collapse header quickly
                    isHeaderCollapsed = true
                    pullDownAccumulator = 0f
                } else if (delta > 0f) {
                    if (atTop && isHeaderCollapsed) {
                        pullDownAccumulator += delta
                        if (pullDownAccumulator > 35f) {
                            isHeaderCollapsed = false
                            pullDownAccumulator = 0f
                        }
                    } else {
                        // Scrolling up while inside list: stay collapsed
                        pullDownAccumulator = 0f
                    }
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                val atTop = isListAtTop()
                if (available.y > 0f && atTop && isHeaderCollapsed) {
                    pullDownAccumulator += available.y
                    if (pullDownAccumulator > 35f) {
                        isHeaderCollapsed = false
                        pullDownAccumulator = 0f
                    }
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                val atTop = isListAtTop()
                if (available.y > 80f && atTop && isHeaderCollapsed) {
                    isHeaderCollapsed = false
                    pullDownAccumulator = 0f
                }
                if (!atTop && !isHeaderCollapsed) {
                    isHeaderCollapsed = true
                }
                pullDownAccumulator = 0f
                return Velocity.Zero
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { 
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("♠", color = Gold, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = uiState.table?.name ?: "Table Detail", 
                            color = Cream, 
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.5.sp
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = Gold)
                    }
                },
                actions = {
                    val isRefreshing by viewModel.isRefreshing.collectAsState()

                    if (uiState.isOnline) {
                        IconButton(
                            onClick = {
                                viewModel.refreshTableFromServer { success, errorMsg ->
                                    if (success) {
                                        Toast.makeText(context, "Table synced from server", Toast.LENGTH_SHORT).show()
                                    } else if (errorMsg != null) {
                                        Toast.makeText(context, errorMsg, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            enabled = !isRefreshing
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Refresh from Server",
                                tint = Gold
                            )
                        }

                        if (onNavigateToRequests != null && uiState.table?.groupId != null) {
                            IconButton(onClick = {
                                uiState.table?.let { t ->
                                    onNavigateToRequests(t.groupId ?: "", t.name)
                                }
                            }) {
                                Icon(
                                    imageVector = Icons.Default.Notifications,
                                    contentDescription = "Pending Requests",
                                    tint = Color(0xFFFFB300)
                                )
                            }
                        }
                    }

                    IconButton(onClick = {
                        val text = buildShareResultsText(
                            tableName = uiState.table?.name ?: "Table",
                            playerResults = playerResults,
                            settlements = settlements
                        )
                        shareText(context, text)
                    }) {
                        Icon(Icons.Default.Share, contentDescription = "Share Results", tint = Gold)
                    }
                    if (uiState.table?.status == "ACTIVE" && uiState.isHostOrAdmin) {
                        IconButton(onClick = { showCloseTableDialog = true }) {
                            Text(
                                text = "Close",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = FeltBackground,
                    titleContentColor = Gold,
                    navigationIconContentColor = Gold
                )
            )
        }
    )
 { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(Color(0xFF186349), FeltBackground),
                        radius = 1500f
                    )
                )
                .padding(paddingValues)
        ) {
            CasinoWatermarks()

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(nestedScrollConnection)
            ) {
                com.bankpoker.app.ui.components.OfflineSyncBanner()

                // Collapsible Header: smoothly morphs between Expanded Header and Compact Bar
                AnimatedContent(
                    targetState = isHeaderCollapsed,
                    transitionSpec = {
                        (fadeIn(animationSpec = tween(180)) + expandVertically(animationSpec = tween(200)))
                            .togetherWith(fadeOut(animationSpec = tween(140)) + shrinkVertically(animationSpec = tween(200)))
                    },
                    label = "HeaderCollapseAnimation"
                ) { collapsed ->
                    if (collapsed) {
                        CompactTableBar(
                            tableName = uiState.table?.name ?: "Table",
                            status = uiState.table?.status ?: "ACTIVE",
                            chipValue = uiState.table?.chipValue,
                            hasEntryFee = uiState.table?.hasEntryFee == true,
                            entryFee = uiState.table?.entryFee,
                            onClick = {
                                coroutineScope.launch {
                                    val state = when (selectedTab) {
                                        0 -> playersListState
                                        1 -> historyListState
                                        else -> resultsListState
                                    }
                                    state.animateScrollToItem(0)
                                }
                                isHeaderCollapsed = false
                            }
                        )
                    } else {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            // Summary bar (Admin) or My Table Stats (Non-Admin)
                            if (uiState.isHostOrAdmin) {
                                TableSummaryBar(
                                    totalBuyIns = uiState.totalBuyIns,
                                    totalExits = uiState.totalExits,
                                    remainingBalance = uiState.remainingBalance,
                                    chipValue = uiState.table?.chipValue
                                )
                            } else {
                                MyTableStatsCard(
                                    avatarId = uiState.currentUserAvatarId ?: "avatar_1",
                                    name = uiState.currentUsername ?: "Player",
                                    totalBuyIns = uiState.myTotalBuyIns,
                                    totalExits = uiState.myTotalExits,
                                    netBalance = uiState.myNetBalance,
                                    chipValue = uiState.table?.chipValue
                                )
                            }

                            if (uiState.table?.status == "CLOSED") {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 6.dp),
                                    color = LoseRed.copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(10.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, LoseRed.copy(alpha = 0.6f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = null,
                                            tint = LoseRed,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "TABLE CLOSED • HISTORY LOCKED",
                                            color = LoseRed,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            letterSpacing = 1.sp
                                        )
                                    }
                                }
                            }

                            if (!uiState.table?.code.isNullOrBlank()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    GroupCodeChip(
                                        code = uiState.table!!.code!!,
                                        groupName = uiState.table?.name ?: "Table"
                                    )
                                }
                            } else if (uiState.table?.status == "ACTIVE" && uiState.isHostOrAdmin) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Button(
                                        onClick = {
                                            viewModel.publishTable { success, code, errorMsg ->
                                                if (success) {
                                                    Toast.makeText(context, "Table published! Code: $code", Toast.LENGTH_SHORT).show()
                                                } else if (errorMsg != null) {
                                                    Toast.makeText(context, errorMsg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = FeltCard,
                                            contentColor = Gold
                                        ),
                                        border = androidx.compose.foundation.BorderStroke(1.dp, Gold.copy(alpha = 0.5f)),
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                    ) {
                                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp), tint = Gold)
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Publish / Share Table", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalPagerTabs(
                    onAddPlayer = { showAddPlayerDialog = true },
                    onBuyInClick = { player ->
                        selectedPlayerForBuyIn = player
                        showBuyInDialog = true
                    },
                    onExitClick = { player ->
                        selectedPlayerForExit = player
                        showExitDialog = true
                    },
                    onDirectBuyInClick = {
                        selectedPlayerForBuyIn = null
                        showBuyInDialog = true
                    },
                    onDirectExitClick = {
                        selectedPlayerForExit = null
                        showExitDialog = true
                    },
                    onDeletePlayer = { player ->
                        val playerBuyIns = buyIns.filter { it.playerId == player.id }.sumOf { it.amount }
                        if (playerBuyIns > 0) {
                            playerDeleteError = "Cannot remove player who has already bought in. Settle their stack with an Exit transaction first."
                        } else {
                            playerToDelete = player
                        }
                    },
                    players = players,
                    buyIns = buyIns,
                    exitRecords = exitRecords,
                    tableId = uiState.table?.id ?: "",
                    viewModel = viewModel,
                    isTableActive = uiState.table?.status != "CLOSED",
                    tableHasEntryFee = uiState.table?.hasEntryFee == true,
                    onPlayerClick = onPlayerClick,
                    isHostOrAdmin = uiState.isHostOrAdmin,
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it },
                    playersListState = playersListState,
                    historyListState = historyListState,
                    resultsListState = resultsListState
                )
            }
        }
    }

    
    if (showAddPlayerDialog) {
        val savedNames by viewModel.savedPlayerNames.collectAsState(initial = emptyList())
        val groupMembers by viewModel.groupMembers.collectAsState()
        LaunchedEffect(showAddPlayerDialog) {
            if (showAddPlayerDialog) {
                viewModel.fetchGroupMembers()
            }
        }
        AddPlayerBottomSheet(
            onDismiss = { showAddPlayerDialog = false },
            onAddPlayer = { name ->
                viewModel.addPlayer(name)
                showAddPlayerDialog = false
            },
            onSelectGroupMember = { member ->
                viewModel.addPlayer(member.displayName, userId = member.userId)
                showAddPlayerDialog = false
            },
            groupMembers = groupMembers,
            seatedUserIds = players.mapNotNull { it.userId }.toSet(),
            savedNames = savedNames,
            existingNames = players.map { it.name }
        )
    }

    if (showBuyInDialog) {
        val savedNames by viewModel.savedPlayerNames.collectAsState(initial = emptyList())
        BuyInBottomSheet(
            initialPlayer = selectedPlayerForBuyIn,
            availablePlayers = players,
            savedNames = savedNames,
            onDismiss = {
                showBuyInDialog = false
                selectedPlayerForBuyIn = null
            },
            onConfirm = { targetPlayerId, targetPlayerName, amount, note ->
                viewModel.addBuyIn(
                    playerId = targetPlayerId,
                    amount = amount,
                    note = note,
                    playerName = targetPlayerName
                ) { success, errorMsg ->
                    if (success) {
                        Toast.makeText(context, "Buy-in recorded successfully", Toast.LENGTH_SHORT).show()
                    } else if (errorMsg != null) {
                        Toast.makeText(context, errorMsg, Toast.LENGTH_LONG).show()
                    }
                }
                showBuyInDialog = false
                selectedPlayerForBuyIn = null
            },
            viewModel = viewModel
        )
    }

    if (showExitDialog) {
        val savedNames by viewModel.savedPlayerNames.collectAsState(initial = emptyList())
        ExitBottomSheet(
            initialPlayer = selectedPlayerForExit,
            availablePlayers = players,
            savedNames = savedNames,
            onDismiss = {
                showExitDialog = false
                selectedPlayerForExit = null
            },
            onConfirm = { targetPlayerId, targetPlayerName, amount, note ->
                viewModel.addExitRecord(
                    playerId = targetPlayerId,
                    amount = amount,
                    note = note,
                    playerName = targetPlayerName
                ) { success, errorMsg ->
                    if (success) {
                        Toast.makeText(context, "Exit recorded successfully", Toast.LENGTH_SHORT).show()
                    } else if (errorMsg != null) {
                        Toast.makeText(context, errorMsg, Toast.LENGTH_LONG).show()
                    }
                }
                showExitDialog = false
                selectedPlayerForExit = null
            },
            viewModel = viewModel
        )
    }
    
    if (showCloseTableDialog) {
        CloseTableBottomSheet(
            onDismiss = { showCloseTableDialog = false },
            onConfirm = {
                viewModel.closeTable { success, errorMsg ->
                    if (success) {
                        Toast.makeText(context, "Table closed successfully", Toast.LENGTH_SHORT).show()
                    } else if (errorMsg != null) {
                        Toast.makeText(context, errorMsg, Toast.LENGTH_LONG).show()
                    }
                }
                showCloseTableDialog = false
            }
        )
    }

    if (playerDeleteError != null) {
        AlertDialog(
            onDismissRequest = { playerDeleteError = null },
            title = {
                Text("Cannot Remove Player", color = LoseRed, fontWeight = FontWeight.Bold)
            },
            text = {
                Text(playerDeleteError!!, color = Cream)
            },
            confirmButton = {
                TextButton(onClick = { playerDeleteError = null }) {
                    Text("OK", color = Gold, fontWeight = FontWeight.Bold)
                }
            },
            containerColor = FeltCard,
            shape = RoundedCornerShape(16.dp)
        )
    }

    if (playerToDelete != null) {
        AlertDialog(
            onDismissRequest = { playerToDelete = null },
            title = {
                Text("Remove Player", color = Gold, fontWeight = FontWeight.Bold)
            },
            text = {
                Text("Are you sure you want to remove \"${playerToDelete!!.name}\" from this table? They have 0 buy-ins and will be completely removed.", color = Cream)
            },
            confirmButton = {
                Button(
                    onClick = {
                        val p = playerToDelete!!
                        playerToDelete = null
                        viewModel.deletePlayer(p.id) { success, msg ->
                            if (success) {
                                Toast.makeText(context, "Player removed", Toast.LENGTH_SHORT).show()
                            } else if (msg != null) {
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LoseRed, contentColor = Color.White)
                ) {
                    Text("Remove", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { playerToDelete = null }) {
                    Text("Cancel", color = Cream.copy(alpha = 0.7f))
                }
            },
            containerColor = FeltCard,
            shape = RoundedCornerShape(16.dp)
        )
    }
}

@Composable
fun CompactTableBar(
    tableName: String,
    status: String,
    chipValue: Long? = null,
    hasEntryFee: Boolean = false,
    entryFee: Long? = null,
    onClick: () -> Unit = {}
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp)
            .clickable { onClick() },
        color = FeltCard,
        shape = RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Gold.copy(alpha = 0.5f)),
        shadowElevation = 3.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f, fill = false)
            ) {
                Text(
                    text = "♠",
                    color = Gold,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = tableName,
                    color = Cream,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (hasEntryFee && entryFee != null && entryFee > 0) {
                    Surface(
                        color = Gold.copy(alpha = 0.15f),
                        shape = RoundedCornerShape(6.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Gold.copy(alpha = 0.4f))
                    ) {
                        Text(
                            text = "Fee: $$entryFee",
                            color = Gold,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                } else if (chipValue != null && chipValue > 0) {
                    Text(
                        text = "Chip: $$chipValue",
                        color = Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                StatusBadge(status = status)
            }
        }
    }
}

@Composable
fun MyTableStatsCard(
    avatarId: String,
    name: String,
    totalBuyIns: Long,
    totalExits: Long,
    netBalance: Long,
    chipValue: Long?,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp)
            .border(
                width = 1.5.dp,
                color = Gold.copy(alpha = 0.7f),
                shape = RoundedCornerShape(20.dp)
            )
            .animateContentSize(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = FeltCard
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "♠", color = Gold, fontSize = 18.sp)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "MY TABLE STATS",
                    style = MaterialTheme.typography.labelLarge,
                    color = Cream,
                    letterSpacing = 3.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // User Avatar & Name
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                PokerAvatar(
                    avatarId = avatarId,
                    name = name,
                    size = 44.dp
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = name,
                        color = Cream,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                    Text(
                        text = "PLAYER STATS",
                        color = Gold,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                HeroStat(
                    label = "BUY-INS",
                    value = formatAmount(totalBuyIns, chipValue),
                    color = WinGreen
                )
                HeroStat(
                    label = "EXITS",
                    value = formatAmount(totalExits, chipValue),
                    color = Amber80
                )
                val signFormatted = when {
                    netBalance > 0 -> "+$$netBalance"
                    netBalance < 0 -> "-$${Math.abs(netBalance)}"
                    else -> "$0"
                }
                HeroStat(
                    label = "NET BALANCE",
                    value = signFormatted,
                    color = when {
                        netBalance > 0 -> WinGreen
                        netBalance < 0 -> LoseRed
                        else -> Cream
                    }
                )
            }
        }
    }
}

@Composable
fun TableSummaryBar(
    totalBuyIns: Long,
    totalExits: Long,
    remainingBalance: Long,
    chipValue: Long?,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp)
            .border(
                width = 1.5.dp,
                color = Gold.copy(alpha = 0.7f),
                shape = RoundedCornerShape(20.dp)
            )
            .animateContentSize(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = FeltCard
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "♠", color = Gold, fontSize = 18.sp)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "TABLE SUMMARY",
                    style = MaterialTheme.typography.labelLarge,
                    color = Cream,
                    letterSpacing = 3.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                HeroStat(
                    label = "BUY-INS",
                    value = formatAmount(totalBuyIns, chipValue),
                    color = WinGreen
                )
                HeroStat(
                    label = "EXITS",
                    value = formatAmount(totalExits, chipValue),
                    color = Amber80
                )
                HeroStat(
                    label = "REMAINING",
                    value = formatAmount(remainingBalance, chipValue),
                    color = when {
                        remainingBalance < 0 -> LoseRed
                        remainingBalance == 0L -> Cream
                        else -> WinGreen
                    }
                )
            }
        }
    }
}

@Composable
fun HeroStat(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Cream.copy(alpha = 0.6f),
            letterSpacing = 1.sp
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            color = color,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun HorizontalPagerTabs(
    onAddPlayer: () -> Unit,
    onBuyInClick: (Player) -> Unit,
    onExitClick: (Player) -> Unit,
    onDirectBuyInClick: () -> Unit = {},
    onDirectExitClick: () -> Unit = {},
    players: List<Player>,
    buyIns: List<BuyIn>,
    exitRecords: List<ExitRecord>,
    tableId: String,
    viewModel: TableDetailViewModel,
    isTableActive: Boolean,
    tableHasEntryFee: Boolean = false,
    onPlayerClick: ((String) -> Unit)? = null,
    onDeletePlayer: ((Player) -> Unit)? = null,
    isHostOrAdmin: Boolean = true,
    selectedTab: Int = 0,
    onTabSelected: (Int) -> Unit = {},
    playersListState: LazyListState = rememberLazyListState(),
    historyListState: LazyListState = rememberLazyListState(),
    resultsListState: LazyListState = rememberLazyListState()
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TabButton(
                text = "PLAYERS",
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                modifier = Modifier.weight(1f)
            )
            TabButton(
                text = "HISTORY",
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                modifier = Modifier.weight(1f)
            )
            TabButton(
                text = "RESULTS",
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
                modifier = Modifier.weight(1f)
            )
        }

        AnimatedContent(
            targetState = selectedTab,
            transitionSpec = {
                fadeIn(animationSpec = tween(200)) togetherWith fadeOut(animationSpec = tween(200))
            },
            label = "TableDetailTabAnimation"
        ) { tab ->
            when (tab) {
                0 -> PlayersTab(
                    players = players,
                    buyIns = buyIns,
                    exitRecords = exitRecords,
                    onAddPlayer = onAddPlayer,
                    onBuyInClick = onBuyInClick,
                    onExitClick = onExitClick,
                    onDirectBuyInClick = onDirectBuyInClick,
                    onDirectExitClick = onDirectExitClick,
                    onDeletePlayer = onDeletePlayer,
                    isTableActive = isTableActive,
                    tableHasEntryFee = tableHasEntryFee,
                    viewModel = viewModel,
                    onPlayerClick = onPlayerClick,
                    isHostOrAdmin = isHostOrAdmin,
                    listState = playersListState
                )
                1 -> HistoryTab(
                    buyIns = buyIns,
                    exitRecords = exitRecords,
                    players = players,
                    viewModel = viewModel,
                    listState = historyListState
                )
                2 -> ResultsTab(
                    players = players,
                    buyIns = buyIns,
                    exitRecords = exitRecords,
                    viewModel = viewModel,
                    tableHasEntryFee = tableHasEntryFee,
                    listState = resultsListState
                )
            }
        }
    }
}


@Composable
fun PlayersTab(
    players: List<Player>,
    buyIns: List<BuyIn>,
    exitRecords: List<ExitRecord>,
    onAddPlayer: () -> Unit,
    onBuyInClick: (Player) -> Unit,
    onExitClick: (Player) -> Unit,
    onDirectBuyInClick: () -> Unit = {},
    onDirectExitClick: () -> Unit = {},
    isTableActive: Boolean,
    tableHasEntryFee: Boolean = false,
    viewModel: com.bankpoker.app.viewmodel.TableDetailViewModel? = null,
    onPlayerClick: ((String) -> Unit)? = null,
    onDeletePlayer: ((Player) -> Unit)? = null,
    isHostOrAdmin: Boolean = true,
    listState: LazyListState = rememberLazyListState()
) {
    fun balanceOf(playerId: String): Long {
        val buy = buyIns.filter { it.playerId == playerId }.sumOf { it.amount }
        val exit = exitRecords.filter { it.playerId == playerId }.sumOf { it.amount }
        return buy - exit
    }

    val deduplicatedPlayers = remember(players) { players.distinctBy { it.id } }
    val sortedPlayersWithRank = remember(deduplicatedPlayers, buyIns, exitRecords) {
        deduplicatedPlayers.sortedByDescending { balanceOf(it.id) }.mapIndexed { index, player ->
            Pair(player, index + 1)
        }
    }

    var searchQuery by remember { mutableStateOf("") }
    val filteredPlayers = remember(sortedPlayersWithRank, searchQuery) {
        if (searchQuery.isBlank()) sortedPlayersWithRank
        else sortedPlayersWithRank.filter { (player, _) ->
            player.name.contains(searchQuery.trim(), ignoreCase = true)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (isTableActive && isHostOrAdmin) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onDirectBuyInClick,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Gold,
                            contentColor = Color.Black
                        ),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Record Buy-in", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = onDirectExitClick,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FeltCard,
                            contentColor = Gold
                        ),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Gold.copy(alpha = 0.6f)),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.ExitToApp, contentDescription = null, modifier = Modifier.size(16.dp), tint = Gold)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Record Exit", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (players.isNotEmpty()) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    placeholder = { Text("Search players...", color = Cream.copy(alpha = 0.5f)) },
                    leadingIcon = {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = "Search",
                            tint = Gold
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Clear",
                                    tint = Gold
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Gold,
                        unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                        focusedTextColor = Cream,
                        unfocusedTextColor = Cream,
                        cursorColor = Gold,
                        focusedContainerColor = FeltCard,
                        unfocusedContainerColor = FeltCard
                    )
                )
            }

            if (players.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(32.dp)
                    ) {
                        Text(
                            text = "No players yet",
                            color = Cream.copy(alpha = 0.6f),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        if (isTableActive && isHostOrAdmin) {
                            Spacer(modifier = Modifier.height(16.dp))
                            Button(
                                onClick = onAddPlayer,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Gold,
                                    contentColor = Color.Black
                                ),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)
                            ) {
                                Icon(Icons.Default.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Add Player", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            }
                        }
                    }
                }
            } else if (filteredPlayers.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No players found",
                        color = Cream.copy(alpha = 0.6f),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredPlayers, key = { it.first.id }) { (player, rank) ->
                        val balance = balanceOf(player.id)

                        PlayerCard(
                            player = player,
                            currentBalance = balance,
                            finalResult = -balance,
                            onBuyInClick = if (isHostOrAdmin) { { onBuyInClick(player) } } else null,
                            onExitClick = if (isHostOrAdmin) { { onExitClick(player) } } else null,
                            isTableActive = isTableActive,
                            rank = rank,
                            tableHasEntryFee = tableHasEntryFee,
                            onToggleEntryFee = if (isHostOrAdmin && tableHasEntryFee && player.status == "PLAYING") {
                                { viewModel?.toggleEntryFee(player.id, !player.entryFeePaid) }
                            } else null,
                            onPlayerClick = onPlayerClick,
                            onDeleteClick = if (isTableActive && isHostOrAdmin && onDeletePlayer != null) { { onDeletePlayer(player) } } else null
                        )
                    }
                }
            }
        }

        if (isTableActive && isHostOrAdmin) {
            FloatingActionButton(
                onClick = onAddPlayer,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .shadow(8.dp, CircleShape),
                containerColor = Gold,
                contentColor = Color.Black
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = "Add Player",
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}


@Composable
fun PlayerCard(
    player: Player,
    currentBalance: Long,
    finalResult: Long,
    onBuyInClick: (() -> Unit)? = null,
    onExitClick: (() -> Unit)? = null,
    isTableActive: Boolean,
    rank: Int = 0,
    tableHasEntryFee: Boolean = false,
    onToggleEntryFee: (() -> Unit)? = null,
    onPlayerClick: ((String) -> Unit)? = null,
    onDeleteClick: (() -> Unit)? = null
) {
    val rankBorderColor = when (rank) {
        1 -> Gold
        2 -> Silver
        3 -> Bronze
        else -> Gold.copy(alpha = 0.5f)
    }
    val rankElevation = when (rank) {
        1 -> 10.dp
        2 -> 8.dp
        3 -> 6.dp
        else -> 4.dp
    }
    
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (rank in 1..3) 2.dp else 1.5.dp,
                color = rankBorderColor,
                shape = RoundedCornerShape(20.dp)
            )
            .animateContentSize(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = FeltCard
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = rankElevation)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(enabled = onPlayerClick != null) {
                            onPlayerClick?.invoke(player.name)
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (rank > 0) {
                        Surface(
                            color = when (rank) {
                                1 -> Gold
                                2 -> Silver
                                3 -> Bronze
                                else -> Gold.copy(alpha = 0.15f)
                            },
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.padding(end = 10.dp)
                        ) {
                            Text(
                                text = when (rank) {
                                    1 -> "🥇 #1"
                                    2 -> "🥈 #2"
                                    3 -> "🥉 #3"
                                    else -> "#$rank"
                                },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                color = if (rank in 1..3) Color.Black else Gold,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    // Entry fee status indicator
                    if (tableHasEntryFee && player.status == "PLAYING") {
                        IconButton(
                            onClick = { onToggleEntryFee?.invoke() },
                            modifier = Modifier.size(32.dp)
                        ) {
                            if (player.entryFeePaid) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .background(WinGreen, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = "Paid",
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .border(2.dp, Cream.copy(alpha = 0.5f), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    // Empty circle for unpaid
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                    } else {
                        PokerAvatar(avatarId = null, name = player.name, size = 52.dp)
                    }


                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = player.name,
                            style = MaterialTheme.typography.titleLarge,
                            color = Cream,
                            fontWeight = FontWeight.Bold
                        )
                        if (tableHasEntryFee && player.status == "PLAYING") {
                            Spacer(modifier = Modifier.height(2.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = if (onToggleEntryFee != null) {
                                    Modifier.clickable { onToggleEntryFee() }
                                } else {
                                    Modifier
                                }
                            ) {
                                Text(
                                    text = "Entry Fee: ",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Cream.copy(alpha = 0.6f)
                                )
                                Text(
                                    text = if (player.entryFeePaid) "Paid" else "Unpaid",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (player.entryFeePaid) WinGreen else LoseRed,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        } else {
                            Spacer(modifier = Modifier.height(4.dp))
                            StatusBadge(status = player.status)
                        }
                    }
                }

                if (player.status != "EXITED") {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "${if (currentBalance >= 0) "+" else ""}$currentBalance",
                            style = MaterialTheme.typography.headlineSmall,
                            color = if (currentBalance >= 0) WinGreen else LoseRed,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "chips",
                            style = MaterialTheme.typography.labelSmall,
                            color = Cream.copy(alpha = 0.5f)
                        )
                    }
                }

                if (isTableActive && onDeleteClick != null) {
                    Spacer(modifier = Modifier.width(6.dp))
                    IconButton(
                        onClick = onDeleteClick,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Remove Player",
                            tint = LoseRed.copy(alpha = 0.7f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (player.status == "EXITED") {
                Spacer(modifier = Modifier.height(12.dp))
                val resultText = when {
                    finalResult > 0 -> "Creditor: +$finalResult"
                    finalResult < 0 -> "Debtor: $finalResult"
                    else -> "Break-even"
                }
                val resultColor = when {
                    finalResult > 0 -> WinGreen
                    finalResult < 0 -> LoseRed
                    else -> Cream
                }
                Surface(
                    color = resultColor.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = resultText,
                        modifier = Modifier.padding(8.dp),
                        style = MaterialTheme.typography.titleMedium,
                        color = resultColor,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                }

                if (isTableActive && onBuyInClick != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = onBuyInClick,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Gold,
                            contentColor = Color.Black
                        ),
                        contentPadding = PaddingValues(vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Rebuy / Buy-in", fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (player.status == "PLAYING" && isTableActive && onBuyInClick != null && onExitClick != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onBuyInClick,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Gold,
                            contentColor = Color.Black
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Buy-in", fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = onExitClick,
                        modifier = Modifier
                            .weight(1f)
                            .border(1.dp, Gold, RoundedCornerShape(12.dp)),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.Transparent,
                            contentColor = Gold
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp)
                    ) {
                        Icon(Icons.Default.ExitToApp, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Exit", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
fun ActionsTab(
    players: List<Player>,
    onBuyInClick: (Player) -> Unit,
    onExitClick: (Player) -> Unit,
    isTableActive: Boolean
) {
    if (!isTableActive) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Table is closed. No actions allowed.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.error
            )
        }
        return
    }
    
    if (players.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "No active players",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
        }
        return
    }
    
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            onClick = { /* Show player selection for buy-in */ },
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text(
                    text = "Quick Actions",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Select a player from the list below to perform actions",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
        }
        
        players.forEach { player ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = player.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onBuyInClick(player) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Gold,
                                contentColor = Color.Black
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text("Buy-in")
                        }
                        Button(
                            onClick = { onExitClick(player) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.Transparent,
                                contentColor = Gold
                            ),
                            modifier = Modifier.border(1.dp, Gold, RoundedCornerShape(8.dp)),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text("Exit")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HistoryTab(
    buyIns: List<BuyIn>,
    exitRecords: List<ExitRecord>,
    players: List<Player>,
    viewModel: TableDetailViewModel,
    listState: LazyListState = rememberLazyListState()
) {
    var selectedTransactionForEdit by remember { mutableStateOf<TransactionItem?>(null) }
    var selectedTransactionForDelete by remember { mutableStateOf<TransactionItem?>(null) }
    
    val playerMap = players.associateBy { it.id }
    
    // Combine and sort all transactions
    val allTransactions = remember(buyIns, exitRecords) {
        val buyInTransactions = buyIns.map { b ->
            TransactionItem(
                id = b.id,
                tableId = b.tableId,
                type = "Buy-in",
                playerId = b.playerId,
                playerName = playerMap[b.playerId]?.name ?: "Unknown",
                amount = b.amount,
                note = b.note,
                timestamp = b.createdAt
            )
        }
        val exitTransactions = exitRecords.map { e ->
            TransactionItem(
                id = e.id,
                tableId = e.tableId,
                type = "Exit",
                playerId = e.playerId,
                playerName = playerMap[e.playerId]?.name ?: "Unknown",
                amount = e.amount,
                note = e.note,
                timestamp = e.createdAt
            )
        }
        (buyInTransactions + exitTransactions).sortedByDescending { it.timestamp }
    }
    
    if (allTransactions.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "No transactions yet",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
        }
    } else {
        Text(
            text = "Long-press a transaction to edit or delete",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(allTransactions, key = { "${it.type}_${it.id}" }) { transaction ->
                TransactionCard(
                    transaction = transaction,
                    onEdit = { selectedTransactionForEdit = transaction },
                    onDelete = { selectedTransactionForDelete = transaction }
                )
            }
        }
    }
    
    if (selectedTransactionForEdit != null) {
        EditTransactionBottomSheet(
            transaction = selectedTransactionForEdit!!,
            viewModel = viewModel,
            onDismiss = { selectedTransactionForEdit = null }
        )
    }

    if (selectedTransactionForDelete != null) {
        DeleteTransactionBottomSheet(
            transaction = selectedTransactionForDelete!!,
            viewModel = viewModel,
            onDismiss = { selectedTransactionForDelete = null }
        )
    }
}

data class TransactionItem(
    val id: String,
    val tableId: String,
    val type: String,
    val playerId: String,
    val playerName: String,
    val amount: Long,
    val note: String?,
    val timestamp: Long
)

@Composable
fun TransactionCard(
    transaction: TransactionItem,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showActionDialog by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.5.dp,
                color = Gold.copy(alpha = 0.7f),
                shape = RoundedCornerShape(20.dp)
            )
            .animateContentSize()
            .combinedClickable(
                onClick = { },
                onLongClick = { showActionDialog = true }
            ),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = FeltCard
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = if (transaction.type == "Buy-in") Green80 else Amber80,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        Text(
                            text = transaction.type,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White
                        )
                    }
                    Text(
                        text = transaction.playerName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (transaction.note != null) {
                    Text(
                        text = transaction.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                    )
                }
                Text(
                    text = formatTimestamp(transaction.timestamp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                )
            }
            Text(
                text = "+${transaction.amount}",
                style = MaterialTheme.typography.titleMedium,
                color = if (transaction.type == "Buy-in") Green80 else Amber80
            )
        }
    }

    if (showActionDialog) {
        TransactionActionBottomSheet(
            transaction = transaction,
            onDismiss = { showActionDialog = false },
            onEdit = {
                showActionDialog = false
                onEdit()
            },
            onDelete = {
                showActionDialog = false
                onDelete()
            }
        )
    }
}

@Composable
fun ResultsTab(
    players: List<Player>,
    buyIns: List<BuyIn>,
    exitRecords: List<ExitRecord>,
    viewModel: TableDetailViewModel,
    tableHasEntryFee: Boolean = false,
    listState: LazyListState = rememberLazyListState()
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    
    val deduplicatedPlayers = remember(players) { players.distinctBy { it.id } }

    // Calculate results for each player
    val playerResults = remember(deduplicatedPlayers, buyIns, exitRecords) {
        deduplicatedPlayers.map { player ->
            val totalBuyIns = buyIns.filter { it.playerId == player.id }.sumOf { it.amount }
            val totalExits = exitRecords.filter { it.playerId == player.id }.sumOf { it.amount }
            val netResult = totalExits - totalBuyIns
            PlayerResult(
                player = player,
                totalBuyIns = totalBuyIns,
                totalExits = totalExits,
                netResult = netResult
            )
        }
    }
    
    // Check if all players are exited
    val allExited = deduplicatedPlayers.all { it.status == "EXITED" } && deduplicatedPlayers.isNotEmpty()
    
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Share button
        item {
            val uiState by viewModel.uiState.collectAsState()
            
            Button(
                onClick = {
                    val shareText = buildShareText(
                        tableName = uiState.table?.name ?: "Unknown Table",
                        playerResults = playerResults,
                        settlements = calculateSettlement(playerResults),
                        chipValue = uiState.table?.chipValue,
                        totalBuyIns = uiState.totalBuyIns,
                        totalExits = uiState.totalExits,
                        remainingBalance = uiState.remainingBalance
                    )
                    shareText(context, shareText)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Gold,
                    contentColor = Color.Black
                )
            ) {
                Text("Share Results")
            }
        }

        // Settlement status
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (allExited) Green80.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Settlement Status",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    StatusBadge(
                        status = if (allExited) "Ready" else "Waiting for exits",
                        modifier = Modifier
                    )
                }
            }
        }
        
        // Player results
        items(playerResults, key = { it.player.id }) { result ->
            PlayerResultCard(result = result, tableHasEntryFee = tableHasEntryFee)
        }
        
        // Smart settlement plan
        item {
            val uiState by viewModel.uiState.collectAsState()
            
            val settlements = calculateSettlement(playerResults)
            
            SettlementCard(
                settlements = settlements,
                chipValue = uiState.table?.chipValue,
                allExited = allExited
            )
        }
    }
}

data class PlayerResult(
    val player: Player,
    val totalBuyIns: Long,
    val totalExits: Long,
    val netResult: Long
)

@Composable
fun PlayerResultCard(
    result: PlayerResult,
    tableHasEntryFee: Boolean = false
) {
    val resultLabel = when {
        result.netResult > 0 -> "Creditor"
        result.netResult < 0 -> "Debtor"
        else -> "Break-even"
    }
    
    val resultColor = when {
        result.netResult > 0 -> WinGreen
        result.netResult < 0 -> LoseRed
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.5.dp,
                color = Gold.copy(alpha = 0.7f),
                shape = RoundedCornerShape(20.dp)
            )
            .animateContentSize(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = FeltCard
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = result.player.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Bold
                    )
                    if (tableHasEntryFee) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (result.player.entryFeePaid) "Entry Fee: Paid" else "Entry Fee: Unpaid",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (result.player.entryFeePaid) WinGreen else LoseRed,
                            fontWeight = FontWeight.Medium
                        )
                    }

                }
                Surface(
                    color = resultColor,
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        text = resultLabel,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (result.netResult == 0L) MaterialTheme.colorScheme.onSurfaceVariant else Color.White
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "Buy-ins",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                    Text(
                        text = "${result.totalBuyIns}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Green80
                    )
                }
                Column {
                    Text(
                        text = "Exits",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                    Text(
                        text = "${result.totalExits}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Amber80
                    )
                }
                Column {
                    Text(
                        text = "Net Result",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                    Text(
                        text = "${if (result.netResult > 0) "+" else ""}${result.netResult}",
                        style = MaterialTheme.typography.titleMedium,
                        color = resultColor
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddPlayerBottomSheet(
    onDismiss: () -> Unit,
    onAddPlayer: (String) -> Unit,
    onSelectGroupMember: ((com.bankpoker.app.data.remote.dto.GroupMemberDto) -> Unit)? = null,
    groupMembers: List<com.bankpoker.app.data.remote.dto.GroupMemberDto> = emptyList(),
    seatedUserIds: Set<String> = emptySet(),
    savedNames: List<String> = emptyList(),
    existingNames: List<String> = emptyList()
) {
    var playerName by remember { mutableStateOf("") }
    var memberQuery by remember { mutableStateOf("") }
    var showManualMode by remember(groupMembers.isEmpty()) { mutableStateOf(groupMembers.isEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val suggestions = savedNames
        .filter { it.contains(playerName, ignoreCase = true) && it.trim() != playerName.trim() }
        .take(8)

    if (!showManualMode && groupMembers.isNotEmpty() && onSelectGroupMember != null) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = FeltCard,
            dragHandle = {
                Box(
                    modifier = Modifier
                        .padding(vertical = 12.dp)
                        .width(40.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Gold.copy(alpha = 0.6f))
                )
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "SELECT GROUP MEMBER",
                    color = Gold,
                    fontWeight = FontWeight.Black,
                    fontSize = 14.sp,
                    letterSpacing = 1.5.sp
                )
                OutlinedTextField(
                    value = memberQuery,
                    onValueChange = { memberQuery = it },
                    placeholder = { Text("Search by name or @username...", color = Cream.copy(alpha = 0.5f)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                val filteredMembers = groupMembers.filter { m ->
                    memberQuery.isBlank() ||
                        m.displayName.contains(memberQuery, ignoreCase = true) ||
                        m.username.contains(memberQuery, ignoreCase = true)
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredMembers, key = { it.userId }) { m ->
                        val isSeated = seatedUserIds.contains(m.userId) ||
                            existingNames.any { it.equals(m.displayName, ignoreCase = true) }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSeated) FeltBackground.copy(alpha = 0.4f) else FeltBackground,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (isSeated) Gold.copy(alpha = 0.2f) else Gold.copy(alpha = 0.45f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isSeated) { onSelectGroupMember(m) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                PokerAvatar(avatarId = m.avatarId ?: "avatar_1", name = m.displayName, size = 36.dp)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(m.displayName, color = Cream, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    Text("@${m.username}", color = Cream.copy(alpha = 0.6f), fontSize = 11.sp)
                                }
                                Text(
                                    text = if (isSeated) "Seated" else "Seat",
                                    color = if (isSeated) WinGreen else Gold,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = { showManualMode = true },
                    border = androidx.compose.foundation.BorderStroke(1.dp, Gold),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("+ Add Guest / New Player", color = Gold, fontWeight = FontWeight.Bold)
                }
            }
        }
        return
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FeltCard,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Gold) },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            SectionHeader(title = "ADD PLAYER", suit = "♠")

            Spacer(modifier = Modifier.height(16.dp))

            // Live Chip-Style Avatar Preview
            Text(
                text = "AVATAR PREVIEW",
                style = MaterialTheme.typography.labelSmall,
                color = Gold.copy(alpha = 0.75f),
                letterSpacing = 1.5.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            PokerAvatar(
                avatarId = null,
                name = playerName.ifBlank { "?" },
                size = 76.dp
            )

            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = playerName,
                onValueChange = { 
                    playerName = it
                    if (error != null) error = null
                },
                label = { Text("Player Name", color = Cream.copy(alpha = 0.7f)) },
                placeholder = { Text("e.g. DANA", color = Cream.copy(alpha = 0.4f)) },
                singleLine = true,
                isError = error != null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Gold,
                    unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                    focusedTextColor = Cream,
                    unfocusedTextColor = Cream,
                    cursorColor = Gold,
                    focusedContainerColor = FeltBackground,
                    unfocusedContainerColor = FeltBackground
                )
            )
            if (error != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = error!!,
                    color = LoseRed,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.align(Alignment.Start)
                )
            }

            if (suggestions.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Previous players:",
                    style = MaterialTheme.typography.bodySmall,
                    color = Cream.copy(alpha = 0.7f),
                    modifier = Modifier.align(Alignment.Start)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    suggestions.forEach { name ->
                        SuggestionChip(
                            onClick = { playerName = name },
                            label = { Text(name, color = Cream) },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                containerColor = FeltBackground
                            ),
                            border = SuggestionChipDefaults.suggestionChipBorder(
                                enabled = true,
                                borderColor = Gold.copy(alpha = 0.4f)
                            )
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            GoldGradientButton(
                text = "ADD PLAYER",
                onClick = {
                    val trimmed = playerName.trim()
                    if (trimmed.isBlank()) {
                        error = "Player name is required"
                        return@GoldGradientButton
                    }
                    if (existingNames.any { it.equals(trimmed, ignoreCase = true) }) {
                        error = "This player is already in the table"
                        return@GoldGradientButton
                    }
                    onAddPlayer(trimmed.uppercase())
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BuyInBottomSheet(
    initialPlayer: Player? = null,
    availablePlayers: List<Player> = emptyList(),
    savedNames: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onConfirm: (targetPlayerId: String?, targetPlayerName: String, amount: Long, note: String?) -> Unit,
    viewModel: TableDetailViewModel
) {
    var selectedPlayer by remember(initialPlayer) { mutableStateOf(initialPlayer) }
    var playerNameInput by remember(initialPlayer) { mutableStateOf(initialPlayer?.name ?: "") }
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var playerBuyIns by remember { mutableStateOf(0L) }
    var playerExits by remember { mutableStateOf(0L) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    LaunchedEffect(selectedPlayer?.id) {
        val pId = selectedPlayer?.id
        if (pId != null) {
            playerBuyIns = viewModel.getPlayerTotalBuyIns(pId)
            playerExits = viewModel.getPlayerTotalExits(pId)
        } else {
            playerBuyIns = 0L
            playerExits = 0L
        }
    }

    val currentBal = playerBuyIns - playerExits

    val filteredSuggestions = remember(playerNameInput, availablePlayers, savedNames) {
        val seatedNames = availablePlayers.map { it.name }
        val allNames = (seatedNames + savedNames).distinct()
        if (playerNameInput.isBlank()) {
            availablePlayers.map { it.name }
        } else {
            allNames.filter {
                it.contains(playerNameInput, ignoreCase = true) && !it.equals(playerNameInput, ignoreCase = true)
            }.take(6)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FeltCard,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Gold) },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val titleText = if (selectedPlayer != null) {
                "ADD BUY-IN: ${selectedPlayer!!.name.uppercase()}"
            } else if (playerNameInput.isNotBlank()) {
                "ADD BUY-IN: ${playerNameInput.uppercase()}"
            } else {
                "RECORD BUY-IN"
            }
            SectionHeader(title = titleText, suit = "♠")

            Spacer(modifier = Modifier.height(12.dp))

            if (initialPlayer == null) {
                OutlinedTextField(
                    value = playerNameInput,
                    onValueChange = { input ->
                        playerNameInput = input
                        val match = availablePlayers.find { it.name.equals(input.trim(), ignoreCase = true) }
                        selectedPlayer = match
                        if (error != null) error = null
                    },
                    label = { Text("Player Name", color = Cream.copy(alpha = 0.7f)) },
                    placeholder = { Text("Enter name or pick below", color = Cream.copy(alpha = 0.4f)) },
                    singleLine = true,
                    isError = error != null && playerNameInput.isBlank(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Gold,
                        unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                        focusedTextColor = Cream,
                        unfocusedTextColor = Cream,
                        cursorColor = Gold,
                        focusedContainerColor = FeltBackground,
                        unfocusedContainerColor = FeltBackground
                    )
                )

                if (filteredSuggestions.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        filteredSuggestions.forEach { name ->
                            val isSeated = availablePlayers.any { it.name.equals(name, ignoreCase = true) }
                            SuggestionChip(
                                onClick = {
                                    playerNameInput = name
                                    selectedPlayer = availablePlayers.find { it.name.equals(name, ignoreCase = true) }
                                },
                                label = {
                                    Text(
                                        text = if (isSeated) name else "$name (new)",
                                        color = if (isSeated) Cream else Gold
                                    )
                                },
                                colors = SuggestionChipDefaults.suggestionChipColors(containerColor = FeltBackground),
                                border = SuggestionChipDefaults.suggestionChipBorder(
                                    enabled = true,
                                    borderColor = if (isSeated) Gold.copy(alpha = 0.4f) else Gold.copy(alpha = 0.7f)
                                )
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (selectedPlayer != null) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Gold.copy(alpha = 0.3f), RoundedCornerShape(14.dp)),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = FeltBackground)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "PLAYER",
                                style = MaterialTheme.typography.labelSmall,
                                color = Cream.copy(alpha = 0.6f)
                            )
                            Text(
                                text = selectedPlayer!!.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = Cream,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = "CURRENT BALANCE",
                                style = MaterialTheme.typography.labelSmall,
                                color = Cream.copy(alpha = 0.6f)
                            )
                            Text(
                                text = "$currentBal chips",
                                style = MaterialTheme.typography.titleMedium,
                                color = Gold,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            } else if (playerNameInput.isNotBlank()) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Gold.copy(alpha = 0.3f), RoundedCornerShape(14.dp)),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = FeltBackground)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PokerAvatar(avatarId = null, name = playerNameInput.trim(), size = 36.dp)
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(playerNameInput.trim(), color = Cream, fontWeight = FontWeight.Bold)
                            Text("New player • Will auto-seat at table", color = Gold, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "TOTAL BUY-IN",
                style = MaterialTheme.typography.labelSmall,
                color = Gold.copy(alpha = 0.75f),
                letterSpacing = 1.5.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (amount.isNotBlank()) "$amount CHIPS" else "0 CHIPS",
                style = MaterialTheme.typography.headlineMedium,
                color = Gold,
                fontWeight = FontWeight.ExtraBold
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "TAP CHIPS TO ADD",
                style = MaterialTheme.typography.labelSmall,
                color = Cream.copy(alpha = 0.6f),
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            ChipSelector(
                onAddAmount = { add ->
                    val current = amount.toLongOrNull() ?: 0L
                    amount = (current + add).toString()
                    if (error != null) error = null
                },
                onRemoveLast = {
                    val current = amount.toLongOrNull() ?: 0L
                    val updated = maxOf(0L, current - 100L)
                    amount = if (updated == 0L) "" else updated.toString()
                },
                onClear = {
                    amount = ""
                }
            )

            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = amount,
                onValueChange = { 
                    amount = it.filter { c -> c.isDigit() }
                    if (error != null) error = null
                },
                label = { Text("Custom Amount", color = Cream.copy(alpha = 0.7f)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = error != null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Gold,
                    unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                    focusedTextColor = Cream,
                    unfocusedTextColor = Cream,
                    cursorColor = Gold,
                    focusedContainerColor = FeltBackground,
                    unfocusedContainerColor = FeltBackground
                )
            )
            if (error != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = error!!,
                    color = LoseRed,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.align(Alignment.Start)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("Note (optional)", color = Cream.copy(alpha = 0.7f)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Gold,
                    unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                    focusedTextColor = Cream,
                    unfocusedTextColor = Cream,
                    cursorColor = Gold,
                    focusedContainerColor = FeltBackground,
                    unfocusedContainerColor = FeltBackground
                )
            )

            Spacer(modifier = Modifier.height(24.dp))

            GoldGradientButton(
                text = "CONFIRM BUY-IN",
                onClick = {
                    val targetName = (selectedPlayer?.name ?: playerNameInput).trim()
                    if (targetName.isBlank()) {
                        error = "Please enter or select a player name"
                        return@GoldGradientButton
                    }
                    val amountLong = amount.toLongOrNull()
                    if (amountLong == null || amountLong <= 0) {
                        error = "Amount must be greater than zero"
                        return@GoldGradientButton
                    }
                    onConfirm(selectedPlayer?.id, targetName, amountLong, note.ifBlank { null })
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExitBottomSheet(
    initialPlayer: Player? = null,
    availablePlayers: List<Player> = emptyList(),
    savedNames: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onConfirm: (targetPlayerId: String?, targetPlayerName: String, amount: Long, note: String?) -> Unit,
    viewModel: TableDetailViewModel
) {
    var selectedPlayer by remember(initialPlayer) { mutableStateOf(initialPlayer) }
    var playerNameInput by remember(initialPlayer) { mutableStateOf(initialPlayer?.name ?: "") }
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var playerBuyIns by remember { mutableStateOf(0L) }
    var playerExits by remember { mutableStateOf(0L) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    
    LaunchedEffect(selectedPlayer?.id) {
        val pId = selectedPlayer?.id
        if (pId != null) {
            playerBuyIns = viewModel.getPlayerTotalBuyIns(pId)
            playerExits = viewModel.getPlayerTotalExits(pId)
        } else {
            playerBuyIns = 0L
            playerExits = 0L
        }
    }
    
    val currentBal = playerBuyIns - playerExits
    val exitAmountNum = amount.toLongOrNull() ?: 0L
    val simulatedNet = (playerExits + exitAmountNum) - playerBuyIns

    val filteredSuggestions = remember(playerNameInput, availablePlayers, savedNames) {
        val seatedNames = availablePlayers.map { it.name }
        val allNames = (seatedNames + savedNames).distinct()
        if (playerNameInput.isBlank()) {
            availablePlayers.map { it.name }
        } else {
            allNames.filter {
                it.contains(playerNameInput, ignoreCase = true) && !it.equals(playerNameInput, ignoreCase = true)
            }.take(6)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FeltCard,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Gold) },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val titleText = if (selectedPlayer != null) {
                "RECORD EXIT: ${selectedPlayer!!.name.uppercase()}"
            } else if (playerNameInput.isNotBlank()) {
                "RECORD EXIT: ${playerNameInput.uppercase()}"
            } else {
                "RECORD EXIT"
            }
            SectionHeader(title = titleText, suit = "♠")

            Spacer(modifier = Modifier.height(12.dp))

            if (initialPlayer == null) {
                OutlinedTextField(
                    value = playerNameInput,
                    onValueChange = { input ->
                        playerNameInput = input
                        val match = availablePlayers.find { it.name.equals(input.trim(), ignoreCase = true) }
                        selectedPlayer = match
                        if (error != null) error = null
                    },
                    label = { Text("Player Name", color = Cream.copy(alpha = 0.7f)) },
                    placeholder = { Text("Enter name or pick below", color = Cream.copy(alpha = 0.4f)) },
                    singleLine = true,
                    isError = error != null && playerNameInput.isBlank(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Gold,
                        unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                        focusedTextColor = Cream,
                        unfocusedTextColor = Cream,
                        cursorColor = Gold,
                        focusedContainerColor = FeltBackground,
                        unfocusedContainerColor = FeltBackground
                    )
                )

                if (filteredSuggestions.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        filteredSuggestions.forEach { name ->
                            val isSeated = availablePlayers.any { it.name.equals(name, ignoreCase = true) }
                            SuggestionChip(
                                onClick = {
                                    playerNameInput = name
                                    selectedPlayer = availablePlayers.find { it.name.equals(name, ignoreCase = true) }
                                },
                                label = {
                                    Text(
                                        text = if (isSeated) name else "$name (new)",
                                        color = if (isSeated) Cream else Gold
                                    )
                                },
                                colors = SuggestionChipDefaults.suggestionChipColors(containerColor = FeltBackground),
                                border = SuggestionChipDefaults.suggestionChipBorder(
                                    enabled = true,
                                    borderColor = if (isSeated) Gold.copy(alpha = 0.4f) else Gold.copy(alpha = 0.7f)
                                )
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (selectedPlayer != null) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Gold.copy(alpha = 0.35f), RoundedCornerShape(14.dp)),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = FeltBackground)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Total Buy-ins: $playerBuyIns",
                                style = MaterialTheme.typography.bodySmall,
                                color = Cream.copy(alpha = 0.7f)
                            )
                            Text(
                                text = "Previous Exits: $playerExits",
                                style = MaterialTheme.typography.bodySmall,
                                color = Cream.copy(alpha = 0.7f)
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Current Chips: $currentBal",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Gold,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Net: ${if (simulatedNet >= 0) "+" else ""}$simulatedNet",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (simulatedNet >= 0) WinGreen else LoseRed,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            } else if (playerNameInput.isNotBlank()) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Gold.copy(alpha = 0.35f), RoundedCornerShape(14.dp)),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = FeltBackground)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PokerAvatar(avatarId = null, name = playerNameInput.trim(), size = 36.dp)
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(playerNameInput.trim(), color = Cream, fontWeight = FontWeight.Bold)
                            Text("New player • Will auto-seat & record exit", color = Gold, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "EXIT AMOUNT",
                style = MaterialTheme.typography.labelSmall,
                color = Gold.copy(alpha = 0.75f),
                letterSpacing = 1.5.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (amount.isNotBlank()) "$amount CHIPS" else "0 CHIPS",
                style = MaterialTheme.typography.headlineMedium,
                color = if (simulatedNet >= 0) WinGreen else LoseRed,
                fontWeight = FontWeight.ExtraBold
            )

            Spacer(modifier = Modifier.height(16.dp))

            ChipSelector(
                onAddAmount = { add ->
                    val current = amount.toLongOrNull() ?: 0L
                    amount = (current + add).toString()
                    if (error != null) error = null
                },
                onRemoveLast = {
                    val current = amount.toLongOrNull() ?: 0L
                    val updated = maxOf(0L, current - 100L)
                    amount = if (updated == 0L) "" else updated.toString()
                },
                onClear = {
                    amount = ""
                }
            )

            Spacer(modifier = Modifier.height(14.dp))

            OutlinedTextField(
                value = amount,
                onValueChange = { 
                    amount = it.filter { c -> c.isDigit() }
                    if (error != null) error = null
                },
                label = { Text("Exit Chip Amount", color = Cream.copy(alpha = 0.7f)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = error != null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Gold,
                    unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                    focusedTextColor = Cream,
                    unfocusedTextColor = Cream,
                    cursorColor = Gold,
                    focusedContainerColor = FeltBackground,
                    unfocusedContainerColor = FeltBackground
                )
            )
            if (error != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = error!!,
                    color = LoseRed,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.align(Alignment.Start)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("Note (optional)", color = Cream.copy(alpha = 0.7f)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Gold,
                    unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                    focusedTextColor = Cream,
                    unfocusedTextColor = Cream,
                    cursorColor = Gold,
                    focusedContainerColor = FeltBackground,
                    unfocusedContainerColor = FeltBackground
                )
            )

            Spacer(modifier = Modifier.height(24.dp))

            GoldGradientButton(
                text = "SAVE EXIT",
                onClick = {
                    val targetName = (selectedPlayer?.name ?: playerNameInput).trim()
                    if (targetName.isBlank()) {
                        error = "Please enter or select a player name"
                        return@GoldGradientButton
                    }
                    val amountLong = amount.toLongOrNull()
                    if (amountLong == null || amountLong < 0) {
                        error = "Amount must be zero or positive"
                        return@GoldGradientButton
                    }
                    onConfirm(selectedPlayer?.id, targetName, amountLong, note.ifBlank { null })
                }
            )
        }
    }
}

fun formatAmount(chips: Long, chipValue: Long?): String {
    return if (chipValue != null) {
        "$chips ($${chips * chipValue})"
    } else {
        "$chips"
    }
}

fun formatTimestamp(timestamp: Long): String {
    val sdf = java.text.SimpleDateFormat("MMM dd, yyyy HH:mm", java.util.Locale.getDefault())
    return sdf.format(java.util.Date(timestamp))
}

data class Settlement(
    val fromPlayer: String,
    val toPlayer: String,
    val amount: Long,
    val id: String = "",
    val isPaid: Boolean = false
)

@Composable
fun SettlementCard(
    settlements: List<Settlement>,
    chipValue: Long?,
    allExited: Boolean
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.5.dp,
                color = Gold.copy(alpha = 0.7f),
                shape = RoundedCornerShape(20.dp)
            )
            .animateContentSize(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = FeltCard
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Text(
                text = "Settlement Plan",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Bold
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            if (!allExited) {
                Text(
                    text = "Preview - becomes final when all players exit",
                    style = MaterialTheme.typography.bodySmall,
                    color = Amber80
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            
            if (settlements.isEmpty()) {
                Text(
                    text = "No debts. Everyone is settled!",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Green80
                )
            } else {
                settlements.forEach { settlement ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = settlement.fromPlayer,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Red80,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = " pays ",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = settlement.toPlayer,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Green80,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        
                        Text(
                            text = if (chipValue != null) {
                                "${settlement.amount} chips ($${settlement.amount * chipValue})"
                            } else {
                                "${settlement.amount} chips"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

fun calculateSettlement(playerResults: List<PlayerResult>): List<Settlement> {
    val debtors = mutableListOf<Pair<String, Long>>()
    val creditors = mutableListOf<Pair<String, Long>>()
    
    playerResults.forEach { result ->
        when {
            result.netResult < 0 -> debtors.add(Pair(result.player.name, -result.netResult))
            result.netResult > 0 -> creditors.add(Pair(result.player.name, result.netResult))
        }
    }
    
    val settlements = mutableListOf<Settlement>()
    
    var i = 0
    var j = 0
    
    while (i < debtors.size && j < creditors.size) {
        val debtor = debtors[i]
        val creditor = creditors[j]
        
        val amount = minOf(debtor.second, creditor.second)
        
        settlements.add(
            Settlement(
                fromPlayer = debtor.first,
                toPlayer = creditor.first,
                amount = amount
            )
        )
        
        debtors[i] = Pair(debtor.first, debtor.second - amount)
        creditors[j] = Pair(creditor.first, creditor.second - amount)
        
        if (debtors[i].second == 0L) i++
        if (creditors[j].second == 0L) j++
    }
    
    return settlements
}

fun buildShareResultsText(
    tableName: String,
    playerResults: List<PlayerResult>,
    settlements: List<Settlement>
): String {
    val sb = StringBuilder()
    sb.appendLine("🃏 $tableName")
    sb.appendLine("Players:")
    val sorted = playerResults.sortedByDescending { it.netResult }
    if (sorted.isEmpty()) {
        sb.appendLine("No players yet")
    } else {
        sorted.forEachIndexed { index, r ->
            val sign = if (r.netResult > 0) "+" else ""
            sb.appendLine("${index + 1}. ${r.player.name}: $sign${r.netResult}")
        }
    }
    sb.appendLine("Settlement:")
    if (settlements.isEmpty()) {
        sb.appendLine("All settled!")
    } else {
        settlements.forEach { s ->
            sb.appendLine("${s.fromPlayer} -> ${s.toPlayer}: ${s.amount}")
        }
    }
    return sb.toString().trimEnd()
}

fun buildShareText(

    tableName: String,
    playerResults: List<PlayerResult>,
    settlements: List<Settlement>,
    chipValue: Long?,
    totalBuyIns: Long,
    totalExits: Long,
    remainingBalance: Long
): String {
    val sb = StringBuilder()
    
    // Header
    sb.appendLine("🃏 $tableName - Results")
    sb.appendLine(java.text.SimpleDateFormat("MMM dd, yyyy", java.util.Locale.getDefault()).format(java.util.Date()))
    sb.appendLine("─────────────")
    
    // Player results
    playerResults.forEach { result ->
        val netText = when {
            result.netResult > 0 -> "+${result.netResult}"
            result.netResult < 0 -> "${result.netResult}"
            else -> "0"
        }
        val status = when {
            result.netResult > 0 -> "Creditor"
            result.netResult < 0 -> "Debtor"
            else -> "Break-even"
        }
        sb.appendLine("${result.player.name}: $netText ($status)")
    }
    
    sb.appendLine("─────────────")
    
    // Settlement plan
    if (settlements.isNotEmpty()) {
        sb.appendLine("Settlement Plan:")
        settlements.forEach { s ->
            val amountText = if (chipValue != null) {
                "${s.amount} chips ($${s.amount * chipValue})"
            } else {
                "${s.amount} chips"
            }
            sb.appendLine("${s.fromPlayer} pays ${s.toPlayer}: $amountText")
        }
        sb.appendLine("─────────────")
    }
    
    // Totals
    sb.appendLine("Total Buy-ins: $totalBuyIns")
    sb.appendLine("Total Exits: $totalExits")
    sb.appendLine("Remaining: $remainingBalance")
    
    return sb.toString()
}

fun shareText(context: android.content.Context, text: String) {
    val sendIntent = android.content.Intent().apply {
        action = android.content.Intent.ACTION_SEND
        putExtra(android.content.Intent.EXTRA_TEXT, text)
        type = "text/plain"
    }
    val shareIntent = android.content.Intent.createChooser(sendIntent, "Share results")
    context.startActivity(shareIntent)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloseTableBottomSheet(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = FeltCard,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Gold.copy(alpha = 0.6f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(LoseRed.copy(alpha = 0.15f), CircleShape)
                    .border(1.dp, LoseRed.copy(alpha = 0.4f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close Table",
                    tint = LoseRed,
                    modifier = Modifier.size(28.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "CLOSE TABLE",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Gold,
                letterSpacing = 1.5.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Are you sure you want to close this table? No new buy-in or exit transactions will be allowed.",
                style = MaterialTheme.typography.bodyMedium,
                color = Cream.copy(alpha = 0.85f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Gold.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = Cream
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Cancel", fontWeight = FontWeight.Bold)
                }

                Button(
                    onClick = onConfirm,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LoseRed,
                        contentColor = Color.White
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Close Table", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionActionBottomSheet(
    transaction: TransactionItem,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = FeltCard,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Gold.copy(alpha = 0.6f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp)
                .padding(bottom = 32.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "${transaction.playerName} (${transaction.type})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Cream
                    )
                    Text(
                        text = formatTimestamp(transaction.timestamp),
                        style = MaterialTheme.typography.bodySmall,
                        color = Cream.copy(alpha = 0.6f)
                    )
                }
                Text(
                    text = "${transaction.amount} chips",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (transaction.type == "Buy-in") Green80 else Amber80
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            ActionRow(
                icon = Icons.Default.Edit,
                label = "Edit ${transaction.type}",
                iconTint = Gold,
                onClick = {
                    onDismiss()
                    onEdit()
                }
            )

            Spacer(modifier = Modifier.height(8.dp))

            ActionRow(
                icon = Icons.Default.Delete,
                label = "Delete ${transaction.type}",
                iconTint = LoseRed,
                textColor = LoseRed,
                onClick = {
                    onDismiss()
                    onDelete()
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditTransactionBottomSheet(
    transaction: TransactionItem,
    viewModel: TableDetailViewModel,
    onDismiss: () -> Unit
) {
    val isBuyIn = transaction.type.equals("Buy-in", ignoreCase = true)
    var amount by remember(transaction.id) { mutableStateOf(transaction.amount.toString()) }
    var note by remember(transaction.id) { mutableStateOf(transaction.note ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val amountLong = amount.toLongOrNull() ?: 0L
    val isValid = if (isBuyIn) amountLong > 0L else amount.isNotBlank() && amountLong >= 0L
    val formattedAmount = remember(amount) {
        val parsed = amount.toLongOrNull()
        if (parsed != null) java.text.NumberFormat.getNumberInstance(java.util.Locale.US).format(parsed) else "0"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FeltCard,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Gold) },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            SectionHeader(
                title = if (isBuyIn) "EDIT BUY-IN" else "EDIT EXIT",
                suit = if (isBuyIn) "♠" else "♦"
            )

            Spacer(modifier = Modifier.height(12.dp))

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Gold.copy(alpha = 0.3f), RoundedCornerShape(14.dp)),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = FeltBackground)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "PLAYER",
                            color = Cream.copy(alpha = 0.6f),
                            style = MaterialTheme.typography.labelSmall
                        )
                        Text(
                            text = transaction.playerName,
                            color = Cream,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Surface(
                        color = (if (isBuyIn) Green80 else Amber80).copy(alpha = 0.16f),
                        shape = RoundedCornerShape(8.dp),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            (if (isBuyIn) Green80 else Amber80).copy(alpha = 0.45f)
                        )
                    ) {
                        Text(
                            text = if (isBuyIn) "BUY-IN" else "EXIT",
                            color = if (isBuyIn) Green80 else Amber80,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = if (isBuyIn) "TOTAL BUY-IN" else "TOTAL EXIT",
                style = MaterialTheme.typography.labelSmall,
                color = Gold.copy(alpha = 0.75f),
                letterSpacing = 1.5.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "$formattedAmount CHIPS",
                style = MaterialTheme.typography.headlineMedium,
                color = Gold,
                fontWeight = FontWeight.ExtraBold
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "TAP CHIPS TO ADD",
                style = MaterialTheme.typography.labelSmall,
                color = Cream.copy(alpha = 0.6f),
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            ChipSelector(
                onAddAmount = { add ->
                    val current = amount.toLongOrNull() ?: 0L
                    amount = (current + add).toString()
                    if (error != null) error = null
                },
                onRemoveLast = {
                    val current = amount.toLongOrNull() ?: 0L
                    val updated = maxOf(0L, current - 100L)
                    amount = if (updated == 0L) "" else updated.toString()
                },
                onClear = {
                    amount = ""
                }
            )

            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = amount,
                onValueChange = { input ->
                    amount = input.filter { it.isDigit() }
                    error = null
                },
                label = { Text("Custom Amount", color = Cream.copy(alpha = 0.7f)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                isError = error != null,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Cream,
                    unfocusedTextColor = Cream,
                    focusedBorderColor = Gold,
                    unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                    cursorColor = Gold,
                    focusedContainerColor = FeltBackground,
                    unfocusedContainerColor = FeltBackground
                ),
                modifier = Modifier.fillMaxWidth()
            )

            if (error != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = error!!,
                    color = LoseRed,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.align(Alignment.Start)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("Note (optional)", color = Cream.copy(alpha = 0.7f)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Cream,
                    unfocusedTextColor = Cream,
                    focusedBorderColor = Gold,
                    unfocusedBorderColor = Gold.copy(alpha = 0.4f),
                    cursorColor = Gold,
                    focusedContainerColor = FeltBackground,
                    unfocusedContainerColor = FeltBackground
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(24.dp))

            GoldGradientButton(
                text = "SAVE CHANGES",
                onClick = {
                    if (!isValid) {
                        error = if (isBuyIn) "Amount must be greater than zero" else "Amount must be zero or greater"
                        return@GoldGradientButton
                    }

                    if (isBuyIn) {
                        viewModel.updateBuyIn(
                            BuyIn(
                                id = transaction.id,
                                tableId = transaction.tableId,
                                playerId = transaction.playerId,
                                amount = amountLong,
                                note = note.ifBlank { null },
                                createdAt = transaction.timestamp
                            )
                        )
                    } else {
                        viewModel.updateExitRecord(
                            ExitRecord(
                                id = transaction.id,
                                tableId = transaction.tableId,
                                playerId = transaction.playerId,
                                amount = amountLong,
                                note = note.ifBlank { null },
                                createdAt = transaction.timestamp
                            )
                        )
                    }
                    onDismiss()
                }
            )

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Gold.copy(alpha = 0.45f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Cream),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Cancel", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeleteTransactionBottomSheet(
    transaction: TransactionItem,
    viewModel: TableDetailViewModel,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = FeltCard,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Gold.copy(alpha = 0.6f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(LoseRed.copy(alpha = 0.15f), CircleShape)
                    .border(1.dp, LoseRed.copy(alpha = 0.4f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "Delete",
                    tint = LoseRed,
                    modifier = Modifier.size(28.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "DELETE ${transaction.type.uppercase()}?",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = LoseRed,
                letterSpacing = 1.5.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Are you sure you want to delete this ${transaction.type.lowercase()} of ${transaction.amount} chips for ${transaction.playerName}?",
                style = MaterialTheme.typography.bodyMedium,
                color = Cream.copy(alpha = 0.85f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = formatTimestamp(transaction.timestamp),
                style = MaterialTheme.typography.bodySmall,
                color = Cream.copy(alpha = 0.5f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Gold.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = Cream
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Cancel", fontWeight = FontWeight.Bold)
                }

                Button(
                    onClick = {
                        if (transaction.type == "Buy-in") {
                            viewModel.deleteBuyIn(
                                BuyIn(
                                    id = transaction.id,
                                    tableId = transaction.tableId,
                                    playerId = transaction.playerId,
                                    amount = transaction.amount,
                                    note = transaction.note,
                                    createdAt = transaction.timestamp
                                )
                            )
                        } else {
                            viewModel.deleteExitRecord(
                                ExitRecord(
                                    id = transaction.id,
                                    tableId = transaction.tableId,
                                    playerId = transaction.playerId,
                                    amount = transaction.amount,
                                    note = transaction.note,
                                    createdAt = transaction.timestamp
                                ),
                                transaction.playerId
                            )
                        }
                        onDismiss()
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LoseRed,
                        contentColor = Color.White
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Delete", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun TabButton(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .border(
                width = 1.dp,
                color = if (selected) Gold else Gold.copy(alpha = 0.3f),
                shape = RoundedCornerShape(12.dp)
            )
            .background(
                color = if (selected) Gold.copy(alpha = 0.3f) else Color.Transparent,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (selected) Gold else Cream.copy(alpha = 0.7f),
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            letterSpacing = 1.sp,
            style = MaterialTheme.typography.labelLarge,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}
