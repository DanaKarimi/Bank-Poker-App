package com.bankpoker.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bankpoker.app.data.sync.NetworkMonitor
import com.bankpoker.app.ui.theme.Amber80
import com.bankpoker.app.ui.theme.Cream
import com.bankpoker.app.ui.theme.FeltCard
import com.bankpoker.app.ui.theme.Gold

/**
 * Compact live Offline & Sync status pill for HomeScreen, GroupDetailScreen, and TableDetailScreen.
 */
@Composable
fun OfflineSyncBanner(
    modifier: Modifier = Modifier,
    forceOffline: Boolean = false
) {
    val isOnline by NetworkMonitor.isOnline.collectAsState()
    val isSyncing by NetworkMonitor.isSyncing.collectAsState()
    val pendingCount by NetworkMonitor.pendingCount.collectAsState()

    val effectiveOffline = !isOnline || forceOffline
    if (!effectiveOffline && !isSyncing && pendingCount == 0) return

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = if (isSyncing) FeltCard else Color(0xFF2D220E),
        border = BorderStroke(1.dp, if (isSyncing) Gold.copy(alpha = 0.6f) else Amber80.copy(alpha = 0.7f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                if (isSyncing) {
                    CircularProgressIndicator(
                        color = Gold,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Syncing $pendingCount change${if (pendingCount == 1) "" else "s"}...",
                        color = Gold,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                } else if (effectiveOffline) {
                    val suffix = if (pendingCount > 0) " • $pendingCount unsynced" else ""
                    Text(
                        text = "Offline Mode$suffix",
                        color = Amber80,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                } else {
                    Text(
                        text = "$pendingCount unsynced change${if (pendingCount == 1) "" else "s"}",
                        color = Amber80,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            if (!isSyncing && pendingCount > 0 && isOnline) {
                TextButton(
                    onClick = { NetworkMonitor.triggerSync() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(28.dp)
                ) {
                    Text(
                        text = "Retry Sync",
                        color = Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }
    }
}
