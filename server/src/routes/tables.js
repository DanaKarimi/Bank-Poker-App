const express = require('express');
const router = express.Router();
const crypto = require('crypto');
const { run, get, all } = require('../database/db');
const { authenticateToken } = require('../middleware/auth');
const { idempotencyGuard } = require('../middleware/idempotency');
const { generateInviteCode } = require('../utils/helpers');
const { emitToTable, emitToGroup } = require('../socket');
const { sendNotification } = require('../services/notifications');

/**
 * Check if user has permission to administer a table:
 * Table creator, group owner, or SUPER_ADMIN.
 */
async function canManageTable(userId, role, table) {
    if (role === 'SUPER_ADMIN') return true;
    if (table.creator_user_id && table.creator_user_id === userId) return true;
    if (table.group_id) {
        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [table.group_id, table.group_id]);
        if (group && (group.owner_user_id === userId || group.created_by === userId)) return true;
        const membership = await get('SELECT * FROM group_members WHERE user_id = ? AND (group_id = ? OR group_id = ?)', [userId, table.group_id, group ? group.id : table.group_id]);
        if (membership && (membership.role === 'ADMIN' || membership.role === 'SUPER_ADMIN')) return true;
    }
    return false;
}

/**
 * Generate a unique 6-character table code
 */
async function generateUniqueTableCode() {
    let code = generateInviteCode();
    let attempts = 0;
    while (attempts < 20) {
        const existing = await get('SELECT id FROM tables WHERE UPPER(TRIM(code)) = ?', [code]);
        if (!existing) return code;
        code = generateInviteCode();
        attempts++;
    }
    return code;
}

/**
 * POST /api/tables/quick
 * Create a Quick Table (group_id is NULL, code is NULL until published)
 */
router.post('/quick', authenticateToken, idempotencyGuard, async (req, res) => {
    try {
        const { name, chipValue, entryFee } = req.body;
        const userId = req.user.id;

        if (!name || !name.trim()) {
            return res.status(400).json({ error: 'Table name is required' });
        }

        const tableId = crypto.randomUUID();
        const now = Date.now();
        const rawChipValue = chipValue != null ? chipValue : (req.body.default_buy_in != null ? req.body.default_buy_in : req.body.defaultBuyIn);
        const numChipValue = rawChipValue != null && !isNaN(Number(rawChipValue)) ? Number(rawChipValue) : null;
        const numEntryFee = entryFee != null && !isNaN(Number(entryFee)) ? Number(entryFee) : null;
        const hasEntryFee = numEntryFee != null && numEntryFee > 0 ? 1 : 0;

        // Insert quick table with group_id = NULL and code = NULL
        await run(
            `INSERT INTO tables (id, group_id, creator_user_id, name, code, chip_value, status, created_at, closed_at, published_at, has_entry_fee, entry_fee, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, NULL, ?, ?, NULL, ?, 'ACTIVE', ?, NULL, NULL, ?, ?, ?, ?, 1, 0)`,
            [tableId, userId, name.trim(), numChipValue, now, hasEntryFee, numEntryFee, tableId, now]
        );

        // Add initial players if provided
        let namesToProcess = [];
        if (Array.isArray(req.body.playerNames)) {
            namesToProcess = req.body.playerNames;
        } else if (Array.isArray(req.body.players)) {
            namesToProcess = req.body.players;
        } else if (typeof req.body.playerNames === 'string') {
            namesToProcess = req.body.playerNames.split(/[,\n]+/).map(s => s.trim()).filter(Boolean);
        } else if (req.body.playerName) {
            namesToProcess = [req.body.playerName];
        } else if (req.body.player_name) {
            namesToProcess = [req.body.player_name];
        }

        const createdPlayers = [];
        for (const p of namesToProcess) {
            const pName = typeof p === 'string' ? p.trim() : (p?.name || p?.playerName || '').trim();
            if (pName) {
                const pId = crypto.randomUUID();
                const pUserId = (p?.userId || p?.user_id) || (pName.toLowerCase() === req.user.username?.toLowerCase() ? userId : null);
                await run(
                    `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
                    [pId, tableId, pUserId, pName, now, pId, now]
                );
                createdPlayers.push({ id: pId, name: pName, userId: pUserId });
            }
        }

        return res.status(201).json({
            message: 'Quick table created successfully',
            tableId,
            table: {
                id: tableId,
                groupId: null,
                name: name.trim(),
                code: null, // Code remains NULL and hidden until published
                chip_value: numChipValue,
                chipValue: numChipValue,
                has_entry_fee: Boolean(hasEntryFee),
                entry_fee: numEntryFee,
                status: 'ACTIVE',
                creator_user_id: userId,
                creatorUserId: userId,
                host_id: userId,
                hostId: userId,
                isHost: true,
                isQuickTable: true,
                created_at: now,
                published_at: null,
                players: createdPlayers
            }
        });
    } catch (error) {
        console.error('Error creating quick table:', error);
        return res.status(500).json({ error: 'Failed to create quick table' });
    }
});

/**
 * POST /api/tables/:id/publish
 * Assigns unique 6-character code and sets published_at (activates online sharing)
 */
router.post('/:id/publish', authenticateToken, async (req, res) => {
    try {
        const tableId = req.params.id;
        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to publish this table' });
        }

        const now = Date.now();
        let code = table.code;
        if (!code) {
            code = await generateUniqueTableCode();
        }

        await run(
            `UPDATE tables 
             SET code = ?, published_at = COALESCE(published_at, ?), updated_at = ? 
             WHERE id = ?`,
            [code, now, now, resolvedTableId]
        );

        const publishedData = { tableId, code, publishedAt: table.published_at || now };
        emitToTable(tableId, 'table_published', publishedData);
        if (table.group_id) {
            emitToGroup(table.group_id, 'table_published', publishedData);
        }

        return res.json({
            message: 'Table published successfully',
            tableId,
            code,
            published_at: table.published_at || now
        });
    } catch (error) {
        console.error('Error publishing table:', error);
        return res.status(500).json({ error: 'Failed to publish table' });
    }
});

/**
 * GET /api/tables/by-code/:code
 * Fetch table information by table code
 */
router.get('/by-code/:code', async (req, res) => {
    try {
        const cleanCode = req.params.code.trim().toUpperCase();
        const table = await get(
            `SELECT t.*, g.name as group_name, u.username as creator_username, u.display_name as creator_display_name, u.avatar_id as creator_avatar_id
             FROM tables t
             LEFT JOIN groups g ON t.group_id = g.id
             LEFT JOIN users u ON t.creator_user_id = u.id
             WHERE UPPER(TRIM(t.code)) = ? AND t.is_deleted = 0`,
            [cleanCode]
        );

        if (!table) {
            return res.status(404).json({ error: 'Table not found for code' });
        }

        const playerCountRow = await get('SELECT COUNT(*) as count FROM players WHERE table_id = ? AND is_deleted = 0', [table.id]);

        return res.json({
            table: {
                id: table.id,
                groupId: table.group_id,
                groupName: table.group_name || null,
                name: table.name,
                code: table.code,
                status: table.status,
                chipValue: table.chip_value,
                hasEntryFee: Boolean(table.has_entry_fee),
                entryFee: table.entry_fee,
                isQuickTable: !table.group_id,
                playerCount: playerCountRow?.count || 0,
                creator: table.creator_user_id ? {
                    id: table.creator_user_id,
                    username: table.creator_username,
                    displayName: table.creator_display_name || table.creator_username,
                    avatarId: table.creator_avatar_id || 'avatar_1'
                } : null,
                createdAt: table.created_at,
                publishedAt: table.published_at
            }
        });
    } catch (err) {
        console.error('Error fetching table by code:', err);
        return res.status(500).json({ error: 'Failed to fetch table by code' });
    }
});

/**
 * POST /api/tables/create & POST /api/tables
 * Create a new table inside a group with member player IDs and manual new player names
 */
const handleCreateTable = async (req, res) => {
    try {
        const { groupId, name, chipValue, entryFee, memberPlayerIds = [], newPlayerNames = [] } = req.body;
        const userId = req.user.id;

        if (!name || !name.trim()) {
            return res.status(400).json({ error: 'Table name is required' });
        }

        if (!groupId) {
            return res.status(400).json({ error: 'groupId is required' });
        }

        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        // Verify membership or super admin
        const member = await get('SELECT * FROM group_members WHERE user_id = ? AND group_id = ?', [userId, groupId]);
        if (!member && group.owner_user_id !== userId && req.user.role !== 'SUPER_ADMIN') {
            return res.status(403).json({ error: 'Must be a group member to create a table' });
        }

        const tableId = crypto.randomUUID();
        const now = Date.now();
        const numChipValue = chipValue != null && !isNaN(Number(chipValue)) ? Number(chipValue) : null;
        const numEntryFee = entryFee != null && !isNaN(Number(entryFee)) ? Number(entryFee) : null;
        const hasEntryFee = numEntryFee != null && numEntryFee > 0 ? 1 : 0;
        const code = await generateUniqueTableCode();

        await run(
            `INSERT INTO tables (id, group_id, creator_user_id, name, code, chip_value, status, created_at, closed_at, published_at, has_entry_fee, entry_fee, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', ?, NULL, ?, ?, ?, ?, ?, 1, 0)`,
            [tableId, groupId, userId, name.trim(), code, numChipValue, now, now, hasEntryFee, numEntryFee, tableId, now]
        );

        // Add selected group members
        const createdPlayers = [];
        if (Array.isArray(memberPlayerIds)) {
            for (const mId of memberPlayerIds) {
                const sourcePlayer = await get('SELECT name, user_id FROM players WHERE id = ?', [mId]);
                if (sourcePlayer) {
                    const pId = crypto.randomUUID();
                    await run(
                        `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
                         VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
                        [pId, tableId, sourcePlayer.user_id || null, sourcePlayer.name, now, pId, now]
                    );
                    createdPlayers.push({ id: pId, name: sourcePlayer.name, userId: sourcePlayer.user_id });

                    if (hasEntryFee && numEntryFee > 0 && groupId) {
                        const efId = crypto.randomUUID();
                        await run(
                            `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                             VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 1, 0)`,
                            [efId, groupId, tableId, name.trim(), sourcePlayer.name, numEntryFee, now, efId, now]
                        );
                    }
                }
            }
        }

        // Add manual new players
        if (Array.isArray(newPlayerNames)) {
            for (const pName of newPlayerNames) {
                if (pName && pName.trim()) {
                    const pId = crypto.randomUUID();
                    await run(
                        `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
                         VALUES (?, ?, NULL, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
                        [pId, tableId, pName.trim(), now, pId, now]
                    );
                    createdPlayers.push({ id: pId, name: pName.trim(), userId: null });

                    if (hasEntryFee && numEntryFee > 0 && groupId) {
                        const efId = crypto.randomUUID();
                        await run(
                            `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                             VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 1, 0)`,
                            [efId, groupId, tableId, name.trim(), pName.trim(), numEntryFee, now, efId, now]
                        );
                    }
                }
            }
        }

        const tablePayload = {
            id: tableId,
            groupId,
            name: name.trim(),
            code,
            chip_value: numChipValue,
            has_entry_fee: Boolean(hasEntryFee),
            entry_fee: numEntryFee,
            status: 'ACTIVE',
            created_at: now,
            published_at: now,
            playerCount: createdPlayers.length
        };

        // Realtime notification & event
        emitToGroup(groupId, 'table_created', tablePayload);

        // Notify other group members
        const groupMembers = await all('SELECT user_id FROM group_members WHERE group_id = ? AND user_id != ?', [groupId, userId]);
        for (const gm of groupMembers) {
            sendNotification(gm.user_id, {
                type: 'table_created',
                title: 'New Table Created',
                message: `Table "${name.trim()}" was created in ${group.name}.`,
                targetId: tableId,
                targetType: 'TABLE',
                data: { groupId, tableId }
            }).catch(() => {});
        }

        return res.status(201).json({
            message: 'Table created successfully',
            tableId,
            id: tableId,
            code,
            table: tablePayload,
            players: createdPlayers
        });
    } catch (error) {
        console.error('Error creating table in group:', error);
        return res.status(500).json({ error: 'Failed to create table' });
    }
};

router.post('/create', authenticateToken, idempotencyGuard, handleCreateTable);
router.post('/', authenticateToken, idempotencyGuard, handleCreateTable);

/**
 * DELETE /api/tables/:tableId/players/:playerId
 * Delete player: only table creator / group owner / SUPER_ADMIN AND only if player has ZERO buy-ins;
 * else 400 "This player has buy-ins and cannot be deleted"
 */
router.delete('/:tableId/players/:playerId', authenticateToken, idempotencyGuard, async (req, res) => {
    try {
        const { tableId, playerId } = req.params;

        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        if (table.status === 'CLOSED' || table.is_active === 0) {
            return res.status(400).json({ error: 'Table is closed. Deleting players is forbidden.' });
        }

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to delete player' });
        }

        const player = await get('SELECT * FROM players WHERE id = ? AND table_id = ? AND is_deleted = 0', [playerId, resolvedTableId]);
        if (!player) {
            return res.status(404).json({ error: 'Player not found on this table' });
        }

        // Check if player has any buy-ins
        const buyInCountRow = await get(
            'SELECT COUNT(*) as cnt FROM buy_ins WHERE player_id = ? AND table_id = ? AND is_deleted = 0',
            [playerId, resolvedTableId]
        );

        if (buyInCountRow && buyInCountRow.cnt > 0) {
            return res.status(400).json({ error: 'This player has buy-ins and cannot be deleted' });
        }

        // Delete player safely
        await run('DELETE FROM players WHERE id = ?', [playerId]);

        const deletePayload = { tableId, playerId, playerName: player.name };
        emitToTable(tableId, 'player_deleted', deletePayload);
        if (table.group_id) {
            emitToGroup(table.group_id, 'player_deleted', deletePayload);
        }

        return res.json({ message: 'Player deleted successfully', playerId });
    } catch (err) {
        console.error('Error deleting player:', err);
        return res.status(500).json({ error: 'Failed to delete player' });
    }
});

/**
/**
 * POST /api/tables/:id/players
 * Table creator or group owner manually adds player to table
 */
router.post('/:id/players', authenticateToken, idempotencyGuard, async (req, res) => {
    try {
        const tableId = req.params.id;
        const { name, playerName, player_name, userId, user_id } = req.body;
        const chosenName = (name || playerName || player_name || '').trim();

        if (!chosenName) {
            return res.status(400).json({ error: 'Player name is required' });
        }

        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        if (table.status === 'CLOSED' || table.is_active === 0) {
            return res.status(400).json({ error: 'Table is closed. Adding players is forbidden.' });
        }

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to add player' });
        }

        // Check if player with this name already exists in this table
        const existing = await get(
            'SELECT * FROM players WHERE table_id = ? AND LOWER(TRIM(name)) = LOWER(TRIM(?)) AND is_deleted = 0',
            [resolvedTableId, chosenName]
        );

        if (existing) {
            const now = Date.now();
            if (existing.status !== 'ACTIVE') {
                await run('UPDATE players SET status = "ACTIVE", updated_at = ? WHERE id = ?', [now, existing.id]);
                existing.status = 'ACTIVE';
            }
            return res.status(200).json({
                message: 'Player already seated in this table',
                player: {
                    id: existing.id,
                    tableId: resolvedTableId,
                    userId: existing.user_id,
                    name: existing.name,
                    status: existing.status,
                    createdAt: existing.created_at
                }
            });
        }

        const playerId = crypto.randomUUID();
        const now = Date.now();

        await run(
            `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
            [playerId, resolvedTableId, userId || null, chosenName, now, playerId, now]
        );

        if (table.group_id && (table.has_entry_fee === 1 || table.has_entry_fee === true || (table.entry_fee && Number(table.entry_fee) > 0))) {
            let efUserId = userId || null;
            let efCanonicalName = chosenName;
            if (efUserId) {
                const uRow = await get('SELECT username, display_name FROM users WHERE id = ?', [efUserId]);
                if (uRow) {
                    efCanonicalName = (uRow.display_name && uRow.display_name.trim()) || uRow.username || chosenName;
                }
            }
            const existingEf = efUserId
                ? await get(
                    `SELECT id FROM entry_fee_records 
                     WHERE (table_id = ? OR table_id = ?)
                       AND (user_id = ? OR UPPER(TRIM(player_name)) = UPPER(TRIM(?)))
                       AND is_deleted = 0`,
                    [resolvedTableId, tableId, efUserId, efCanonicalName]
                )
                : await get(
                    `SELECT id FROM entry_fee_records 
                     WHERE (table_id = ? OR table_id = ?) AND UPPER(TRIM(player_name)) = UPPER(TRIM(?)) AND is_deleted = 0`,
                    [resolvedTableId, tableId, efCanonicalName]
                );
            if (!existingEf) {
                const efId = crypto.randomUUID();
                await run(
                    `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, user_id, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 1, 0)`,
                    [efId, table.group_id, resolvedTableId, table.name, efUserId, efCanonicalName, Number(table.entry_fee) || 0, now, efId, now]
                );
            } else if (efUserId) {
                await run(
                    `UPDATE entry_fee_records SET user_id = COALESCE(user_id, ?), player_name = ?, updated_at = ? WHERE id = ?`,
                    [efUserId, efCanonicalName, now, existingEf.id]
                );
            }
        }

        const newPlayer = {
            id: playerId,
            tableId: resolvedTableId,
            userId: userId || null,
            name: chosenName,
            status: 'ACTIVE',
            totalBuyIns: 0,
            totalExits: 0,
            balance: 0,
            createdAt: now
        };

        emitToTable(resolvedTableId, 'player_added', newPlayer);
        if (table.group_id) {
            emitToGroup(table.group_id, 'player_added', newPlayer);
        }

        return res.status(201).json({
            message: 'Player added successfully',
            player: newPlayer
        });
    } catch (err) {
        console.error('Error adding player:', err);
        return res.status(500).json({ error: 'Failed to add player' });
    }
});

/**
 * POST /api/tables/:id/buy-ins and /buyins
 * Manual buy-in with auto-seat capability
 */
const handleRecordBuyIn = async (req, res) => {
    try {
        const tableId = req.params.id;
        const { playerId, player_id, userId, user_id, username, name, playerName, player_name, amount, note } = req.body;

        const numAmount = Number(amount);
        if (isNaN(numAmount) || numAmount <= 0) {
            return res.status(400).json({ error: 'amount must be a positive number' });
        }

        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        if (table.status === 'CLOSED' || table.is_active === 0) {
            return res.status(400).json({ error: 'Table is closed. Recording transactions is forbidden.' });
        }

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to record buy-in' });
        }

        const targetPlayerId = playerId || player_id;
        const targetUserId = userId || user_id;
        const targetName = (name || playerName || player_name || username || '').trim();

        let player = null;
        if (targetPlayerId) {
            player = await get('SELECT * FROM players WHERE id = ? AND table_id = ? AND is_deleted = 0', [targetPlayerId, resolvedTableId]);
        }
        if (!player && targetUserId) {
            player = await get('SELECT * FROM players WHERE user_id = ? AND table_id = ? AND is_deleted = 0', [targetUserId, resolvedTableId]);
        }
        if (!player && targetName) {
            player = await get('SELECT * FROM players WHERE LOWER(TRIM(name)) = LOWER(TRIM(?)) AND table_id = ? AND is_deleted = 0', [targetName, resolvedTableId]);
        }

        const now = Date.now();

        // AUTO-SEAT: if player not seated and name provided, seat them with ACTIVE status
        if (!player) {
            if (!targetName) {
                return res.status(404).json({ error: 'Player not found in this table, and no name provided to auto-seat' });
            }

            const newPlayerId = crypto.randomUUID();
            await run(
                `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
                 VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
                [newPlayerId, resolvedTableId, targetUserId || null, targetName, now, newPlayerId, now]
            );

            if (table.group_id && (table.has_entry_fee === 1 || table.has_entry_fee === true || (table.entry_fee && Number(table.entry_fee) > 0))) {
                let efUserId = targetUserId || null;
                let efCanonicalName = targetName;
                if (efUserId) {
                    const uRow = await get('SELECT username, display_name FROM users WHERE id = ?', [efUserId]);
                    if (uRow) {
                        efCanonicalName = (uRow.display_name && uRow.display_name.trim()) || uRow.username || targetName;
                    }
                }
                const existingEf = efUserId
                    ? await get(
                        `SELECT id FROM entry_fee_records 
                         WHERE (table_id = ? OR table_id = ?)
                           AND (user_id = ? OR UPPER(TRIM(player_name)) = UPPER(TRIM(?)))
                           AND is_deleted = 0`,
                        [resolvedTableId, tableId, efUserId, efCanonicalName]
                    )
                    : await get(
                        `SELECT id FROM entry_fee_records 
                         WHERE (table_id = ? OR table_id = ?) AND UPPER(TRIM(player_name)) = UPPER(TRIM(?)) AND is_deleted = 0`,
                        [resolvedTableId, tableId, efCanonicalName]
                    );
                if (!existingEf) {
                    const efId = crypto.randomUUID();
                    await run(
                        `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, user_id, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                         VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 1, 0)`,
                        [efId, table.group_id, resolvedTableId, table.name, efUserId, efCanonicalName, Number(table.entry_fee) || 0, now, efId, now]
                    );
                } else if (efUserId) {
                    await run(
                        `UPDATE entry_fee_records SET user_id = COALESCE(user_id, ?), player_name = ?, updated_at = ? WHERE id = ?`,
                        [efUserId, efCanonicalName, now, existingEf.id]
                    );
                }
            }

            player = {
                id: newPlayerId,
                table_id: resolvedTableId,
                user_id: targetUserId || null,
                name: targetName,
                status: 'ACTIVE',
                created_at: now
            };

            const newPlayerPayload = {
                id: newPlayerId,
                tableId: resolvedTableId,
                userId: targetUserId || null,
                name: targetName,
                status: 'ACTIVE',
                totalBuyIns: 0,
                totalExits: 0,
                balance: 0,
                createdAt: now
            };

            emitToTable(resolvedTableId, 'player_added', newPlayerPayload);
            if (table.group_id) {
                emitToGroup(table.group_id, 'player_added', newPlayerPayload);
            }
        } else if (player.status === 'EXITED') {
            await run('UPDATE players SET status = "ACTIVE", updated_at = ? WHERE id = ?', [now, player.id]);
            player.status = 'ACTIVE';
        }

        const buyInId = crypto.randomUUID();
        await run(
            `INSERT INTO buy_ins (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
            [buyInId, resolvedTableId, player.id, numAmount, note || null, req.user.id, now, buyInId, now]
        );

        const eventData = {
            buyInId,
            tableId: resolvedTableId,
            playerId: player.id,
            playerName: player.name,
            amount: numAmount,
            timestamp: now
        };

        emitToTable(resolvedTableId, 'buyin_recorded', eventData);
        if (table.group_id) {
            emitToGroup(table.group_id, 'buyin_recorded', eventData);
        }

        return res.status(201).json({
            message: 'Buy-in recorded',
            buyInId,
            playerId: player.id,
            playerName: player.name,
            amount: numAmount
        });
    } catch (err) {
        console.error('Error recording buy-in:', err);
        return res.status(500).json({ error: 'Failed to record buy-in' });
    }
};

/**
 * PUT /api/tables/:id/buy-ins/:buyInId
 * Update an existing buy-in record (amount, note)
 */
const handleUpdateBuyIn = async (req, res) => {
    try {
        const tableId = req.params.id;
        const buyInId = req.params.buyInId;
        const { amount, note } = req.body;

        const numAmount = Number(amount);
        if (isNaN(numAmount) || numAmount < 0) {
            return res.status(400).json({ error: 'amount must be zero or a positive number' });
        }

        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        if (table.status === 'CLOSED' || table.is_active === 0) {
            return res.status(400).json({ error: 'Table is closed. Editing transactions is forbidden.' });
        }

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to edit buy-in' });
        }

        const buyInRecord = await get(
            'SELECT * FROM buy_ins WHERE (id = ? OR server_id = ?) AND (table_id = ? OR table_id = ?) AND is_deleted = 0',
            [buyInId, buyInId, resolvedTableId, tableId]
        );
        if (!buyInRecord) {
            return res.status(404).json({ error: 'Buy-in record not found' });
        }

        const now = Date.now();
        const updatedNote = note !== undefined ? (note ? String(note).trim() : null) : buyInRecord.note;

        await run(
            `UPDATE buy_ins 
             SET amount = ?, note = ?, updated_at = ? 
             WHERE id = ?`,
            [numAmount, updatedNote, now, buyInRecord.id]
        );

        const player = await get('SELECT * FROM players WHERE id = ?', [buyInRecord.player_id]);

        const eventData = {
            buyInId: buyInRecord.id,
            tableId: resolvedTableId,
            playerId: buyInRecord.player_id,
            playerName: player ? player.name : null,
            amount: numAmount,
            note: updatedNote,
            timestamp: buyInRecord.created_at,
            updatedAt: now
        };

        emitToTable(resolvedTableId, 'buyin_updated', eventData);
        emitToTable(resolvedTableId, 'table_updated', { tableId: resolvedTableId });
        if (table.group_id) {
            emitToGroup(table.group_id, 'buyin_updated', eventData);
            emitToGroup(table.group_id, 'table_updated', { tableId: resolvedTableId });
            emitToGroup(table.group_id, 'settlement_done', { groupId: table.group_id });
        }

        return res.status(200).json({
            message: 'Buy-in updated',
            buyInId: buyInRecord.id,
            tableId: resolvedTableId,
            playerId: buyInRecord.player_id,
            amount: numAmount,
            note: updatedNote,
            updatedAt: now
        });
    } catch (err) {
        console.error('Error updating buy-in:', err);
        return res.status(500).json({ error: 'Failed to update buy-in' });
    }
};

router.post('/:id/buy-ins', authenticateToken, idempotencyGuard, handleRecordBuyIn);
router.post('/:id/buyins', authenticateToken, idempotencyGuard, handleRecordBuyIn);
router.post('/:id/buy-in-direct', authenticateToken, idempotencyGuard, handleRecordBuyIn);
router.put('/:id/buy-ins/:buyInId', authenticateToken, idempotencyGuard, handleUpdateBuyIn);
router.put('/:id/buyins/:buyInId', authenticateToken, idempotencyGuard, handleUpdateBuyIn);

/**
 * POST /api/tables/:id/exits
 * Manual exit with auto-seat capability
 */
const handleRecordExit = async (req, res) => {
    try {
        const tableId = req.params.id;
        const { playerId, player_id, userId, user_id, username, name, playerName, player_name, amount, note } = req.body;

        const numAmount = Number(amount);
        if (isNaN(numAmount) || numAmount < 0) {
            return res.status(400).json({ error: 'amount must be zero or a positive number' });
        }

        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        if (table.status === 'CLOSED' || table.is_active === 0) {
            return res.status(400).json({ error: 'Table is closed. Recording transactions is forbidden.' });
        }

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to record exit' });
        }

        const targetPlayerId = playerId || player_id;
        const targetUserId = userId || user_id;
        const targetName = (name || playerName || player_name || username || '').trim();

        let player = null;
        if (targetPlayerId) {
            player = await get('SELECT * FROM players WHERE id = ? AND table_id = ? AND is_deleted = 0', [targetPlayerId, resolvedTableId]);
        }
        if (!player && targetUserId) {
            player = await get('SELECT * FROM players WHERE user_id = ? AND table_id = ? AND is_deleted = 0', [targetUserId, resolvedTableId]);
        }
        if (!player && targetName) {
            player = await get('SELECT * FROM players WHERE LOWER(TRIM(name)) = LOWER(TRIM(?)) AND table_id = ? AND is_deleted = 0', [targetName, resolvedTableId]);
        }

        const now = Date.now();

        // AUTO-SEAT: if player not seated and name provided, seat them with EXITED status
        if (!player) {
            if (!targetName) {
                return res.status(404).json({ error: 'Player not found in this table, and no name provided to auto-seat' });
            }

            const newPlayerId = crypto.randomUUID();
            await run(
                `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
                 VALUES (?, ?, ?, ?, 'EXITED', ?, ?, ?, 1, 0)`,
                [newPlayerId, resolvedTableId, targetUserId || null, targetName, now, newPlayerId, now]
            );

            player = {
                id: newPlayerId,
                table_id: resolvedTableId,
                user_id: targetUserId || null,
                name: targetName,
                status: 'EXITED',
                created_at: now
            };

            const newPlayerPayload = {
                id: newPlayerId,
                tableId: resolvedTableId,
                userId: targetUserId || null,
                name: targetName,
                status: 'EXITED',
                totalBuyIns: 0,
                totalExits: 0,
                balance: 0,
                createdAt: now
            };

            emitToTable(resolvedTableId, 'player_added', newPlayerPayload);
            if (table.group_id) {
                emitToGroup(table.group_id, 'player_added', newPlayerPayload);
            }
        } else {
            await run('UPDATE players SET status = "EXITED", updated_at = ? WHERE id = ?', [now, player.id]);
            player.status = 'EXITED';
        }

        const exitId = crypto.randomUUID();
        await run(
            `INSERT INTO exit_records (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
            [exitId, resolvedTableId, player.id, numAmount, note || null, req.user.id, now, exitId, now]
        );

        const eventData = {
            exitId,
            tableId: resolvedTableId,
            playerId: player.id,
            playerName: player.name,
            amount: numAmount,
            timestamp: now
        };

        emitToTable(resolvedTableId, 'exit_recorded', eventData);
        if (table.group_id) {
            emitToGroup(table.group_id, 'exit_recorded', eventData);
        }

        return res.status(201).json({
            message: 'Exit recorded',
            exitId,
            playerId: player.id,
            playerName: player.name,
            amount: numAmount
        });
    } catch (err) {
        console.error('Error recording exit:', err);
        return res.status(500).json({ error: 'Failed to record exit' });
    }
};

/**
 * PUT /api/tables/:id/exits/:exitId
 * Update an existing exit record (amount, note)
 */
const handleUpdateExit = async (req, res) => {
    try {
        const tableId = req.params.id;
        const exitId = req.params.exitId;
        const { amount, note } = req.body;

        const numAmount = Number(amount);
        if (isNaN(numAmount) || numAmount < 0) {
            return res.status(400).json({ error: 'amount must be zero or a positive number' });
        }

        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        if (table.status === 'CLOSED' || table.is_active === 0) {
            return res.status(400).json({ error: 'Table is closed. Editing transactions is forbidden.' });
        }

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to edit exit' });
        }

        const exitRecord = await get(
            'SELECT * FROM exit_records WHERE (id = ? OR server_id = ?) AND (table_id = ? OR table_id = ?) AND is_deleted = 0',
            [exitId, exitId, resolvedTableId, tableId]
        );
        if (!exitRecord) {
            return res.status(404).json({ error: 'Exit record not found' });
        }

        const now = Date.now();
        const updatedNote = note !== undefined ? (note ? String(note).trim() : null) : exitRecord.note;

        await run(
            `UPDATE exit_records 
             SET amount = ?, note = ?, updated_at = ? 
             WHERE id = ?`,
            [numAmount, updatedNote, now, exitRecord.id]
        );

        const player = await get('SELECT * FROM players WHERE id = ?', [exitRecord.player_id]);

        const eventData = {
            exitId: exitRecord.id,
            tableId: resolvedTableId,
            playerId: exitRecord.player_id,
            playerName: player ? player.name : null,
            amount: numAmount,
            note: updatedNote,
            timestamp: exitRecord.created_at,
            updatedAt: now
        };

        emitToTable(resolvedTableId, 'exit_updated', eventData);
        emitToTable(resolvedTableId, 'table_updated', { tableId: resolvedTableId });
        if (table.group_id) {
            emitToGroup(table.group_id, 'exit_updated', eventData);
            emitToGroup(table.group_id, 'table_updated', { tableId: resolvedTableId });
            emitToGroup(table.group_id, 'settlement_done', { groupId: table.group_id });
        }

        return res.status(200).json({
            message: 'Exit updated',
            exitId: exitRecord.id,
            tableId: resolvedTableId,
            playerId: exitRecord.player_id,
            amount: numAmount,
            note: updatedNote,
            updatedAt: now
        });
    } catch (err) {
        console.error('Error updating exit:', err);
        return res.status(500).json({ error: 'Failed to update exit' });
    }
};

router.post('/:id/exits', authenticateToken, idempotencyGuard, handleRecordExit);
router.post('/:id/exit-direct', authenticateToken, idempotencyGuard, handleRecordExit);
router.put('/:id/exits/:exitId', authenticateToken, idempotencyGuard, handleUpdateExit);

/**
 * POST /api/tables/:id/close
 * Closes an active table
 */
router.post('/:id/close', authenticateToken, idempotencyGuard, async (req, res) => {
    try {
        const tableId = req.params.id;
        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }
        const resolvedTableId = table.id;

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) {
            return res.status(403).json({ error: 'Permission denied to close table' });
        }

        const now = Date.now();
        await run(
            `UPDATE tables 
             SET status = 'CLOSED', closed_at = ?, updated_at = ? 
             WHERE id = ?`,
            [now, now, resolvedTableId]
        );

        emitToTable(resolvedTableId, 'table_closed', { tableId: resolvedTableId, closedAt: now });
        if (table.group_id) {
            emitToGroup(table.group_id, 'table_closed', { tableId: resolvedTableId, closedAt: now });
            emitToGroup(table.group_id, 'settlement_done', { groupId: table.group_id });
        }

        return res.status(200).json({
            message: 'Table closed',
            tableId: resolvedTableId,
            status: 'CLOSED',
            closedAt: now
        });
    } catch (error) {
        console.error('Error closing table:', error);
        return res.status(500).json({ error: 'Internal server error while closing table' });
    }
});

/**
 * GET /api/tables/active
 * Return active tables for the authenticated user (group tables + published quick tables)
 */
router.get('/active', authenticateToken, async (req, res) => {
    try {
        const userId = req.user.id;
        const userRole = req.user.role;

        // User's group IDs
        const userGroups = await all('SELECT group_id FROM group_members WHERE user_id = ?', [userId]);
        const groupIds = userGroups.map(g => g.group_id);

        let query = `
            SELECT t.*, g.name as group_name,
                (SELECT COUNT(*) FROM players p WHERE p.table_id = t.id AND p.is_deleted = 0 AND p.status = 'ACTIVE') as playerCount
            FROM tables t
            LEFT JOIN groups g ON t.group_id = g.id
            WHERE t.is_deleted = 0 AND (t.status = 'ACTIVE' OR t.status IS NULL)
        `;
        const params = [];
        if (userRole === 'SUPER_ADMIN') {
            // Super Admin sees all active tables
        } else if (groupIds.length > 0) {
            const placeholders = groupIds.map(() => '?').join(',');
            query += ` AND (t.group_id IN (${placeholders}) OR t.creator_user_id = ? OR (t.group_id IS NULL AND t.published_at IS NOT NULL))`;
            params.push(...groupIds, userId);
        } else {
            query += ` AND (t.creator_user_id = ? OR (t.group_id IS NULL AND t.published_at IS NOT NULL))`;
            params.push(userId);
        }
        query += ` ORDER BY t.created_at DESC LIMIT 30`;

        const rows = await all(query, params);
        const tables = rows.map(t => ({
            id: t.id,
            groupId: t.group_id,
            groupName: t.group_name || (t.group_id ? null : 'Quick Table'),
            name: t.name,
            code: t.code,
            chipValue: t.chip_value,
            gameType: "NL Hold'em",
            hasEntryFee: Boolean(t.has_entry_fee),
            entryFee: t.entry_fee,
            isQuickTable: !t.group_id,
            status: t.status || 'ACTIVE',
            playerCount: Number(t.playerCount) || 0,
            createdAt: t.created_at
        }));

        return res.json({ tables });
    } catch (err) {
        console.error('Error fetching active tables:', err);
        return res.status(500).json({ error: 'Failed to fetch active tables' });
    }
});

/**
 * GET /api/tables/:id
 * Return table details
 */
router.get('/:id', authenticateToken, async (req, res) => {
    try {
        const tableId = req.params.id;
        const userId = req.user?.id;
        const table = await get(
            `SELECT t.*, 
                (SELECT COUNT(*) FROM players p WHERE p.table_id = t.id AND p.is_deleted = 0 AND p.status = 'ACTIVE') as playerCount,
                (SELECT p.entry_fee_paid FROM players p WHERE p.table_id = t.id AND p.user_id = ? AND p.is_deleted = 0 LIMIT 1) as myEntryFeePaid,
                (SELECT p.id FROM players p WHERE p.table_id = t.id AND p.user_id = ? AND p.is_deleted = 0 LIMIT 1) as myPlayerId
             FROM tables t
             WHERE (t.id = ? OR t.server_id = ?) AND t.is_deleted = 0`,
            [userId, userId, tableId, tableId]
        );

        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }

        const isClosed = table.status === 'CLOSED';
        const isHost = Boolean(userId && table.creator_user_id === userId);
        const isQuickTable = !table.group_id;
        const isAllowedToManage = await canManageTable(userId, req.user?.role, table);

        let myStats = null;
        let myPlayer = null;
        if (userId) {
            myPlayer = await get(
                `SELECT p.id, p.name, p.user_id, p.entry_fee_paid, u.username, u.display_name, u.avatar_id,
                    COALESCE((SELECT SUM(amount) FROM buy_ins WHERE player_id = p.id AND is_deleted = 0), 0) as total_buy_ins,
                    COALESCE((SELECT SUM(amount) FROM exit_records WHERE player_id = p.id AND is_deleted = 0), 0) as total_exits
                 FROM players p
                 LEFT JOIN users u ON p.user_id = u.id
                 LEFT JOIN users me ON me.id = ?
                 WHERE p.table_id = ?
                   AND p.is_deleted = 0
                   AND (
                     p.user_id = ?
                     OR (me.username IS NOT NULL AND LOWER(TRIM(p.name)) = LOWER(TRIM(me.username)))
                     OR (me.display_name IS NOT NULL AND LOWER(TRIM(p.name)) = LOWER(TRIM(me.display_name)))
                   )
                 ORDER BY
                   CASE WHEN p.user_id = ? THEN 0 ELSE 1 END,
                   (COALESCE((SELECT SUM(amount) FROM buy_ins WHERE player_id = p.id AND is_deleted = 0), 0) +
                    COALESCE((SELECT SUM(amount) FROM exit_records WHERE player_id = p.id AND is_deleted = 0), 0)) DESC
                 LIMIT 1`,
                [userId, table.id, userId, userId]
            );
            if (myPlayer) {
                const totalBuyIns = Number(myPlayer.total_buy_ins) || 0;
                const totalExits = Number(myPlayer.total_exits) || 0;
                myStats = {
                    playerId: myPlayer.id,
                    name: myPlayer.display_name || myPlayer.name || myPlayer.username,
                    avatarId: myPlayer.avatar_id || 'avatar_1',
                    totalBuyIns,
                    totalExits,
                    netBalance: totalExits - totalBuyIns
                };
            }
        }

        let myEntryFeePaid = null;
        const hasFee = Boolean((table.has_entry_fee === 1 || table.has_entry_fee === true || (table.entry_fee && Number(table.entry_fee) > 0)));
        if (hasFee) {
            if (myPlayer) {
                let feeRec = null;
                if (myPlayer.user_id) {
                    feeRec = await get(
                        `SELECT paid FROM entry_fee_records 
                         WHERE (table_id = ? OR table_id = ?) AND user_id = ? AND is_deleted = 0
                         ORDER BY paid DESC LIMIT 1`,
                        [table.id, table.id, myPlayer.user_id]
                    );
                }
                if (!feeRec) {
                    feeRec = await get(
                        `SELECT paid FROM entry_fee_records 
                         WHERE (table_id = ? OR table_id = ?) AND UPPER(TRIM(player_name)) = UPPER(TRIM(?)) AND is_deleted = 0
                         ORDER BY paid DESC LIMIT 1`,
                        [table.id, table.id, myPlayer.name]
                    );
                }
                myEntryFeePaid = Boolean(myPlayer.entry_fee_paid || (feeRec && feeRec.paid));
            } else if (isAllowedToManage) {
                const tablePlayers = await all('SELECT user_id, entry_fee_paid, name FROM players WHERE table_id = ? AND is_deleted = 0', [table.id]);
                const tableFees = await all('SELECT user_id, paid, player_name FROM entry_fee_records WHERE (table_id = ? OR table_id = ?) AND is_deleted = 0', [table.id, table.id]);
                if (tablePlayers.length > 0 || tableFees.length > 0) {
                    const anyUnpaid = tablePlayers.some(p => {
                        const rec = (p.user_id ? tableFees.find(f => f.user_id && String(f.user_id) === String(p.user_id)) : null) ||
                                    tableFees.find(f => (f.player_name || '').trim().toLowerCase() === (p.name || '').trim().toLowerCase());
                        return !p.entry_fee_paid && (!rec || !rec.paid);
                    }) || tableFees.some(f => !f.paid);
                    myEntryFeePaid = !anyUnpaid;
                } else {
                    myEntryFeePaid = false;
                }
            }
        }

        const formattedTable = {
            id: table.id,
            groupId: table.group_id,
            name: table.name,
            code: table.code,
            chipValue: table.chip_value,
            status: table.status,
            isActive: !isClosed,
            hasEntryFee: Boolean(table.has_entry_fee),
            entryFee: table.entry_fee,
            myEntryFeePaid: myEntryFeePaid != null ? Boolean(myEntryFeePaid) : (table.myEntryFeePaid != null ? Boolean(table.myEntryFeePaid) : null),
            hasJoinedTable: Boolean(myPlayer || table.myPlayerId),
            createdAt: table.created_at,
            closedAt: table.closed_at,
            publishedAt: table.published_at,
            playerCount: Number(table.playerCount) || 0,
            creator_user_id: table.creator_user_id,
            creatorUserId: table.creator_user_id,
            host_id: table.creator_user_id,
            hostId: table.creator_user_id,
            isHost,
            isQuickTable,
            isHostOrAdmin: Boolean(isAllowedToManage),
            canManage: Boolean(isAllowedToManage),
            myStats
        };

        return res.status(200).json({ table: formattedTable, myStats });
    } catch (error) {
        console.error('Error fetching table detail:', error);
        return res.status(500).json({ error: 'Internal server error while fetching table detail' });
    }
});

/**
 * GET /api/tables/:id/status
 */
router.get('/:id/status', authenticateToken, async (req, res) => {
    try {
        const tableId = req.params.id;
        const table = await get('SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        if (!table) {
            return res.status(404).json({ error: 'Table not found' });
        }

        const isClosed = table.status === 'CLOSED';
        return res.status(200).json({
            tableId: table.id,
            status: table.status,
            isActive: !isClosed,
            closedAt: table.closed_at
        });
    } catch (error) {
        console.error('Error fetching table status:', error);
        return res.status(500).json({ error: 'Internal server error while fetching table status' });
    }
});

/**
 * GET /api/tables/:id/players
 */
router.get('/:id/players', authenticateToken, async (req, res) => {
    try {
        const tableId = req.params.id;
        const table = await get('SELECT id FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        const resolvedTableId = table ? table.id : tableId;
        const rawPlayers = await all(
            `SELECT p.id, p.table_id, p.user_id, p.name, p.status, p.created_at, p.entry_fee_paid, 
                    u.username, u.display_name, u.avatar_id,
                    COALESCE((SELECT SUM(amount) FROM buy_ins WHERE player_id = p.id AND is_deleted = 0), 0) as total_buy_ins,
                    COALESCE((SELECT SUM(amount) FROM exit_records WHERE player_id = p.id AND is_deleted = 0), 0) as total_exits
             FROM players p
             LEFT JOIN users u ON p.user_id = u.id
             WHERE p.table_id = ? AND p.is_deleted = 0
             ORDER BY p.created_at ASC`,
            [resolvedTableId]
        );

        const players = rawPlayers.map(p => {
            const totalBuyIns = Number(p.total_buy_ins) || 0;
            const totalExits = Number(p.total_exits) || 0;
            const balance = totalExits - totalBuyIns;
            const canonicalName = (p.display_name && p.display_name.trim()) || p.username || p.name;
            return {
                id: p.id,
                tableId: p.table_id,
                userId: p.user_id,
                name: canonicalName,
                status: p.status,
                createdAt: p.created_at,
                entryFeePaid: Boolean(p.entry_fee_paid),
                username: p.username || null,
                displayName: canonicalName,
                avatarId: p.avatar_id || null,
                totalBuyIns,
                totalExits,
                balance
            };
        });

        return res.status(200).json({ tableId: resolvedTableId, players });
    } catch (error) {
        console.error('Error fetching table players:', error);
        return res.status(500).json({ error: 'Failed to fetch table players' });
    }
});

/**
 * GET /api/tables/:id/buy-ins
 */
router.get('/:id/buy-ins', authenticateToken, async (req, res) => {
    try {
        const tableId = req.params.id;
        const table = await get('SELECT id FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        const resolvedTableId = table ? table.id : tableId;
        const rawBuyIns = await all(
            `SELECT b.id, b.table_id, b.player_id, b.amount, b.note, b.created_at, p.name as player_name
             FROM buy_ins b
             JOIN players p ON b.player_id = p.id
             WHERE b.table_id = ? AND b.is_deleted = 0
             ORDER BY b.created_at ASC`,
            [resolvedTableId]
        );

        const buyIns = rawBuyIns.map(b => ({
            id: b.id,
            tableId: b.table_id,
            playerId: b.player_id,
            playerName: b.player_name,
            amount: Number(b.amount) || 0,
            note: b.note,
            createdAt: b.created_at
        }));

        return res.status(200).json({ tableId: resolvedTableId, buyIns });
    } catch (error) {
        console.error('Error fetching table buy-ins:', error);
        return res.status(500).json({ error: 'Failed to fetch table buy-ins' });
    }
});

/**
 * GET /api/tables/:id/exits
 */
router.get('/:id/exits', authenticateToken, async (req, res) => {
    try {
        const tableId = req.params.id;
        const table = await get('SELECT id FROM tables WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [tableId, tableId]);
        const resolvedTableId = table ? table.id : tableId;
        const rawExits = await all(
            `SELECT e.id, e.table_id, e.player_id, e.amount, e.note, e.created_at, p.name as player_name
             FROM exit_records e
             JOIN players p ON e.player_id = p.id
             WHERE e.table_id = ? AND e.is_deleted = 0
             ORDER BY e.created_at ASC`,
            [resolvedTableId]
        );

        const exits = rawExits.map(e => ({
            id: e.id,
            tableId: e.table_id,
            playerId: e.player_id,
            playerName: e.player_name,
            amount: Number(e.amount) || 0,
            note: e.note,
            createdAt: e.created_at
        }));

        return res.status(200).json({ tableId: resolvedTableId, exits });
    } catch (error) {
        console.error('Error fetching table exits:', error);
        return res.status(500).json({ error: 'Failed to fetch table exits' });
    }
});

/**
 * POST /api/tables/:id/entry-fee-sync
 */
router.post('/:id/entry-fee-sync', authenticateToken, async (req, res) => {
    try {
        const tableId = req.params.id;
        const { statuses } = req.body;

        const table = await get('SELECT * FROM tables WHERE id = ? AND is_deleted = 0', [tableId]);
        if (!table) return res.status(404).json({ error: 'Table not found' });

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) return res.status(403).json({ error: 'Permission denied' });

        if (!Array.isArray(statuses)) return res.status(400).json({ error: 'statuses array required' });

        const now = Date.now();
        let updatedCount = 0;
        for (const item of statuses) {
            const rawPlayerName = (item.playerName || item.name || '').trim();
            const itemPlayerId = item.playerId || item.player_id || null;
            const itemUserId = item.userId || item.user_id || null;
            const isPaid = (item.isPaid === true || item.isPaid === 1) ? 1 : 0;

            if (rawPlayerName || itemPlayerId || itemUserId) {
                let matchedPlayer = null;
                if (itemPlayerId) {
                    matchedPlayer = await get(
                        `SELECT p.id, p.user_id, p.name, u.username, u.display_name
                         FROM players p LEFT JOIN users u ON u.id = p.user_id
                         WHERE p.table_id = ? AND (p.id = ? OR p.server_id = ?) AND p.is_deleted = 0`,
                        [tableId, itemPlayerId, itemPlayerId]
                    );
                }
                if (!matchedPlayer && itemUserId) {
                    matchedPlayer = await get(
                        `SELECT p.id, p.user_id, p.name, u.username, u.display_name
                         FROM players p LEFT JOIN users u ON u.id = p.user_id
                         WHERE p.table_id = ? AND p.user_id = ? AND p.is_deleted = 0`,
                        [tableId, itemUserId]
                    );
                }
                if (!matchedPlayer && rawPlayerName) {
                    matchedPlayer = await get(
                        `SELECT p.id, p.user_id, p.name, u.username, u.display_name
                         FROM players p LEFT JOIN users u ON u.id = p.user_id
                         WHERE p.table_id = ? AND UPPER(TRIM(p.name)) = UPPER(TRIM(?)) AND p.is_deleted = 0`,
                        [tableId, rawPlayerName]
                    );
                }

                const resolvedUserId = matchedPlayer?.user_id || itemUserId || null;
                let canonicalName = rawPlayerName || matchedPlayer?.name || '';
                if (matchedPlayer && (matchedPlayer.display_name || matchedPlayer.username)) {
                    canonicalName = (matchedPlayer.display_name && matchedPlayer.display_name.trim()) || matchedPlayer.username || canonicalName;
                } else if (resolvedUserId) {
                    const uRow = await get('SELECT username, display_name FROM users WHERE id = ?', [resolvedUserId]);
                    if (uRow) {
                        canonicalName = (uRow.display_name && uRow.display_name.trim()) || uRow.username || canonicalName;
                    }
                }

                if (matchedPlayer) {
                    const resUp = await run(
                        `UPDATE players SET entry_fee_paid = ?, updated_at = ? WHERE id = ?`,
                        [isPaid, now, matchedPlayer.id]
                    );
                    updatedCount += resUp.changes || 0;
                } else if (resolvedUserId) {
                    const resUp = await run(
                        `UPDATE players SET entry_fee_paid = ?, updated_at = ?
                         WHERE table_id = ? AND user_id = ? AND is_deleted = 0`,
                        [isPaid, now, tableId, resolvedUserId]
                    );
                    updatedCount += resUp.changes || 0;
                } else if (rawPlayerName) {
                    const resUp = await run(
                        `UPDATE players SET entry_fee_paid = ?, updated_at = ?
                         WHERE table_id = ? AND UPPER(TRIM(name)) = UPPER(TRIM(?)) AND is_deleted = 0`,
                        [isPaid, now, tableId, rawPlayerName]
                    );
                    updatedCount += resUp.changes || 0;
                }

                let existingEf = null;
                if (resolvedUserId) {
                    existingEf = await get(
                        `SELECT id FROM entry_fee_records
                         WHERE table_id = ? AND user_id = ? AND is_deleted = 0`,
                        [tableId, resolvedUserId]
                    );
                }
                if (!existingEf && (canonicalName || rawPlayerName)) {
                    existingEf = await get(
                        `SELECT id FROM entry_fee_records
                         WHERE table_id = ? AND (UPPER(TRIM(player_name)) = UPPER(TRIM(?)) OR UPPER(TRIM(player_name)) = UPPER(TRIM(?))) AND is_deleted = 0`,
                        [tableId, canonicalName || rawPlayerName, rawPlayerName || canonicalName]
                    );
                }

                let efId = existingEf?.id;
                if (existingEf) {
                    await run(
                        `UPDATE entry_fee_records
                         SET paid = ?, user_id = COALESCE(?, user_id), player_name = ?, updated_at = ?
                         WHERE id = ?`,
                        [isPaid, resolvedUserId, canonicalName || rawPlayerName, now, existingEf.id]
                    );
                    if (resolvedUserId) {
                        await run(
                            `UPDATE entry_fee_records
                             SET paid = ?, player_name = ?, updated_at = ?
                             WHERE table_id = ? AND user_id = ? AND is_deleted = 0 AND id != ?`,
                            [isPaid, canonicalName || rawPlayerName, now, tableId, resolvedUserId, existingEf.id]
                        );
                    }
                } else if (table.group_id) {
                    efId = crypto.randomUUID();
                    await run(
                        `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, user_id, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                        [efId, table.group_id, tableId, table.name, resolvedUserId, canonicalName || rawPlayerName, Number(table.entry_fee) || 0, isPaid, now, efId, now]
                    );
                }

                let syncPaidCount = null;
                let syncSeatedCount = null;
                const tPlayers = await all('SELECT id, user_id, name, entry_fee_paid FROM players WHERE table_id = ? AND is_deleted = 0', [tableId]);
                const tFees = await all('SELECT user_id, player_name, paid FROM entry_fee_records WHERE table_id = ? AND is_deleted = 0', [tableId]);
                syncSeatedCount = tPlayers.length;
                syncPaidCount = tPlayers.filter(p => {
                    const f = (p.user_id ? tFees.find(x => x.user_id && String(x.user_id) === String(p.user_id)) : null) ||
                              tFees.find(x => (x.player_name || '').trim().toLowerCase() === (p.name || '').trim().toLowerCase());
                    return Boolean(p.entry_fee_paid || (f && f.paid));
                }).length;

                if (table.group_id) {
                    emitToGroup(table.group_id, 'entry_fee_updated', {
                        groupId: table.group_id,
                        feeId: efId,
                        tableId,
                        playerId: matchedPlayer?.id || null,
                        userId: resolvedUserId,
                        playerName: canonicalName || rawPlayerName,
                        paid: Boolean(isPaid),
                        paidCount: syncPaidCount,
                        seatedCount: syncSeatedCount
                    });
                }
                emitToTable(tableId, 'entry_fee_updated', {
                    groupId: table.group_id || null,
                    feeId: efId,
                    tableId,
                    playerId: matchedPlayer?.id || null,
                    userId: resolvedUserId,
                    playerName: canonicalName || rawPlayerName,
                    paid: Boolean(isPaid),
                    paidCount: syncPaidCount,
                    seatedCount: syncSeatedCount
                });
                emitToTable(tableId, 'player_updated', {
                    tableId,
                    playerId: matchedPlayer?.id || null,
                    userId: resolvedUserId,
                    playerName: canonicalName || rawPlayerName,
                    entryFeePaid: Boolean(isPaid)
                });
                emitToTable(tableId, 'table_updated', {
                    tableId
                });
            }
        }

        return res.json({ message: 'Entry fee status synced', updatedCount });
    } catch (err) {
        console.error('Error syncing entry fee:', err);
        return res.status(500).json({ error: 'Failed to sync entry fee' });
    }
});

/**
 * Unified Requests on Table (Buy-in / Exit)
 */

// POST /api/tables/:tableId/requests
router.post('/:tableId/requests', authenticateToken, async (req, res) => {
    try {
        const { tableId } = req.params;
        const { type, amount } = req.body;
        const userId = req.user.id;

        if (!type || (type !== 'BUY_IN' && type !== 'EXIT')) {
            return res.status(400).json({ error: 'Type must be BUY_IN or EXIT' });
        }

        const numAmount = Number(amount);
        if (isNaN(numAmount) || numAmount <= 0) {
            return res.status(400).json({ error: 'Amount must be a positive number' });
        }

        const table = await get('SELECT * FROM tables WHERE id = ? AND is_deleted = 0', [tableId]);
        if (!table) return res.status(404).json({ error: 'Table not found' });
        if (table.status === 'CLOSED') return res.status(400).json({ error: 'Table is closed' });

        const requestId = crypto.randomUUID();
        const now = Date.now();

        await run(
            `INSERT INTO requests (id, table_id, user_id, type, amount, status, created_at, updated_at)
             VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?)`,
            [requestId, tableId, userId, type, numAmount, now, now]
        );

        const requestData = {
            id: requestId,
            tableId,
            userId,
            username: req.user.username,
            type,
            amount: numAmount,
            status: 'PENDING',
            createdAt: now
        };

        emitToTable(tableId, 'request_created', requestData);
        if (table.group_id) {
            emitToGroup(table.group_id, 'request_created', requestData);
        }

        // Notify table creator / manager
        if (table.creator_user_id && table.creator_user_id !== userId) {
            sendNotification(table.creator_user_id, {
                type: 'request_to_me',
                title: `${type === 'BUY_IN' ? 'Buy-In' : 'Exit'} Request`,
                message: `${req.user.username} requested ${type === 'BUY_IN' ? 'buy-in' : 'exit'} of ${numAmount} at table "${table.name}".`,
                targetId: requestId,
                targetType: 'REQUEST',
                data: { tableId, requestId }
            }).catch(() => {});
        }

        return res.status(201).json({ message: 'Request created', request: requestData });
    } catch (err) {
        console.error('Error creating table request:', err);
        return res.status(500).json({ error: 'Failed to create request' });
    }
});

// GET /api/tables/:tableId/requests
router.get('/:tableId/requests', authenticateToken, async (req, res) => {
    try {
        const { tableId } = req.params;
        const rows = await all(
            `SELECT r.*, u.username, u.display_name, u.avatar_id
             FROM requests r
             JOIN users u ON r.user_id = u.id
             WHERE r.table_id = ?
             ORDER BY r.created_at DESC`,
            [tableId]
        );

        const requests = rows.map(r => ({
            id: r.id,
            tableId: r.table_id,
            userId: r.user_id,
            username: r.username,
            displayName: r.display_name || r.username,
            avatarId: r.avatar_id || 'avatar_1',
            type: r.type,
            amount: r.amount,
            status: r.status,
            createdAt: r.created_at,
            updatedAt: r.updated_at
        }));

        return res.json({ tableId, requests });
    } catch (err) {
        console.error('Error fetching table requests:', err);
        return res.status(500).json({ error: 'Failed to fetch requests' });
    }
});

// POST /api/tables/:tableId/requests/:requestId/approve
router.post('/:tableId/requests/:requestId/approve', authenticateToken, async (req, res) => {
    try {
        const { tableId, requestId } = req.params;
        const table = await get('SELECT * FROM tables WHERE id = ? AND is_deleted = 0', [tableId]);
        if (!table) return res.status(404).json({ error: 'Table not found' });

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) return res.status(403).json({ error: 'Permission denied to approve request' });

        const request = await get('SELECT * FROM requests WHERE id = ? AND table_id = ?', [requestId, tableId]);
        if (!request) return res.status(404).json({ error: 'Request not found' });
        if (request.status !== 'PENDING') {
            return res.status(400).json({ error: `Request is already ${request.status}` });
        }

        const now = Date.now();

        // Match or create player on table
        let player = await get('SELECT * FROM players WHERE table_id = ? AND user_id = ? AND is_deleted = 0', [tableId, request.user_id]);
        if (!player) {
            const reqUser = await get('SELECT username, display_name FROM users WHERE id = ?', [request.user_id]);
            const pId = crypto.randomUUID();
            const pName = reqUser?.display_name || reqUser?.username || 'Player';
            await run(
                `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
                 VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
                [pId, tableId, request.user_id, pName, now, pId, now]
            );
            player = { id: pId, name: pName };
        }

        if (request.type === 'BUY_IN') {
            const buyInId = crypto.randomUUID();
            await run(
                `INSERT INTO buy_ins (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
                 VALUES (?, ?, ?, ?, 'Approved Buy-In Request', ?, ?, ?, ?, 1, 0)`,
                [buyInId, tableId, player.id, request.amount, req.user.id, now, buyInId, now]
            );
            emitToTable(tableId, 'buyin_recorded', {
                buyInId,
                tableId,
                playerId: player.id,
                playerName: player.name,
                amount: request.amount,
                timestamp: now
            });
        } else if (request.type === 'EXIT') {
            const exitId = crypto.randomUUID();
            await run(
                `INSERT INTO exit_records (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
                 VALUES (?, ?, ?, ?, 'Approved Exit Request', ?, ?, ?, ?, 1, 0)`,
                [exitId, tableId, player.id, request.amount, req.user.id, now, exitId, now]
            );
            await run('UPDATE players SET status = "EXITED", updated_at = ? WHERE id = ?', [now, player.id]);
            emitToTable(tableId, 'exit_recorded', {
                exitId,
                tableId,
                playerId: player.id,
                playerName: player.name,
                amount: request.amount,
                timestamp: now
            });
        }

        await run('UPDATE requests SET status = "APPROVED", updated_at = ? WHERE id = ?', [now, requestId]);

        const resolveData = { requestId, tableId, status: 'APPROVED', updatedAt: now };
        emitToTable(tableId, 'request_resolved', resolveData);
        if (table.group_id) {
            emitToGroup(table.group_id, 'request_resolved', resolveData);
        }

        sendNotification(request.user_id, {
            type: 'request_to_me',
            title: 'Request Approved',
            message: `Your ${request.type === 'BUY_IN' ? 'buy-in' : 'exit'} request for ${request.amount} was approved.`,
            targetId: requestId,
            targetType: 'REQUEST'
        }).catch(() => {});

        return res.json({ message: 'Request approved successfully', requestId, status: 'APPROVED' });
    } catch (err) {
        console.error('Error approving request:', err);
        return res.status(500).json({ error: 'Failed to approve request' });
    }
});

// POST /api/tables/:tableId/requests/:requestId/reject
router.post('/:tableId/requests/:requestId/reject', authenticateToken, async (req, res) => {
    try {
        const { tableId, requestId } = req.params;
        const table = await get('SELECT * FROM tables WHERE id = ? AND is_deleted = 0', [tableId]);
        if (!table) return res.status(404).json({ error: 'Table not found' });

        const isAllowed = await canManageTable(req.user.id, req.user.role, table);
        if (!isAllowed) return res.status(403).json({ error: 'Permission denied to reject request' });

        const request = await get('SELECT * FROM requests WHERE id = ? AND table_id = ?', [requestId, tableId]);
        if (!request) return res.status(404).json({ error: 'Request not found' });
        if (request.status !== 'PENDING') {
            return res.status(400).json({ error: `Request is already ${request.status}` });
        }

        const now = Date.now();
        await run('UPDATE requests SET status = "REJECTED", updated_at = ? WHERE id = ?', [now, requestId]);

        const resolveData = { requestId, tableId, status: 'REJECTED', updatedAt: now };
        emitToTable(tableId, 'request_resolved', resolveData);
        if (table.group_id) {
            emitToGroup(table.group_id, 'request_resolved', resolveData);
        }

        sendNotification(request.user_id, {
            type: 'request_to_me',
            title: 'Request Rejected',
            message: `Your ${request.type === 'BUY_IN' ? 'buy-in' : 'exit'} request for ${request.amount} was rejected.`,
            targetId: requestId,
            targetType: 'REQUEST'
        }).catch(() => {});

        return res.json({ message: 'Request rejected', requestId, status: 'REJECTED' });
    } catch (err) {
        console.error('Error rejecting request:', err);
        return res.status(500).json({ error: 'Failed to reject request' });
    }
});

module.exports = router;
