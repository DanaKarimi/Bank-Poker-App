const express = require('express');
const router = express.Router();
const crypto = require('crypto');
const bcrypt = require('bcryptjs');
const { run, get, all } = require('../database/db');
const { authenticateToken, requireAdmin, requireSuperAdmin } = require('../middleware/auth');
const { idempotencyGuard } = require('../middleware/idempotency');
const { generateInviteCode } = require('../utils/helpers');
const { emitToGroup, emitToTable } = require('../socket');
const { sendNotification } = require('../services/notifications');

/**
 * POST /api/groups/create
 * (Requires Auth)
 * Create a new group with a unique 6-character invite code (creator = group ADMIN)
 */
const handleCreateGroup = async (req, res) => {
    try {
        const { name } = req.body;

        if (!name || !name.trim()) {
            return res.status(400).json({ error: 'Group name is required' });
        }

        const trimmedName = name.trim();
        const groupId = crypto.randomUUID();
        const now = Date.now();
        const ownerUserId = req.user.id;

        // Generate a unique 6-character invite code
        let inviteCode = generateInviteCode();
        let attempts = 0;
        while (attempts < 10) {
            const existing = await get('SELECT id FROM groups WHERE invite_code = ?', [inviteCode]);
            if (!existing) break;
            inviteCode = generateInviteCode();
            attempts++;
        }

        // Insert into groups table
        await run(
            `INSERT INTO groups (id, owner_user_id, name, invite_code, mode, created_by, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, 'ONLINE', ?, ?, ?, ?, 1, 0)`,
            [groupId, ownerUserId, trimmedName, inviteCode, ownerUserId, now, groupId, now]
        );

        // Add creator to group_members with role = 'ADMIN'
        await run(
            `INSERT OR REPLACE INTO group_members (user_id, group_id, role, joined_at)
             VALUES (?, ?, 'ADMIN', ?)`,
            [ownerUserId, groupId, now]
        );

        return res.status(201).json({
            message: 'Group created successfully',
            groupId,
            inviteCode,
            group: {
                id: groupId,
                name: trimmedName,
                invite_code: inviteCode,
                owner_user_id: ownerUserId,
                created_at: now,
                updated_at: now
            }
        });
    } catch (error) {
        console.error('Error creating group:', error);
        return res.status(500).json({ error: 'Internal server error while creating group' });
    }
};

router.post('/create', authenticateToken, handleCreateGroup);
router.post('/', authenticateToken, handleCreateGroup);

/**
 * POST /api/groups/import and POST /api/groups/publish
 * (Requires Auth)
 * Publish or re-link an offline/local group to the online server:
 * Re-link by server_id first -> update; else invite_code exists -> link; else create new (NEVER duplicate).
 */
const handleImportOrPublishGroup = async (req, res) => {
    try {
        const {
            group,
            tables = [],
            players = [],
            buyIns = [],
            exits = [],
            payments = [],
            settlements = [],
            entryFees = []
        } = req.body;

        if (!group || !group.name || !group.name.trim()) {
            return res.status(400).json({ error: 'Group data with valid name is required' });
        }

        const now = Date.now();
        const createdBy = req.user.id;
        const idMapping = {};

        // 1. Re-link check: server_id first, then invite_code, else create new
        let targetGroupId = null;
        let inviteCode = null;

        const candidateServerId = group.server_id || group.serverId || group.id;
        if (candidateServerId) {
            const existingGroup = await get(
                'SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0',
                [candidateServerId, candidateServerId]
            );
            if (existingGroup) {
                targetGroupId = existingGroup.id;
                inviteCode = existingGroup.invite_code;
            }
        }

        const localCode = (group.inviteCode || group.invite_code || '').trim().toUpperCase();
        if (!targetGroupId && localCode) {
            const existingByCode = await get(
                'SELECT * FROM groups WHERE UPPER(TRIM(invite_code)) = ? AND is_deleted = 0',
                [localCode]
            );
            if (existingByCode) {
                targetGroupId = existingByCode.id;
                inviteCode = existingByCode.invite_code;
            }
        }

        if (targetGroupId) {
            // Update existing group (NEVER create duplicate)
            await run(
                `UPDATE groups 
                 SET name = ?, mode = 'ONLINE', updated_at = ? 
                 WHERE id = ?`,
                [group.name.trim(), now, targetGroupId]
            );
        } else {
            // Create new group
            targetGroupId = crypto.randomUUID();
            inviteCode = localCode;
            if (!inviteCode) {
                inviteCode = generateInviteCode();
                let attempts = 0;
                while (attempts < 10) {
                    const existing = await get('SELECT id FROM groups WHERE UPPER(TRIM(invite_code)) = UPPER(TRIM(?))', [inviteCode]);
                    if (!existing) break;
                    inviteCode = generateInviteCode();
                    attempts++;
                }
            }

            await run(
                `INSERT INTO groups (id, owner_user_id, name, invite_code, mode, created_by, created_at, server_id, updated_at, is_synced, is_deleted)
                 VALUES (?, ?, ?, ?, 'ONLINE', ?, ?, ?, ?, 1, 0)`,
                [targetGroupId, createdBy, group.name.trim(), inviteCode, createdBy, group.createdAt || group.created_at || now, targetGroupId, now]
            );
        }

        if (group.id) {
            idMapping[group.id] = targetGroupId;
        }

        // Add creator to group_members with role = 'ADMIN'
        await run(
            `INSERT OR REPLACE INTO group_members (user_id, group_id, role, joined_at)
             VALUES (?, ?, 'ADMIN', ?)`,
            [createdBy, targetGroupId, now]
        );

        // 2. Insert or Re-link Tables
        for (const t of tables) {
            const tCandidateId = t.server_id || t.serverId || t.id;
            let targetTable = null;
            if (tCandidateId) {
                targetTable = await get(
                    'SELECT * FROM tables WHERE (id = ? OR server_id = ?) AND group_id = ? AND is_deleted = 0',
                    [tCandidateId, tCandidateId, targetGroupId]
                );
            }
            if (!targetTable && t.name) {
                targetTable = await get(
                    'SELECT * FROM tables WHERE UPPER(TRIM(name)) = UPPER(TRIM(?)) AND group_id = ? AND is_deleted = 0',
                    [t.name.trim(), targetGroupId]
                );
            }

            let newTableId;
            const status = t.status || (t.isActive === false ? 'CLOSED' : 'ACTIVE');
            if (targetTable) {
                newTableId = targetTable.id;
                await run(
                    `UPDATE tables 
                     SET name = ?, chip_value = ?, status = ?, closed_at = ?, has_entry_fee = ?, entry_fee = ?, updated_at = ?
                     WHERE id = ?`,
                    [
                        t.name || targetTable.name,
                        t.chipValue ?? t.chip_value ?? targetTable.chip_value,
                        status,
                        t.closedAt ?? t.closed_at ?? targetTable.closed_at,
                        t.hasEntryFee ? 1 : (targetTable.has_entry_fee ? 1 : 0),
                        t.entryFee ?? t.entry_fee ?? targetTable.entry_fee,
                        now,
                        newTableId
                    ]
                );
            } else {
                newTableId = crypto.randomUUID();
                const tableCode = await generateInviteCode();
                await run(
                    `INSERT INTO tables (id, group_id, creator_user_id, name, code, chip_value, status, created_at, closed_at, published_at, has_entry_fee, entry_fee, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [
                        newTableId,
                        targetGroupId,
                        createdBy,
                        t.name || 'Table',
                        tableCode,
                        t.chipValue ?? t.chip_value ?? null,
                        status,
                        t.createdAt ?? t.created_at ?? now,
                        t.closedAt ?? t.closed_at ?? null,
                        now,
                        t.hasEntryFee ? 1 : 0,
                        t.entryFee ?? t.entry_fee ?? null,
                        newTableId,
                        now
                    ]
                );
            }
            idMapping[t.id] = newTableId;
        }

        // 3. Insert or Re-link Players
        for (const p of players) {
            const mappedTableId = idMapping[p.tableId || p.table_id] || p.tableId || p.table_id;
            if (!mappedTableId) continue;

            const pCandidateId = p.server_id || p.serverId || p.id;
            let targetPlayer = null;
            if (pCandidateId) {
                targetPlayer = await get(
                    'SELECT * FROM players WHERE (id = ? OR server_id = ?) AND table_id = ? AND is_deleted = 0',
                    [pCandidateId, pCandidateId, mappedTableId]
                );
            }
            if (!targetPlayer && p.name) {
                targetPlayer = await get(
                    'SELECT * FROM players WHERE LOWER(TRIM(name)) = LOWER(TRIM(?)) AND table_id = ? AND is_deleted = 0',
                    [p.name.trim(), mappedTableId]
                );
            }

            let newPlayerId;
            if (targetPlayer) {
                newPlayerId = targetPlayer.id;
                await run(
                    `UPDATE players 
                     SET name = ?, status = ?, entry_fee_paid = ?, updated_at = ?
                     WHERE id = ?`,
                    [p.name.trim(), p.status || targetPlayer.status, p.entryFeePaid ? 1 : targetPlayer.entry_fee_paid, now, newPlayerId]
                );
            } else {
                newPlayerId = crypto.randomUUID();
                await run(
                    `INSERT INTO players (id, table_id, user_id, name, status, created_at, entry_fee_paid, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [
                        newPlayerId,
                        mappedTableId,
                        p.name.trim(),
                        p.status || 'ACTIVE',
                        p.createdAt ?? p.created_at ?? now,
                        p.entryFeePaid ? 1 : 0,
                        newPlayerId,
                        now
                    ]
                );
            }
            idMapping[p.id] = newPlayerId;
        }

        // 4. Insert BuyIns (avoid duplicates)
        for (const b of buyIns) {
            const mappedTableId = idMapping[b.tableId || b.table_id] || b.tableId || b.table_id;
            const mappedPlayerId = idMapping[b.playerId || b.player_id] || b.playerId || b.player_id;
            if (!mappedTableId || !mappedPlayerId) continue;

            const bCandidateId = b.server_id || b.serverId || b.id;
            const existingBuyIn = bCandidateId ? await get('SELECT id FROM buy_ins WHERE (id = ? OR server_id = ?)', [bCandidateId, bCandidateId]) : null;
            if (!existingBuyIn) {
                const newBuyInId = crypto.randomUUID();
                idMapping[b.id] = newBuyInId;
                await run(
                    `INSERT INTO buy_ins (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [
                        newBuyInId,
                        mappedTableId,
                        mappedPlayerId,
                        Number(b.amount) || 0,
                        b.note || null,
                        createdBy,
                        b.createdAt ?? b.created_at ?? now,
                        newBuyInId,
                        now
                    ]
                );
            }
        }

        // 5. Insert Exits (avoid duplicates)
        for (const e of exits) {
            const mappedTableId = idMapping[e.tableId || e.table_id] || e.tableId || e.table_id;
            const mappedPlayerId = idMapping[e.playerId || e.player_id] || e.playerId || e.player_id;
            if (!mappedTableId || !mappedPlayerId) continue;

            const eCandidateId = e.server_id || e.serverId || e.id;
            const existingExit = eCandidateId ? await get('SELECT id FROM exit_records WHERE (id = ? OR server_id = ?)', [eCandidateId, eCandidateId]) : null;
            if (!existingExit) {
                const newExitId = crypto.randomUUID();
                idMapping[e.id] = newExitId;
                await run(
                    `INSERT INTO exit_records (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [
                        newExitId,
                        mappedTableId,
                        mappedPlayerId,
                        Number(e.amount) || 0,
                        e.note || null,
                        createdBy,
                        e.createdAt ?? e.created_at ?? now,
                        newExitId,
                        now
                    ]
                );
            }
        }

        // 6. Insert Payments
        for (const pm of payments) {
            const pmCandidateId = pm.server_id || pm.serverId || pm.id;
            const existingPm = pmCandidateId ? await get('SELECT id FROM payments WHERE (id = ? OR server_id = ?)', [pmCandidateId, pmCandidateId]) : null;
            if (!existingPm) {
                const newPaymentId = crypto.randomUUID();
                idMapping[pm.id] = newPaymentId;
                await run(
                    `INSERT INTO payments (id, group_id, from_player, to_player, amount, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [
                        newPaymentId,
                        targetGroupId,
                        pm.fromPlayer || pm.from_player || '',
                        pm.toPlayer || pm.to_player || '',
                        Number(pm.amount) || 0,
                        createdBy,
                        pm.createdAt ?? pm.created_at ?? now,
                        newPaymentId,
                        now
                    ]
                );
            }
        }

        // 7. Insert Settlements
        for (const s of settlements) {
            const sCandidateId = s.server_id || s.serverId || s.id;
            const existingS = sCandidateId ? await get('SELECT id FROM settlement_records WHERE (id = ? OR server_id = ?)', [sCandidateId, sCandidateId]) : null;
            if (!existingS) {
                const newSettlementId = crypto.randomUUID();
                idMapping[s.id] = newSettlementId;
                const mappedTableId = idMapping[s.tableId || s.table_id] || s.tableId || s.table_id || targetGroupId;

                await run(
                    `INSERT INTO settlement_records (id, group_id, table_id, table_name, payer_name, receiver_name, amount, initial_amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [
                        newSettlementId,
                        targetGroupId,
                        mappedTableId,
                        s.tableName || s.table_name || 'Table',
                        s.payerName || s.payer_name || s.fromPlayer || '',
                        s.receiverName || s.receiver_name || s.toPlayer || '',
                        Number(s.amount) || 0,
                        Number(s.initialAmount || s.initial_amount || s.amount) || 0,
                        (s.paid || s.isPaid) ? 1 : 0,
                        s.timestamp ?? s.created_at ?? now,
                        newSettlementId,
                        now
                    ]
                );
            }
        }

        // 8. Insert Entry Fees
        for (const ef of entryFees) {
            const efCandidateId = ef.server_id || ef.serverId || ef.id;
            const existingEf = efCandidateId ? await get('SELECT id FROM entry_fee_records WHERE (id = ? OR server_id = ?)', [efCandidateId, efCandidateId]) : null;
            if (!existingEf) {
                const newEfId = crypto.randomUUID();
                idMapping[ef.id] = newEfId;
                const mappedTableId = idMapping[ef.tableId || ef.table_id] || ef.tableId || ef.table_id || targetGroupId;
                const efUserId = ef.userId || ef.user_id || null;

                await run(
                    `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, user_id, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [
                        newEfId,
                        targetGroupId,
                        mappedTableId,
                        ef.tableName || ef.table_name || 'Table',
                        efUserId,
                        ef.playerName || ef.player_name || '',
                        Number(ef.amount) || 0,
                        ef.paid ? 1 : 0,
                        ef.timestamp ?? ef.created_at ?? now,
                        newEfId,
                        now
                    ]
                );
            }
        }

        emitToGroup(targetGroupId, 'group_updated', {
            groupId: targetGroupId,
            name: group.name.trim(),
            inviteCode
        });

        return res.status(200).json({
            message: 'Group published and synced successfully',
            groupId: targetGroupId,
            inviteCode,
            idMapping
        });
    } catch (error) {
        console.error('Error publishing group:', error);
        return res.status(500).json({ error: 'Internal server error while publishing group' });
    }
};

router.post('/import', authenticateToken, handleImportOrPublishGroup);
router.post('/publish', authenticateToken, handleImportOrPublishGroup);

/**
 * GET /api/groups/:id/invite-code
 * (Requires Auth + role='ADMIN')
 * Return the invite code for a group (accessible by the creator or admins)
 */
router.get('/:id/invite-code', authenticateToken, requireAdmin, async (req, res) => {
    try {
        const groupId = req.params.id;

        const group = await get(
            'SELECT * FROM groups WHERE id = ? AND is_deleted = 0',
            [groupId]
        );

        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        // Check if the requesting admin created the group (if created_by is set)
        if (group.created_by && group.created_by !== req.user.id) {
            return res.status(403).json({ error: 'Forbidden: Only the group creator can view the invite code' });
        }

        return res.status(200).json({
            groupId: group.id,
            inviteCode: group.invite_code
        });
    } catch (error) {
        console.error('Error fetching invite code:', error);
        return res.status(500).json({ error: 'Internal server error while fetching invite code' });
    }
});

/**
 * POST /api/groups/:id/invite-code
 * (Requires Auth + role='ADMIN')
 * Sync/update the invite code for a group (self-heal)
 */
router.post('/:id/invite-code', authenticateToken, requireAdmin, async (req, res) => {
    try {
        const groupId = req.params.id;
        const { inviteCode } = req.body;

        if (!inviteCode || !inviteCode.trim()) {
            return res.status(400).json({ error: 'inviteCode is required' });
        }

        const cleanCode = inviteCode.trim().toUpperCase();
        const now = Date.now();

        // Update group by id or server_id
        const result = await run(
            `UPDATE groups
             SET invite_code = ?, mode = 'ONLINE', updated_at = ?
             WHERE (id = ? OR server_id = ?) AND is_deleted = 0`,
            [cleanCode, now, groupId, groupId]
        );

        console.log("Synced invite code for group:", groupId, "to:", cleanCode, "changes:", result.changes);

        return res.status(200).json({
            message: 'Invite code synced',
            groupId,
            inviteCode: cleanCode
        });
    } catch (error) {
        console.error('Error syncing invite code:', error);
        return res.status(500).json({ error: 'Internal server error while syncing invite code' });
    }
});

/**
 * GET /api/groups/:id/members
 * Accessible to group members, group admins, and super admins.
 * Returns active (non-removed) group members with canonical displayName, @username, avatarId, role, joinedAt.
 */
router.get('/:id/members', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const group = await get(
            'SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0',
            [groupId, groupId]
        );
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const actualGroupId = group.id;
        const isSuperAdmin = req.user.role === 'SUPER_ADMIN';
        const isOwner = group.owner_user_id === req.user.id || group.created_by === req.user.id;
        const callerMember = await get(
            'SELECT * FROM group_members WHERE user_id = ? AND group_id = ? AND COALESCE(is_deleted, 0) = 0',
            [req.user.id, actualGroupId]
        );
        if (!isSuperAdmin && !isOwner && !callerMember) {
            return res.status(403).json({ error: 'Not a member of this group' });
        }

        const rows = await all(
            `SELECT u.id AS user_id, u.username, u.display_name, u.avatar_id, u.role AS global_role,
                    gm.role AS group_role, gm.joined_at
             FROM group_members gm
             INNER JOIN users u ON gm.user_id = u.id
             WHERE gm.group_id = ? AND COALESCE(gm.is_deleted, 0) = 0`,
            [actualGroupId]
        );

        const members = rows
            .map(r => {
                const displayName = (r.display_name && r.display_name.trim()) || r.username || 'Player';
                const memberIsOwner = group.owner_user_id === r.user_id || group.created_by === r.user_id;
                const effectiveRole = memberIsOwner
                    ? 'ADMIN'
                    : (r.group_role === 'ADMIN' || r.group_role === 'SUPER_ADMIN' ? 'ADMIN' : 'MEMBER');
                return {
                    userId: r.user_id,
                    user_id: r.user_id,
                    username: r.username,
                    displayName,
                    display_name: displayName,
                    avatarId: r.avatar_id || null,
                    avatar_id: r.avatar_id || null,
                    role: effectiveRole,
                    isOwner: memberIsOwner,
                    joinedAt: r.joined_at,
                    joined_at: r.joined_at
                };
            })
            .sort((a, b) => a.displayName.localeCompare(b.displayName, undefined, { sensitivity: 'base' }));

        return res.status(200).json({
            groupId: actualGroupId,
            groupName: group.name,
            members
        });
    } catch (error) {
        console.error('Error fetching group members:', error);
        return res.status(500).json({ error: 'Internal server error while fetching group members' });
    }
});

/**
 * GET /api/groups/by-invite/:code
 * (Requires Auth)
 * Inspect group metadata & player claim status before joining
 */
router.get('/by-invite/:code', authenticateToken, async (req, res) => {
    try {
        const cleanCode = (req.params.code || '').trim().toUpperCase();
        if (!cleanCode) {
            return res.status(400).json({ error: 'Invite code is required' });
        }

        const group = await get(
            'SELECT * FROM groups WHERE UPPER(TRIM(invite_code)) = UPPER(TRIM(?)) AND is_deleted = 0',
            [cleanCode]
        );

        if (!group) {
            return res.status(404).json({ error: 'Group not found with that invite code' });
        }

        const groupId = group.id;
        const userId = req.user.id;

        const players = await getGroupUniquePlayers(groupId, userId);
        const hasUnclaimedPlayers = players.some(p => !p.isClaimed);
        const userHasPlayer = players.some(p => p.isMe);
        const claimedPlayer = players.find(p => p.isMe);

        return res.status(200).json({
            groupId: group.id,
            name: group.name,
            mode: group.mode || 'ONLINE',
            hasUnclaimedPlayers,
            userHasPlayer,
            claimedPlayerName: claimedPlayer ? claimedPlayer.name : null
        });
    } catch (error) {
        console.error('Error fetching group by invite code:', error);
        return res.status(500).json({ error: 'Internal server error while inspecting invite code' });
    }
});

/**
 * POST /api/groups/join
 * Join a group using its unique invite_code
 */
router.post('/join', authenticateToken, async (req, res) => {
    try {
        const { invite_code } = req.body;

        const cleanCode = (invite_code || '').trim().toUpperCase();
        console.log("Join attempt with code:", cleanCode);

        const group = await get(
            'SELECT * FROM groups WHERE UPPER(TRIM(invite_code)) = UPPER(TRIM(?)) AND is_deleted = 0',
            [cleanCode]
        );

        console.log("Join attempt with code:", cleanCode, "found group:", group ? group.id : null);

        if (!group) {
            return res.status(404).json({ error: 'Group not found with that invite code' });
        }

        const userId = req.user.id;
        const groupId = group.id;

        // Check if user is already a member
        const existingMembership = await get(
            'SELECT * FROM group_members WHERE user_id = ? AND group_id = ?',
            [userId, groupId]
        );

        if (existingMembership) {
            return res.status(200).json({
                message: 'Already a member of this group',
                group: {
                    id: group.id,
                    name: group.name,
                    invite_code: group.invite_code,
                    mode: group.mode || 'ONLINE',
                    joined_at: existingMembership.joined_at
                }
            });
        }

        const joinedAt = Date.now();
        await run(
            'INSERT INTO group_members (user_id, group_id, joined_at) VALUES (?, ?, ?)',
            [userId, groupId, joinedAt]
        );

        return res.status(200).json({
            message: 'Joined group successfully',
            group: {
                id: group.id,
                name: group.name,
                invite_code: group.invite_code,
                mode: group.mode || 'ONLINE',
                joined_at: joinedAt
            }
        });
    } catch (error) {
        console.error('Error joining group:', error);
        return res.status(500).json({ error: 'Internal server error while joining group' });
    }
});

/**
 * GET /api/groups/my-groups
 * List groups for the authenticated user:
 * - If user is ADMIN: returns all groups created by them or joined by them
 * - If user is PLAYER: returns all groups joined by them
 */
router.get('/my-groups', authenticateToken, async (req, res) => {
    try {
        const userId = req.user.id;
        const userRole = req.user.role;
        const username = req.user.username;

        let groups;
        if (userRole === 'SUPER_ADMIN') {
            groups = await all(
                `SELECT DISTINCT g.id, g.name, g.invite_code, g.mode, g.owner_user_id, g.created_by, g.created_at, g.server_id, g.updated_at,
                    (SELECT COUNT(*) FROM group_members WHERE group_id = g.id) as member_count,
                    (g.owner_user_id = ? OR g.created_by = ?) as is_creator
                 FROM groups g
                 WHERE g.is_deleted = 0
                 ORDER BY g.name ASC`,
                [userId, userId]
            );
        } else if (userRole === 'ADMIN') {
            groups = await all(
                `SELECT DISTINCT g.id, g.name, g.invite_code, g.mode, g.owner_user_id, g.created_by, g.created_at, g.server_id, g.updated_at, gm.joined_at,
                    (SELECT COUNT(*) FROM group_members WHERE group_id = g.id) as member_count,
                    (g.owner_user_id = ? OR g.created_by = ?) as is_creator
                 FROM groups g
                 LEFT JOIN group_members gm ON g.id = gm.group_id AND gm.user_id = ?
                 WHERE (g.owner_user_id = ? OR g.created_by = ? OR gm.user_id = ?) AND g.is_deleted = 0
                 ORDER BY g.name ASC`,
                [userId, userId, userId, userId, userId, userId]
            );
        } else {
            groups = await all(
                `SELECT g.id, g.name, g.invite_code, g.mode, g.owner_user_id, g.created_by, g.created_at, g.server_id, g.updated_at, gm.joined_at,
                    (SELECT COUNT(*) FROM group_members WHERE group_id = g.id) as member_count,
                    (g.owner_user_id = ? OR g.created_by = ?) as is_creator
                 FROM groups g
                 INNER JOIN group_members gm ON g.id = gm.group_id
                 WHERE gm.user_id = ? AND g.is_deleted = 0
                 ORDER BY g.name ASC`,
                [userId, userId, userId]
            );
        }

        for (const g of groups) {
            const buyIns = await get(
                `SELECT COALESCE(SUM(b.amount), 0) as total
                 FROM buy_ins b
                 JOIN players p ON b.player_id = p.id
                 JOIN tables t ON p.table_id = t.id
                 WHERE t.group_id = ? AND (p.user_id = ? OR p.name = ?) AND b.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
                [g.id, userId, username]
            );
            const exits = await get(
                `SELECT COALESCE(SUM(e.amount), 0) as total
                 FROM exit_records e
                 JOIN players p ON e.player_id = p.id
                 JOIN tables t ON p.table_id = t.id
                 WHERE t.group_id = ? AND (p.user_id = ? OR p.name = ?) AND e.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
                [g.id, userId, username]
            );
            const paid = await get(
                `SELECT COALESCE(SUM(amount), 0) as total FROM payments WHERE group_id = ? AND from_player = ? AND is_deleted = 0`,
                [g.id, username]
            );
            const received = await get(
                `SELECT COALESCE(SUM(amount), 0) as total FROM payments WHERE group_id = ? AND to_player = ? AND is_deleted = 0`,
                [g.id, username]
            );
            const netGame = (exits?.total || 0) - (buyIns?.total || 0);
            const netPayments = (paid?.total || 0) - (received?.total || 0);
            g.net_balance = netGame + netPayments;
            g.member_count = Number(g.member_count) || 0;
            g.is_creator = Boolean(g.is_creator);
        }

        return res.status(200).json({ groups });
    } catch (error) {
        console.error('Error fetching user groups:', error);
        return res.status(500).json({ error: 'Internal server error while fetching groups' });
    }
});

/**
 * GET /api/groups/:id/my-stats
 * Calculate personal stats for the logged-in user in that group
 */
router.get('/:id/my-stats', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const userId = req.user.id;
        const username = req.user.username;

        const group = await get(
            'SELECT * FROM groups WHERE id = ? AND is_deleted = 0',
            [groupId]
        );

        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        // Calculate Overall Group Totals across all tables in this group
        const groupBuyInsRow = await get(
            `SELECT COALESCE(SUM(b.amount), 0) as total
             FROM buy_ins b
             JOIN players p ON b.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND b.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
            [groupId]
        );
        const totalGroupBuyIns = groupBuyInsRow ? Number(groupBuyInsRow.total) : 0;

        const groupExitsRow = await get(
            `SELECT COALESCE(SUM(e.amount), 0) as total
             FROM exit_records e
             JOIN players p ON e.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND e.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
            [groupId]
        );
        const totalGroupExits = groupExitsRow ? Number(groupExitsRow.total) : 0;
        const totalGroupBalance = totalGroupBuyIns - totalGroupExits;

        // Get all player names associated with this user in this group
        const linkedNames = await all(
            `SELECT DISTINCT p.name FROM players p
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND (p.user_id = ? OR p.name = ?) AND p.is_deleted = 0 AND t.is_deleted = 0`,
            [groupId, userId, username]
        );
        const nameList = Array.from(new Set([username, ...linkedNames.map(r => r.name)]));
        const placeholders = nameList.map(() => '?').join(',');

        // 1. Tables count
        const tablesResult = await get(
            `SELECT COUNT(DISTINCT t.id) as tables_count
             FROM tables t
             JOIN players p ON p.table_id = t.id
             WHERE t.group_id = ? AND (p.user_id = ? OR p.name IN (${placeholders})) AND t.is_deleted = 0 AND p.is_deleted = 0`,
            [groupId, userId, ...nameList]
        );
        const tablesPlayed = tablesResult ? tablesResult.tables_count : 0;

        // 2. Total Buy-ins
        const buyInsResult = await get(
            `SELECT COALESCE(SUM(b.amount), 0) as total_buy_ins
             FROM buy_ins b
             JOIN players p ON b.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND (p.user_id = ? OR p.name IN (${placeholders})) AND b.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
            [groupId, userId, ...nameList]
        );
        const totalBuyIns = buyInsResult ? Number(buyInsResult.total_buy_ins) : 0;

        // 3. Total Exits
        const exitsResult = await get(
            `SELECT COALESCE(SUM(e.amount), 0) as total_exits
             FROM exit_records e
             JOIN players p ON e.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND (p.user_id = ? OR p.name IN (${placeholders})) AND e.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
            [groupId, userId, ...nameList]
        );
        const totalExits = exitsResult ? Number(exitsResult.total_exits) : 0;

        // 4. Payments sent
        const paymentsSentResult = await get(
            `SELECT COALESCE(SUM(amount), 0) as payments_sent
             FROM payments
             WHERE group_id = ? AND from_player IN (${placeholders}) AND is_deleted = 0`,
            [groupId, ...nameList]
        );
        const paymentsSent = paymentsSentResult ? Number(paymentsSentResult.payments_sent) : 0;

        // 5. Payments received
        const paymentsReceivedResult = await get(
            `SELECT COALESCE(SUM(amount), 0) as payments_received
             FROM payments
             WHERE group_id = ? AND to_player IN (${placeholders}) AND is_deleted = 0`,
            [groupId, ...nameList]
        );
        const paymentsReceived = paymentsReceivedResult ? Number(paymentsReceivedResult.payments_received) : 0;

        // Calculations
        const totalPayments = paymentsSent + paymentsReceived;
        const netGameBalance = totalExits - totalBuyIns;
        let currentBalance = netGameBalance + paymentsSent - paymentsReceived;

        // Server-calculated live balance
        const myBalance = currentBalance;
        const myBuyIns = totalBuyIns;
        const myExits = totalExits;

        // 6. Recent Transactions
        const recentBuyIns = await all(
            `SELECT b.id, 'BUY_IN' as type, b.amount, b.note, b.created_at as timestamp, t.name as table_name
             FROM buy_ins b
             JOIN players p ON b.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND (p.user_id = ? OR p.name IN (${placeholders})) AND b.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0
             ORDER BY b.created_at DESC
             LIMIT 10`,
            [groupId, userId, ...nameList]
        );

        const recentExits = await all(
            `SELECT e.id, 'EXIT' as type, e.amount, e.note, e.created_at as timestamp, t.name as table_name
             FROM exit_records e
             JOIN players p ON e.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND (p.user_id = ? OR p.name IN (${placeholders})) AND e.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0
             ORDER BY e.created_at DESC
             LIMIT 10`,
            [groupId, userId, ...nameList]
        );

        const recentPayments = await all(
            `SELECT p.id,
                    CASE WHEN p.from_player IN (${placeholders}) THEN 'PAYMENT_SENT' ELSE 'PAYMENT_RECEIVED' END as type,
                    p.amount,
                    p.from_player || ' -> ' || p.to_player as note,
                    p.created_at as timestamp,
                    'Settlement Payment' as table_name
             FROM payments p
             WHERE p.group_id = ? AND (p.from_player IN (${placeholders}) OR p.to_player IN (${placeholders})) AND p.is_deleted = 0
             ORDER BY p.created_at DESC
             LIMIT 10`,
            [...nameList, groupId, ...nameList, ...nameList]
        );

        const recentTransactions = [...recentBuyIns, ...recentExits, ...recentPayments]
            .sort((a, b) => b.timestamp - a.timestamp)
            .slice(0, 20);

        return res.status(200).json({
            groupId: group.id,
            groupName: group.name,
            username,
            balance: myBalance,
            myBalance,
            myBuyIns,
            myExits,
            currentBalance,
            netGameBalance,
            totalBuyIns: myBuyIns,
            totalExits: myExits,
            userTotalBuyIns: myBuyIns,
            userTotalExits: myExits,
            totalPayments,
            paymentsSent,
            paymentsReceived,
            tablesPlayed,
            recentTransactions
        });
    } catch (error) {
        console.error('Error fetching group stats:', error);
        return res.status(500).json({ error: 'Internal server error while fetching group stats' });
    }
});

/**
 * GET /api/groups/:id/tables
 * (Requires Auth)
 * Return all active tables for a specific group
 */
router.get('/:id/tables', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const userId = req.user?.id;

        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const isSuperAdmin = req.user?.role === 'SUPER_ADMIN';
        const isOwner = group.owner_user_id === userId || group.created_by === userId;
        const membership = await get('SELECT * FROM group_members WHERE user_id = ? AND (group_id = ? OR group_id = ?)', [userId, group.id, groupId]);
        const isGroupAdmin = isSuperAdmin || isOwner || (membership && (membership.role === 'ADMIN' || membership.role === 'SUPER_ADMIN'));

        // Current user identity names for matching seated player
        const myNames = new Set();
        if (req.user?.username) myNames.add(req.user.username.trim().toLowerCase());
        if (req.user?.display_name) myNames.add(req.user.display_name.trim().toLowerCase());

        if (userId) {
            const userClaimedPlayers = await all(
                `SELECT DISTINCT p.name FROM players p
                 JOIN tables t ON p.table_id = t.id
                 WHERE p.user_id = ? AND (t.group_id = ? OR t.group_id = ?) AND p.is_deleted = 0`,
                [userId, group.id, groupId]
            );
            for (const row of userClaimedPlayers) {
                if (row.name) myNames.add(row.name.trim().toLowerCase());
            }
        }

        const rawTables = await all(
            `SELECT t.*, 
                (SELECT COUNT(*) FROM players p WHERE p.table_id = t.id AND p.is_deleted = 0 AND p.status = 'ACTIVE') as playerCount
             FROM tables t
             WHERE (t.group_id = ? OR t.group_id = ?) AND t.is_deleted = 0
             ORDER BY t.created_at DESC`,
            [group.id, groupId]
        );

        // Fetch all active players for this group's tables
        const allPlayers = await all(
            `SELECT p.id, p.table_id, p.user_id, p.name, p.entry_fee_paid, p.status
             FROM players p
             JOIN tables t ON p.table_id = t.id
             WHERE (t.group_id = ? OR t.group_id = ?) AND p.is_deleted = 0`,
            [group.id, groupId]
        );

        // Fetch all active entry fee records for this group
        const allFeeRecords = await all(
            `SELECT id, table_id, user_id, player_name, paid, amount
             FROM entry_fee_records
             WHERE (group_id = ? OR group_id = ?) AND is_deleted = 0`,
            [group.id, groupId]
        );

        const playersByTable = new Map();
        for (const p of allPlayers) {
            if (!playersByTable.has(p.table_id)) playersByTable.set(p.table_id, []);
            playersByTable.get(p.table_id).push(p);
        }

        const feesByTable = new Map();
        for (const f of allFeeRecords) {
            if (!feesByTable.has(f.table_id)) feesByTable.set(f.table_id, []);
            feesByTable.get(f.table_id).push(f);
        }

        const matchFeeForPlayer = (tableFees, player) => {
            if (player.user_id) {
                const byUid = tableFees.find(f => f.user_id && String(f.user_id) === String(player.user_id));
                if (byUid) return byUid;
            }
            const normPlayerName = (player.name || '').trim().toLowerCase();
            return tableFees.find(f => (f.player_name || '').trim().toLowerCase() === normPlayerName);
        };

        const tables = rawTables.map(t => {
            const isClosed = t.status === 'CLOSED' || t.is_active === 0;
            const hasFee = Boolean((t.has_entry_fee === 1 || t.has_entry_fee === true || (t.entry_fee && Number(t.entry_fee) > 0)));
            const tablePlayers = playersByTable.get(t.id) || [];
            const tableFees = feesByTable.get(t.id) || [];

            // Find current user's player row if any
            let myPlayer = null;
            if (userId) {
                myPlayer = tablePlayers.find(p => p.user_id === userId) ||
                           tablePlayers.find(p => myNames.has((p.name || '').trim().toLowerCase()));
            }

            let myEntryFeePaid = null;
            if (hasFee && myPlayer) {
                const matchedFee = matchFeeForPlayer(tableFees, myPlayer);
                myEntryFeePaid = Boolean(myPlayer.entry_fee_paid || (matchedFee && matchedFee.paid));
            }

            const seatedCount = tablePlayers.length;
            const paidCount = hasFee
                ? tablePlayers.filter(p => {
                    const matchedFee = matchFeeForPlayer(tableFees, p);
                    return Boolean(p.entry_fee_paid || (matchedFee && matchedFee.paid));
                }).length
                : 0;

            const isHostOrAdmin = Boolean(isGroupAdmin || (t.creator_user_id && t.creator_user_id === userId));

            return {
                id: t.id,
                groupId: t.group_id,
                group_id: t.group_id,
                name: t.name,
                chipValue: t.chip_value,
                chip_value: t.chip_value,
                status: isClosed ? 'CLOSED' : 'ACTIVE',
                isActive: !isClosed,
                is_active: isClosed ? 0 : 1,
                hasEntryFee: Boolean(t.has_entry_fee),
                has_entry_fee: t.has_entry_fee,
                entryFee: t.entry_fee,
                entry_fee: t.entry_fee,
                myEntryFeePaid: myEntryFeePaid != null ? Boolean(myEntryFeePaid) : null,
                my_entry_fee_paid: myEntryFeePaid != null ? (myEntryFeePaid ? 1 : 0) : null,
                paidCount,
                seatedCount,
                entryFeePaidCount: paidCount,
                entryFeeSeatedCount: seatedCount,
                entry_fee_paid_count: paidCount,
                entry_fee_seated_count: seatedCount,
                hasJoinedTable: Boolean(myPlayer),
                isHostOrAdmin,
                canManage: isHostOrAdmin,
                createdAt: t.created_at,
                created_at: t.created_at,
                closedAt: t.closed_at,
                closed_at: t.closed_at,
                playerCount: Number(t.playerCount) || 0
            };
        });

        return res.status(200).json({ tables, canManage: Boolean(isGroupAdmin), isAdmin: Boolean(isGroupAdmin) });
    } catch (error) {
        console.error('Error fetching group tables:', error);
        return res.status(500).json({ error: 'Internal server error while fetching group tables' });
    }
});

/**
 * Helper to get deduplicated player identities for a group.
 * Matches offline semantics:
 * - Deduplicate by COALESCE(user_id, lower(trim(name)))
 * - Representative row = the row with MAX(created_at) for that identity
 * - Returns id, name, status, user_id, balance, totalBuyIns, totalExits, etc.
 * - Balances and history are aggregated across ALL rows of that identity.
 */
async function getGroupUniquePlayers(groupId, currentUserId = null, options = {}) {
    const includeRemoved = Boolean(options.includeRemoved);

    const rawPlayers = await all(
        `SELECT p.id, p.table_id, p.user_id, p.name, p.status, p.created_at, p.entry_fee_paid,
                u.username as user_username, u.display_name as user_display_name, u.avatar_id as user_avatar_id
         FROM players p
         JOIN tables t ON p.table_id = t.id
         LEFT JOIN users u ON p.user_id = u.id
         WHERE t.group_id = ? AND p.is_deleted = 0 AND t.is_deleted = 0
         ORDER BY p.created_at DESC`,
        [groupId]
    );

    const memberRows = await all(
        `SELECT gm.user_id, COALESCE(gm.is_deleted, 0) AS is_deleted,
                u.username, u.display_name, u.avatar_id
         FROM group_members gm
         JOIN users u ON u.id = gm.user_id
         WHERE gm.group_id = ?`,
        [groupId]
    );

    const removedUserIds = new Set();
    const userProfileMap = new Map();
    const nameToUserId = new Map();

    for (const m of memberRows) {
        if (m.is_deleted === 1) {
            removedUserIds.add(String(m.user_id));
        }
        const canonicalDisplay = (m.display_name && m.display_name.trim()) || m.username || '';
        userProfileMap.set(String(m.user_id), {
            username: m.username || null,
            displayName: canonicalDisplay,
            avatarId: m.avatar_id || null
        });
        [m.username, m.display_name].forEach(n => {
            const clean = (n || '').trim().toLowerCase();
            if (clean && !nameToUserId.has(clean)) nameToUserId.set(clean, m.user_id);
        });
    }

    for (const p of rawPlayers) {
        if (p.user_id) {
            if (!userProfileMap.has(String(p.user_id))) {
                const canonicalDisplay = (p.user_display_name && p.user_display_name.trim()) || p.user_username || (p.name || '').trim();
                userProfileMap.set(String(p.user_id), {
                    username: p.user_username || null,
                    displayName: canonicalDisplay,
                    avatarId: p.user_avatar_id || null
                });
            }
            [p.name, p.user_username, p.user_display_name].forEach(n => {
                const clean = (n || '').trim().toLowerCase();
                if (clean && !nameToUserId.has(clean)) nameToUserId.set(clean, p.user_id);
            });
        }
    }

    // Group rows by identity: COALESCE(user_id, lower(trim(name)))
    const identityMap = new Map();

    for (const p of rawPlayers) {
        const cleanName = (p.name || '').trim().toLowerCase();
        const effectiveUserId = p.user_id || nameToUserId.get(cleanName) || null;
        const identityKey = effectiveUserId ? `user:${effectiveUserId}` : `name:${cleanName}`;

        if (!identityMap.has(identityKey)) {
            identityMap.set(identityKey, {
                repRow: p, // first row is MAX(created_at) because ORDER BY p.created_at DESC
                effectiveUserId,
                rows: [p],
                playerIds: [p.id],
                names: new Set([p.name.trim()])
            });
        } else {
            const entry = identityMap.get(identityKey);
            entry.rows.push(p);
            entry.playerIds.push(p.id);
            entry.names.add(p.name.trim());
            if (!entry.effectiveUserId && effectiveUserId) {
                entry.effectiveUserId = effectiveUserId;
            }
            if (p.created_at > entry.repRow.created_at) {
                entry.repRow = p;
            }
        }
    }

    // Also check players from payments table
    const paymentPlayerRows = await all(
        `SELECT DISTINCT from_player as name FROM payments WHERE group_id = ? AND is_deleted = 0
         UNION
         SELECT DISTINCT to_player as name FROM payments WHERE group_id = ? AND is_deleted = 0`,
        [groupId, groupId]
    );

    for (const r of paymentPlayerRows) {
        const cleanName = (r.name || '').trim().toLowerCase();
        if (!cleanName) continue;
        const effectiveUserId = nameToUserId.get(cleanName) || null;
        const identityKey = effectiveUserId ? `user:${effectiveUserId}` : `name:${cleanName}`;

        if (!identityMap.has(identityKey)) {
            const placeholderRow = {
                id: null,
                table_id: null,
                user_id: effectiveUserId,
                name: r.name.trim(),
                status: 'ACTIVE',
                created_at: 0,
                entry_fee_paid: 0,
                user_username: null
            };
            identityMap.set(identityKey, {
                repRow: placeholderRow,
                effectiveUserId,
                rows: [],
                playerIds: [],
                names: new Set([r.name.trim()])
            });
        } else {
            identityMap.get(identityKey).names.add(r.name.trim());
        }
    }

    // Pre-fetch all buy-ins and exits for this group
    const groupBuyIns = await all(
        `SELECT b.player_id, COALESCE(SUM(b.amount), 0) as total
         FROM buy_ins b
         JOIN players p ON b.player_id = p.id
         JOIN tables t ON p.table_id = t.id
         WHERE t.group_id = ? AND b.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0
         GROUP BY b.player_id`,
        [groupId]
    );
    const buyInMap = new Map();
    for (const b of groupBuyIns) {
        buyInMap.set(b.player_id, Number(b.total) || 0);
    }

    const groupExits = await all(
        `SELECT e.player_id, COALESCE(SUM(e.amount), 0) as total
         FROM exit_records e
         JOIN players p ON e.player_id = p.id
         JOIN tables t ON p.table_id = t.id
         WHERE t.group_id = ? AND e.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0
         GROUP BY e.player_id`,
        [groupId]
    );
    const exitMap = new Map();
    for (const e of groupExits) {
        exitMap.set(e.player_id, Number(e.total) || 0);
    }

    const groupPayments = await all(
        `SELECT from_player, to_player, COALESCE(amount, 0) as amount
         FROM payments
         WHERE group_id = ? AND is_deleted = 0`,
        [groupId]
    );

    const uniquePlayers = [];

    for (const [, entry] of identityMap.entries()) {
        const { repRow, effectiveUserId, rows, playerIds, names } = entry;

        if (!includeRemoved && effectiveUserId && removedUserIds.has(String(effectiveUserId))) {
            continue;
        }

        const profile = effectiveUserId ? userProfileMap.get(String(effectiveUserId)) : null;
        if (profile) {
            if (profile.username) names.add(profile.username);
            if (profile.displayName) names.add(profile.displayName);
        }

        let totalBuyIns = 0;
        let totalExits = 0;
        for (const pid of playerIds) {
            totalBuyIns += (buyInMap.get(pid) || 0);
            totalExits += (exitMap.get(pid) || 0);
        }

        const nameList = Array.from(names).map(n => n.toLowerCase());
        let paymentsSent = 0;
        let paymentsReceived = 0;
        for (const pm of groupPayments) {
            const fromLower = (pm.from_player || '').trim().toLowerCase();
            const toLower = (pm.to_player || '').trim().toLowerCase();
            if (nameList.includes(fromLower)) {
                paymentsSent += Number(pm.amount) || 0;
            }
            if (nameList.includes(toLower)) {
                paymentsReceived += Number(pm.amount) || 0;
            }
        }

        const balance = (totalExits - totalBuyIns) + (paymentsSent - paymentsReceived);
        const isMe = Boolean(currentUserId && effectiveUserId && String(effectiveUserId) === String(currentUserId));
        const canonicalName = (profile && profile.displayName) || (repRow.user_display_name && repRow.user_display_name.trim()) || repRow.user_username || repRow.name.trim();
        const canonicalUsername = (profile && profile.username) || repRow.user_username || null;
        const canonicalAvatarId = (profile && profile.avatarId) || repRow.user_avatar_id || null;

        uniquePlayers.push({
            id: repRow.id,
            name: canonicalName,
            displayName: canonicalName,
            display_name: canonicalName,
            status: repRow.status || 'ACTIVE',
            userId: effectiveUserId,
            user_id: effectiveUserId,
            username: canonicalUsername || canonicalName,
            accountUsername: canonicalUsername,
            avatarId: canonicalAvatarId,
            avatar_id: canonicalAvatarId,
            isClaimed: Boolean(effectiveUserId),
            isMe: isMe,
            createdAt: repRow.created_at,
            created_at: repRow.created_at,
            sessionCount: rows.length,
            totalBuyIns,
            total_buy_ins: totalBuyIns,
            totalExits,
            total_exits: totalExits,
            paymentsSent,
            paymentsReceived,
            balance
        });
    }

    return uniquePlayers;
}

/**
 * Helper to calculate all player balances in a group (deduplicated)
 */
async function calculateGroupBalances(groupId, currentUserId = null, options = {}) {
    const players = await getGroupUniquePlayers(groupId, currentUserId, options);
    return players.map(p => ({
        id: p.id,
        playerId: p.id,
        userId: p.userId,
        username: p.displayName || p.name,
        accountUsername: p.accountUsername || null,
        displayName: p.displayName || p.name,
        name: p.displayName || p.name,
        avatarId: p.avatarId || null,
        avatar_id: p.avatarId || null,
        totalBuyIns: p.totalBuyIns,
        totalExits: p.totalExits,
        paymentsSent: p.paymentsSent,
        paymentsReceived: p.paymentsReceived,
        balance: p.balance,
        isMe: p.isMe
    })).sort((a, b) => b.balance - a.balance);
}

/**
 * GET /api/groups/:id/balances
 * (Requires Auth)
 * Return calculated balances for all players in this group (checking synced snapshot first)
 */
router.get('/:id/balances', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const userId = req.user?.id;

        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const balances = await calculateGroupBalances(group.id, userId);
        return res.status(200).json({ balances });
    } catch (error) {
        console.error('Error fetching group balances:', error);
        return res.status(500).json({ error: 'Internal server error while fetching group balances' });
    }
});

/**
 * POST /api/groups/:id/sync-balances
 * (Requires Auth)
 * Snapshot player balances pushed directly from Android app
 */
router.post('/:id/sync-balances', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const balances = req.body.balances || [];

        console.log("=== BALANCES SYNC ===");
        console.log("Group ID:", groupId);
        console.log("Balances count:", balances.length);
        console.log("Data:", JSON.stringify(balances, null, 2));

        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            console.error(`Group not found for balance sync: ${groupId}`);
            return res.status(404).json({ error: 'Group not found' });
        }

        if (!Array.isArray(balances)) {
            return res.status(400).json({ error: 'balances array is required' });
        }

        const now = Date.now();
        await run('DELETE FROM synced_balances WHERE group_id = ?', [groupId]);

        for (const b of balances) {
            const username = (b.username || b.playerName || b.name || '').trim();
            const balance = Number(b.balance) || 0;
            const userId = b.userId || null;

            if (username) {
                const id = crypto.randomUUID();
                await run(
                    `INSERT INTO synced_balances (id, group_id, user_id, username, balance, updated_at)
                     VALUES (?, ?, ?, ?, ?, ?)`,
                    [id, groupId, userId, username, balance, now]
                );
            }
        }

        console.log(`Successfully synced ${balances.length} balances for group ${groupId}`);
        return res.status(200).json({ message: 'Balances synced successfully' });
    } catch (error) {
        console.error('Error syncing balances:', error);
        return res.status(500).json({ error: 'Internal server error while syncing balances' });
    }
});

/**
 * Minimal-transfers greedy max-max settlement algorithm
 * with debt absorption / matching rule:
 * - NEVER split a debt across multiple creditors while any single creditor can absorb it fully.
 * - At most (n-1) transfers.
 *
 * @param {Array<{ name: string, balance?: number, net?: number }>} playerNets
 * @returns {Array<{ payerName: string, receiverName: string, amount: number }>}
 */
function computeSettlementPlan(playerNets) {
    const debtors = [];
    const creditors = [];

    for (const p of playerNets) {
        const net = Math.round(Number(p.net ?? p.balance) || 0);
        const name = (p.name || p.username || p.playerName || '').trim();
        if (!name) continue;
        if (net < 0) {
            debtors.push({ name, debt: -net });
        } else if (net > 0) {
            creditors.push({ name, credit: net });
        }
    }

    const transfers = [];

    while (debtors.length > 0 && creditors.length > 0) {
        debtors.sort((a, b) => b.debt - a.debt);
        creditors.sort((a, b) => b.credit - a.credit);

        // 1. Check for exact match (debt == credit)
        let matched = false;
        for (let dIdx = 0; dIdx < debtors.length; dIdx++) {
            const d = debtors[dIdx];
            const cIdx = creditors.findIndex(c => c.credit === d.debt);
            if (cIdx !== -1) {
                const c = creditors[cIdx];
                transfers.push({
                    payerName: d.name,
                    receiverName: c.name,
                    amount: d.debt
                });
                debtors.splice(dIdx, 1);
                creditors.splice(cIdx, 1);
                matched = true;
                break;
            }
        }
        if (matched) continue;

        // 2. Rule: NEVER split a debt across multiple creditors while any single creditor can absorb it fully.
        let absorbed = false;
        for (let dIdx = 0; dIdx < debtors.length; dIdx++) {
            const d = debtors[dIdx];
            const cIdx = creditors.findIndex(c => c.credit >= d.debt);
            if (cIdx !== -1) {
                const c = creditors[cIdx];
                transfers.push({
                    payerName: d.name,
                    receiverName: c.name,
                    amount: d.debt
                });
                c.credit -= d.debt;
                debtors.splice(dIdx, 1);
                if (c.credit === 0) {
                    creditors.splice(cIdx, 1);
                }
                absorbed = true;
                break;
            }
        }
        if (absorbed) continue;

        // 3. Fallback to greedy max-max: largest debtor pays largest creditor min(debt, credit)
        const d = debtors[0];
        const c = creditors[0];
        const amount = Math.min(d.debt, c.credit);

        transfers.push({
            payerName: d.name,
            receiverName: c.name,
            amount
        });

        d.debt -= amount;
        c.credit -= amount;

        if (d.debt === 0) debtors.splice(0, 1);
        if (c.credit === 0) creditors.splice(0, 1);
    }

    return transfers;
}

function formatSettlementRecord(r) {
    return {
        id: r.id,
        debtorName: r.payer_name,
        creditorName: r.receiver_name,
        payerName: r.payer_name,
        fromPlayer: r.payer_name,
        receiverName: r.receiver_name,
        toPlayer: r.receiver_name,
        amount: Number(r.amount) || 0,
        initialAmount: Number(r.initial_amount || r.amount) || 0,
        isPaid: Boolean(r.paid),
        paid: Boolean(r.paid),
        timestamp: r.timestamp
    };
}

async function generateOrUpdateSettlementPlan(groupId, forceRegenerate = false) {
    const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
    if (!group) {
        throw new Error('Group not found');
    }

    const existingRecords = await all(
        `SELECT * FROM settlement_records WHERE group_id = ? AND paid = 0 AND is_deleted = 0 ORDER BY timestamp ASC, id ASC`,
        [groupId]
    );

    if (!forceRegenerate && existingRecords && existingRecords.length > 0) {
        return existingRecords;
    }

    // Calculate balances
    const balances = await calculateGroupBalances(groupId);
    const plan = computeSettlementPlan(balances);

    // If forceRegenerate: REPLACES old unpaid settlement_records
    await run(
        `DELETE FROM settlement_records WHERE group_id = ? AND paid = 0`,
        [groupId]
    );

    // Fetch already paid settlement records to preserve paid status
    const paidRecords = await all(
        `SELECT payer_name, receiver_name, amount FROM settlement_records WHERE group_id = ? AND paid = 1 AND is_deleted = 0`,
        [groupId]
    );

    const now = Date.now();
    for (const t of plan) {
        const isAlreadyPaid = paidRecords.some(pr =>
            pr.payer_name?.toLowerCase().trim() === t.payerName?.toLowerCase().trim() &&
            pr.receiver_name?.toLowerCase().trim() === t.receiverName?.toLowerCase().trim() &&
            Number(pr.amount) === Number(t.amount)
        );

        if (!isAlreadyPaid) {
            const id = crypto.randomUUID();
            await run(
                `INSERT INTO settlement_records (id, group_id, table_id, table_name, payer_name, receiver_name, amount, initial_amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 1, 0)`,
                [id, groupId, groupId, 'Group Settlement', t.payerName, t.receiverName, t.amount, t.amount, now, id, now]
            );
        }
    }

    return all(
        `SELECT * FROM settlement_records WHERE group_id = ? AND paid = 0 AND is_deleted = 0 ORDER BY timestamp ASC, id ASC`,
        [groupId]
    );
}

/**
 * GET /api/groups/:id/settlement-plan and GET /api/groups/:id/settlement
 * (Requires Auth)
 * Return pending settlement plan (unpaid transfers only). Generates on demand if empty.
 */
const handleGetSettlementPlan = async (req, res) => {
    try {
        const groupId = req.params.id;
        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const records = await generateOrUpdateSettlementPlan(groupId, false);
        const unpaidRecords = (records || []).filter(r => Number(r.paid) === 0);
        const settlement = unpaidRecords.map(formatSettlementRecord);
        return res.status(200).json({ settlement });
    } catch (error) {
        console.error('Error fetching settlement plan:', error);
        return res.status(500).json({ error: 'Internal server error while fetching settlement plan' });
    }
};

router.get('/:id/settlement-plan', authenticateToken, handleGetSettlementPlan);
router.get('/:id/settlement', authenticateToken, handleGetSettlementPlan);

/**
 * POST /api/groups/:id/settlement/regenerate and POST /api/groups/:id/settlement-plan/regenerate
 * (Requires Auth)
 * Regenerate settlement plan (replaces unpaid settlement_records) and broadcasts settlement_done.
 */
const handleRegenerateSettlement = async (req, res) => {
    try {
        const groupId = req.params.id;
        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const records = await generateOrUpdateSettlementPlan(groupId, true);
        const settlement = (records || []).map(formatSettlementRecord);
        emitToGroup(groupId, 'settlement_done', { groupId });
        return res.status(200).json({ message: 'Settlement plan regenerated successfully', settlement });
    } catch (error) {
        console.error('Error regenerating settlement plan:', error);
        return res.status(500).json({ error: 'Internal server error while regenerating settlement plan' });
    }
};

router.post('/:id/settlement/regenerate', authenticateToken, handleRegenerateSettlement);
router.post('/:id/settlement-plan/regenerate', authenticateToken, handleRegenerateSettlement);

/**
 * POST /api/groups/:id/settlement
 * (Requires Auth)
 * Sync/save settlement snapshot from Android app (idempotent replace of unpaid)
 */
router.post('/:id/settlement', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const settlements = req.body.settlement || req.body.settlements || [];

        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        if (req.body.regenerate === true || (!req.body.settlement && !req.body.settlements)) {
            const records = await generateOrUpdateSettlementPlan(groupId, true);
            emitToGroup(groupId, 'settlement_done', { groupId });
            const settlement = (records || []).map(formatSettlementRecord);
            return res.status(200).json({ message: 'Settlement plan regenerated successfully', settlement });
        }

        if (!Array.isArray(settlements)) {
            return res.status(400).json({ error: 'settlement array is required' });
        }

        const now = Date.now();
        // Replace unpaid settlement records
        await run('DELETE FROM settlement_records WHERE group_id = ? AND paid = 0', [groupId]);

        for (const s of settlements) {
            const settlementId = s.id || crypto.randomUUID();
            const payerName = (s.debtorName || s.payerName || s.fromPlayer || '').trim();
            const receiverName = (s.creditorName || s.receiverName || s.toPlayer || '').trim();
            const amount = Number(s.amount) || 0;
            const initialAmount = Number(s.initialAmount || s.amount) || 0;
            const isPaid = (s.isPaid === true || s.paid === true || s.paid === 1 || s.isPaid === 1) ? 1 : 0;

            if (payerName && receiverName && amount > 0) {
                const existing = await get('SELECT id, paid FROM settlement_records WHERE id = ?', [settlementId]);
                if (!existing) {
                    await run(
                        `INSERT INTO settlement_records (id, group_id, table_id, table_name, payer_name, receiver_name, amount, initial_amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                        [settlementId, groupId, s.tableId || groupId, s.tableName || 'Group Settlement', payerName, receiverName, amount, initialAmount, isPaid, s.timestamp || now, settlementId, now]
                    );
                }
            }
        }

        emitToGroup(groupId, 'settlement_done', { groupId });
        const records = await all('SELECT * FROM settlement_records WHERE group_id = ? AND paid = 0 AND is_deleted = 0 ORDER BY timestamp ASC, id ASC', [groupId]);
        const settlement = (records || []).map(formatSettlementRecord);
        return res.status(200).json({ message: 'Settlement plan synced successfully', settlement });
    } catch (error) {
        console.error('Error syncing settlement plan:', error);
        return res.status(500).json({ error: 'Internal server error while syncing settlement plan' });
    }
});

/**
 * Toggle / update paid status of a settlement record
 */
const handleToggleSettlementPaid = async (req, res) => {
    try {
        const groupId = req.params.id;
        const recordId = req.params.recordId || req.body.recordId || req.body.id;

        if (!recordId) {
            return res.status(400).json({ error: 'recordId is required' });
        }

        const record = await get(
            'SELECT * FROM settlement_records WHERE (id = ? OR server_id = ?) AND group_id = ? AND is_deleted = 0',
            [recordId, recordId, groupId]
        );

        if (!record) {
            return res.status(404).json({ error: 'Settlement record not found' });
        }

        const now = Date.now();
        const nextPaid = req.body.paid !== undefined ? (req.body.paid ? 1 : 0) : (record.paid ? 0 : 1);

        await run(
            'UPDATE settlement_records SET paid = ?, updated_at = ? WHERE id = ?',
            [nextPaid, now, record.id]
        );

        let createdPaymentId = null;
        if (nextPaid === 1) {
            // Check if payment row already created for this settlement transfer to ensure exactly once
            const existingPayment = await get(
                `SELECT id FROM payments 
                 WHERE group_id = ? AND UPPER(TRIM(from_player)) = UPPER(TRIM(?)) AND UPPER(TRIM(to_player)) = UPPER(TRIM(?)) AND amount = ? AND is_deleted = 0
                 AND created_at >= ?`,
                [groupId, record.payer_name, record.receiver_name, record.amount, now - 120000]
            );

            if (!existingPayment) {
                createdPaymentId = crypto.randomUUID();
                await run(
                    `INSERT INTO payments (id, group_id, from_player, to_player, amount, created_at, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                    [createdPaymentId, groupId, record.payer_name.trim(), record.receiver_name.trim(), Number(record.amount) || 0, now, createdPaymentId, now]
                );

                emitToGroup(groupId, 'payment_created', {
                    groupId,
                    paymentId: createdPaymentId,
                    fromPlayer: record.payer_name.trim(),
                    toPlayer: record.receiver_name.trim(),
                    amount: Number(record.amount) || 0
                });
            }
        }

        emitToGroup(groupId, 'settlement_done', { groupId, recordId: record.id, paid: Boolean(nextPaid) });
        return res.status(200).json({
            message: 'Settlement record updated',
            recordId: record.id,
            isPaid: Boolean(nextPaid),
            paid: Boolean(nextPaid),
            paymentId: createdPaymentId
        });
    } catch (error) {
        console.error('Error toggling settlement paid:', error);
        return res.status(500).json({ error: 'Internal server error while toggling settlement paid' });
    }
};

router.post('/:id/settlement/:recordId/toggle-paid', authenticateToken, handleToggleSettlementPaid);
router.post('/:id/settlement/toggle-paid', authenticateToken, handleToggleSettlementPaid);
router.patch('/:id/settlement/:recordId/paid', authenticateToken, handleToggleSettlementPaid);

/**
 * POST /api/groups/:id/payments
 * (Requires Auth)
 * Record a payment between two players in a group
 */
router.post('/:id/payments', authenticateToken, idempotencyGuard, async (req, res) => {
    try {
        const groupId = req.params.id;
        const { fromPlayer, toPlayer, amount } = req.body;

        if (!fromPlayer || !toPlayer || amount == null || Number(amount) <= 0) {
            return res.status(400).json({ error: 'fromPlayer, toPlayer, and positive amount are required' });
        }

        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const paymentId = crypto.randomUUID();
        const now = Date.now();
        const numAmount = Number(amount);

        await run(
            `INSERT INTO payments (id, group_id, from_player, to_player, amount, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
            [paymentId, groupId, fromPlayer.trim(), toPlayer.trim(), numAmount, now, paymentId, now]
        );

        await run(
            `UPDATE settlement_records 
             SET paid = 1, updated_at = ?
             WHERE group_id = ? AND payer_name = ? AND receiver_name = ? AND paid = 0`,
            [now, groupId, fromPlayer.trim(), toPlayer.trim()]
        );

        emitToGroup(groupId, 'payment_created', {
            groupId,
            paymentId,
            fromPlayer: fromPlayer.trim(),
            toPlayer: toPlayer.trim(),
            amount: numAmount
        });
        emitToGroup(groupId, 'settlement_done', { groupId });

        return res.status(201).json({ message: 'Payment recorded successfully', paymentId });
    } catch (error) {
        console.error('Error recording payment:', error);
        return res.status(500).json({ error: 'Internal server error while recording payment' });
    }
});

/**
 * GET /api/groups/:id/payments
 * (Requires Auth)
 * Return all active payments for a group (is_deleted = 0)
 */
router.get('/:id/payments', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const group = await get('SELECT id FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }
        const actualGroupId = group.id;

        const payments = await all(
            `SELECT id, group_id, from_player, to_player, amount, created_at, updated_at
             FROM payments
             WHERE (group_id = ? OR group_id = ?) AND is_deleted = 0
             ORDER BY created_at DESC`,
            [actualGroupId, groupId]
        );

        return res.status(200).json({
            payments: payments.map(p => ({
                id: p.id,
                groupId: p.group_id,
                group_id: p.group_id,
                fromPlayer: p.from_player,
                from_player: p.from_player,
                toPlayer: p.to_player,
                to_player: p.to_player,
                amount: p.amount,
                createdAt: p.created_at,
                created_at: p.created_at,
                updatedAt: p.updated_at,
                updated_at: p.updated_at
            }))
        });
    } catch (error) {
        console.error('Error fetching group payments:', error);
        return res.status(500).json({ error: 'Internal server error while fetching group payments' });
    }
});

/**
 * DELETE /api/groups/:id/payments/:paymentId
 * (Requires Auth)
 * Soft-delete a payment record (sets is_deleted = 1) and recompute balances live
 */
router.delete('/:id/payments/:paymentId', authenticateToken, async (req, res) => {
    try {
        const { id: groupId, paymentId } = req.params;
        const group = await get('SELECT id FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }
        const actualGroupId = group.id;

        const payment = await get(
            `SELECT * FROM payments WHERE (id = ? OR server_id = ?) AND (group_id = ? OR group_id = ?) AND is_deleted = 0`,
            [paymentId, paymentId, actualGroupId, groupId]
        );
        if (!payment) {
            return res.status(404).json({ error: 'Payment not found' });
        }

        const now = Date.now();
        await run(
            `UPDATE payments SET is_deleted = 1, updated_at = ? WHERE id = ?`,
            [now, payment.id]
        );

        emitToGroup(actualGroupId, 'payment_deleted', {
            groupId: actualGroupId,
            paymentId: payment.id
        });
        emitToGroup(actualGroupId, 'settlement_done', { groupId: actualGroupId });

        return res.status(200).json({
            message: 'Payment deleted successfully',
            paymentId: payment.id
        });
    } catch (error) {
        console.error('Error deleting payment:', error);
        return res.status(500).json({ error: 'Internal server error while deleting payment' });
    }
});

/**
 * PUT /api/groups/:id/payments/:paymentId
 * (Requires Auth)
 * Edit a payment record (amount, from_player, to_player) and recompute balances live
 */
router.put('/:id/payments/:paymentId', authenticateToken, async (req, res) => {
    try {
        const { id: groupId, paymentId } = req.params;
        const { amount, fromPlayer, toPlayer } = req.body;

        const group = await get('SELECT id FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }
        const actualGroupId = group.id;

        const payment = await get(
            `SELECT * FROM payments WHERE (id = ? OR server_id = ?) AND (group_id = ? OR group_id = ?) AND is_deleted = 0`,
            [paymentId, paymentId, actualGroupId, groupId]
        );
        if (!payment) {
            return res.status(404).json({ error: 'Payment not found' });
        }

        const newAmount = amount !== undefined ? Number(amount) : payment.amount;
        const newFrom = fromPlayer !== undefined ? fromPlayer.trim() : payment.from_player;
        const newTo = toPlayer !== undefined ? toPlayer.trim() : payment.to_player;

        if (isNaN(newAmount) || newAmount <= 0) {
            return res.status(400).json({ error: 'Payment amount must be a positive number' });
        }
        if (!newFrom || !newTo) {
            return res.status(400).json({ error: 'From and To players cannot be empty' });
        }

        const now = Date.now();
        await run(
            `UPDATE payments
             SET amount = ?, from_player = ?, to_player = ?, updated_at = ?
             WHERE id = ?`,
            [newAmount, newFrom, newTo, now, payment.id]
        );

        emitToGroup(actualGroupId, 'payment_updated', {
            groupId: actualGroupId,
            paymentId: payment.id,
            fromPlayer: newFrom,
            toPlayer: newTo,
            amount: newAmount
        });
        emitToGroup(actualGroupId, 'settlement_done', { groupId: actualGroupId });

        return res.status(200).json({
            message: 'Payment updated successfully',
            payment: {
                id: payment.id,
                groupId: actualGroupId,
                fromPlayer: newFrom,
                toPlayer: newTo,
                amount: newAmount,
                updatedAt: now
            }
        });
    } catch (error) {
        console.error('Error updating payment:', error);
        return res.status(500).json({ error: 'Internal server error while updating payment' });
    }
});

const entryFeeReconcileCache = new Map();
const ENTRY_FEE_RECONCILE_TTL_MS = 30000;

/**
 * Build a canonical identity resolver for a group's entry fees.
 * Resolves any user_id or legacy player_name (username, current display_name, or linked historical alias)
 * to a single canonical identity: { userId, key: 'user:<id>' | 'guest:<lowerName>', displayName, username, avatarId }.
 */
async function buildGroupEntryFeeIdentityResolver(actualGroupId, rawGroupId = actualGroupId) {
    const userProfileMap = new Map();
    const directAliasSets = new Map();
    const historyAliasSets = new Map();
    const tablePlayerUid = new Map();

    const addAlias = (map, rawName, uid) => {
        const norm = (rawName || '').trim().toLowerCase();
        if (!norm || !uid) return;
        if (!map.has(norm)) map.set(norm, new Set());
        map.get(norm).add(String(uid));
    };

    const registerProfile = (uid, username, displayName, avatarId) => {
        if (!uid) return;
        const idStr = String(uid);
        const cleanDisplay = (displayName && displayName.trim()) || (username && username.trim()) || '';
        const existing = userProfileMap.get(idStr);
        if (!existing) {
            userProfileMap.set(idStr, {
                userId: idStr,
                username: username || null,
                displayName: cleanDisplay,
                avatarId: avatarId || null
            });
        } else {
            if (!existing.username && username) existing.username = username;
            if (!existing.displayName && cleanDisplay) existing.displayName = cleanDisplay;
            if (!existing.avatarId && avatarId) existing.avatarId = avatarId;
        }
        addAlias(directAliasSets, username, idStr);
        addAlias(directAliasSets, displayName, idStr);
    };

    // 1. Active & past group members
    const memberRows = await all(
        `SELECT gm.user_id, u.username, u.display_name, u.avatar_id
         FROM group_members gm
         JOIN users u ON u.id = gm.user_id
         WHERE gm.group_id = ? OR gm.group_id = ?`,
        [actualGroupId, rawGroupId]
    );
    for (const m of memberRows) {
        registerProfile(m.user_id, m.username, m.display_name, m.avatar_id);
    }

    // 2. Linked players across this group's tables
    const linkedPlayers = await all(
        `SELECT p.table_id, t.server_id AS table_server_id, p.user_id, p.name,
                u.username, u.display_name, u.avatar_id
         FROM players p
         JOIN tables t ON (p.table_id = t.id OR p.table_id = t.server_id)
         LEFT JOIN users u ON u.id = p.user_id
         WHERE (t.group_id = ? OR t.group_id = ?) AND p.user_id IS NOT NULL AND p.is_deleted = 0 AND t.is_deleted = 0`,
        [actualGroupId, rawGroupId]
    );
    for (const lp of linkedPlayers) {
        registerProfile(lp.user_id, lp.username, lp.display_name, lp.avatar_id);
        addAlias(historyAliasSets, lp.name, lp.user_id);
        const norm = (lp.name || '').trim().toLowerCase();
        if (norm) {
            if (lp.table_id) tablePlayerUid.set(`${String(lp.table_id).trim()}::${norm}`, String(lp.user_id));
            if (lp.table_server_id) tablePlayerUid.set(`${String(lp.table_server_id).trim()}::${norm}`, String(lp.user_id));
        }
    }

    // 3. Linked entry fee records in this group
    const linkedFees = await all(
        `SELECT ef.user_id, ef.player_name, u.username, u.display_name, u.avatar_id
         FROM entry_fee_records ef
         LEFT JOIN users u ON u.id = ef.user_id
         WHERE (ef.group_id = ? OR ef.group_id = ?) AND ef.user_id IS NOT NULL AND ef.is_deleted = 0`,
        [actualGroupId, rawGroupId]
    );
    for (const lf of linkedFees) {
        registerProfile(lf.user_id, lf.username, lf.display_name, lf.avatar_id);
        addAlias(historyAliasSets, lf.player_name, lf.user_id);
    }

    const resolveAliasToUid = (rawName) => {
        const norm = (rawName || '').trim().toLowerCase();
        if (!norm) return null;
        const directSet = directAliasSets.get(norm);
        if (directSet && directSet.size === 1) return Array.from(directSet)[0];
        const histSet = historyAliasSets.get(norm);
        if (histSet && histSet.size === 1) return Array.from(histSet)[0];
        return null;
    };

    const resolveIdentity = ({ userId = null, playerName = '', tableId = null, tableServerId = null, username = null, displayName = null, avatarId = null }) => {
        const cleanRawName = (playerName || '').trim();
        const normName = cleanRawName.toLowerCase();

        let effectiveUserId = (userId && String(userId).trim()) ? String(userId).trim() : null;
        if (!effectiveUserId && tableId && normName) {
            effectiveUserId = tablePlayerUid.get(`${String(tableId).trim()}::${normName}`) || null;
        }
        if (!effectiveUserId && tableServerId && normName) {
            effectiveUserId = tablePlayerUid.get(`${String(tableServerId).trim()}::${normName}`) || null;
        }
        if (!effectiveUserId && normName) {
            effectiveUserId = resolveAliasToUid(cleanRawName);
        }

        const profile = effectiveUserId ? userProfileMap.get(effectiveUserId) : null;
        const canonicalDisplayName =
            (profile && profile.displayName) ||
            (displayName && String(displayName).trim()) ||
            (username && String(username).trim()) ||
            cleanRawName ||
            'Unknown Player';
        const canonicalUsername = (profile && profile.username) || (username && String(username).trim()) || null;
        const canonicalAvatarId = (profile && profile.avatarId) || avatarId || null;
        const key = effectiveUserId
            ? `user:${effectiveUserId}`
            : `guest:${canonicalDisplayName.trim().toLowerCase()}`;

        return {
            userId: effectiveUserId,
            key,
            displayName: canonicalDisplayName,
            username: canonicalUsername,
            avatarId: canonicalAvatarId
        };
    };

    return { resolveIdentity, userProfileMap };
}

/**
 * GET /api/groups/:id/entry-fees
 * Return all entry fee records for this group (single source of truth with players table, unified by canonical user_id)
 */
router.get('/:id/entry-fees', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) return res.status(404).json({ error: 'Group not found' });

        const actualGroupId = group.id;
        const now = Date.now();
        const { resolveIdentity } = await buildGroupEntryFeeIdentityResolver(actualGroupId, groupId);
        const lastReconciledAt = entryFeeReconcileCache.get(actualGroupId) || 0;
        const shouldReconcile = req.query.forceReconcile === '1' || (now - lastReconciledAt > ENTRY_FEE_RECONCILE_TTL_MS);

        if (shouldReconcile) {
            // Auto-seed and synchronize any missing or out-of-sync entry fee records from active players (keyed strictly by canonical identity)
            const seatedPlayers = await all(
                `SELECT p.id, p.table_id, p.user_id, p.name, p.entry_fee_paid, p.created_at,
                        t.name as table_name, t.entry_fee, t.server_id as table_server_id,
                        u.username as user_username, u.display_name as user_display_name, u.avatar_id as user_avatar_id
                 FROM players p
                 JOIN tables t ON (p.table_id = t.id OR p.table_id = t.server_id)
                 LEFT JOIN users u ON u.id = p.user_id
                 WHERE (t.group_id = ? OR t.group_id = ?)
                   AND (t.has_entry_fee = 1 OR (t.entry_fee IS NOT NULL AND t.entry_fee > 0))
                   AND p.is_deleted = 0 AND t.is_deleted = 0`,
                [actualGroupId, groupId]
            );

            const existingFeeRecords = await all(
                `SELECT id, table_id, user_id, player_name, paid, amount
                 FROM entry_fee_records
                 WHERE (group_id = ? OR group_id = ?) AND is_deleted = 0`,
                [actualGroupId, groupId]
            );

            const feeLookup = new Map();
            for (const f of existingFeeRecords) {
                const identity = resolveIdentity({
                    userId: f.user_id,
                    playerName: f.player_name,
                    tableId: f.table_id
                });
                const lookupKey = `${(f.table_id || '').trim()}::${identity.key}`;
                if (!feeLookup.has(lookupKey)) {
                    feeLookup.set(lookupKey, f);
                } else if (f.paid && !feeLookup.get(lookupKey).paid) {
                    feeLookup.set(lookupKey, f);
                }
            }

            for (const p of seatedPlayers) {
                const identity = resolveIdentity({
                    userId: p.user_id,
                    playerName: p.name,
                    tableId: p.table_id,
                    tableServerId: p.table_server_id,
                    username: p.user_username,
                    displayName: p.user_display_name,
                    avatarId: p.user_avatar_id
                });

                const matched =
                    feeLookup.get(`${(p.table_id || '').trim()}::${identity.key}`) ||
                    (p.table_server_id ? feeLookup.get(`${String(p.table_server_id).trim()}::${identity.key}`) : undefined);

                if (!matched) {
                    const newEfId = crypto.randomUUID();
                    const numFee = Number(p.entry_fee) || 0;
                    await run(
                        `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, user_id, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                        [
                            newEfId,
                            actualGroupId,
                            p.table_id,
                            p.table_name || 'Table',
                            identity.userId,
                            identity.displayName,
                            numFee,
                            p.entry_fee_paid ? 1 : 0,
                            p.created_at || now,
                            newEfId,
                            now
                        ]
                    );
                    feeLookup.set(`${(p.table_id || '').trim()}::${identity.key}`, {
                        id: newEfId,
                        table_id: p.table_id,
                        user_id: identity.userId,
                        player_name: identity.displayName,
                        paid: p.entry_fee_paid ? 1 : 0,
                        amount: numFee
                    });
                } else {
                    const needsIdentityBackfill =
                        identity.userId &&
                        (matched.user_id !== identity.userId || matched.player_name !== identity.displayName);
                    const needsPaidSync = Boolean(matched.paid) !== Boolean(p.entry_fee_paid);
                    if (needsIdentityBackfill || needsPaidSync) {
                        const unifiedPaid = (matched.paid || p.entry_fee_paid) ? 1 : 0;
                        const nextUid = identity.userId || matched.user_id || null;
                        const nextName = identity.userId ? identity.displayName : matched.player_name;
                        await run(
                            'UPDATE entry_fee_records SET user_id = ?, player_name = ?, paid = ?, updated_at = ? WHERE id = ?',
                            [nextUid, nextName, unifiedPaid, now, matched.id]
                        );
                        if (needsPaidSync) {
                            await run('UPDATE players SET entry_fee_paid = ?, updated_at = ? WHERE id = ?', [unifiedPaid, now, p.id]);
                        }
                        matched.user_id = nextUid;
                        matched.player_name = nextName;
                        matched.paid = unifiedPaid;
                    }
                }
            }
            entryFeeReconcileCache.set(actualGroupId, now);
        }

        const records = await all(
            `SELECT ef.id, ef.group_id, ef.table_id, ef.table_name, ef.user_id, ef.player_name,
                    ef.amount, ef.paid, ef.timestamp, ef.updated_at,
                    u.username AS user_username, u.display_name AS user_display_name, u.avatar_id AS user_avatar_id
             FROM entry_fee_records ef
             LEFT JOIN users u ON u.id = ef.user_id
             WHERE (ef.group_id = ? OR ef.group_id = ?) AND ef.is_deleted = 0
             ORDER BY ef.timestamp DESC`,
            [actualGroupId, groupId]
        );

        // O(N) deduplication strictly by canonical identity (user:<userId> or guest:<lowerName>) + (tableId / tableName)
        const dedupedRecords = [];
        const byTableId = new Map();
        const byTableName = new Map();
        for (const r of records) {
            const identity = resolveIdentity({
                userId: r.user_id,
                playerName: r.player_name,
                tableId: r.table_id,
                username: r.user_username,
                displayName: r.user_display_name,
                avatarId: r.user_avatar_id
            });
            const normTableId = (r.table_id || '').trim();
            const normTableName = (r.table_name || '').trim().toLowerCase();

            const idKey = normTableId ? `${identity.key}::id::${normTableId}` : null;
            const nameKey = normTableName ? `${identity.key}::name::${normTableName}` : null;
            const existing = (idKey && byTableId.get(idKey)) || (nameKey && byTableName.get(nameKey));

            if (!existing) {
                const copy = {
                    ...r,
                    user_id: identity.userId,
                    canonical_key: identity.key,
                    canonical_display_name: identity.displayName,
                    canonical_username: identity.username,
                    canonical_avatar_id: identity.avatarId
                };
                dedupedRecords.push(copy);
                if (idKey) byTableId.set(idKey, copy);
                if (nameKey) byTableName.set(nameKey, copy);
            } else {
                if (r.paid) existing.paid = 1;
                if ((!existing.amount || existing.amount <= 0) && r.amount > 0) {
                    existing.amount = r.amount;
                }
                if (!existing.table_name && r.table_name) existing.table_name = r.table_name;
                if (!existing.table_id && r.table_id) existing.table_id = r.table_id;
                if (!existing.user_id && identity.userId) {
                    existing.user_id = identity.userId;
                    existing.canonical_key = identity.key;
                    existing.canonical_display_name = identity.displayName;
                    existing.canonical_username = identity.username;
                    existing.canonical_avatar_id = identity.avatarId;
                }
                if (idKey) byTableId.set(idKey, existing);
                if (nameKey) byTableName.set(nameKey, existing);
            }
        }

        const formattedEntryFees = dedupedRecords.map(r => ({
            id: r.id,
            groupId: r.group_id,
            tableId: r.table_id,
            tableName: r.table_name,
            userId: r.user_id || null,
            playerName: r.canonical_display_name,
            displayName: r.canonical_display_name,
            username: r.canonical_username || null,
            avatarId: r.canonical_avatar_id || null,
            canonicalKey: r.canonical_key,
            amount: Number(r.amount) || 0,
            paid: Boolean(r.paid),
            timestamp: r.timestamp,
            updatedAt: r.updated_at
        }));

        // Build unified per-player rollup strictly keyed by canonicalKey (user:<id> or guest:<lowerName>)
        const playerSummaryMap = new Map();
        for (const ef of formattedEntryFees) {
            if (!playerSummaryMap.has(ef.canonicalKey)) {
                playerSummaryMap.set(ef.canonicalKey, {
                    key: ef.canonicalKey,
                    userId: ef.userId,
                    displayName: ef.displayName,
                    playerName: ef.displayName,
                    username: ef.username,
                    avatarId: ef.avatarId,
                    paidCount: 0,
                    unpaidCount: 0,
                    paidAmount: 0,
                    unpaidAmount: 0,
                    totalAmount: 0,
                    records: []
                });
            }
            const bucket = playerSummaryMap.get(ef.canonicalKey);
            bucket.records.push(ef);
            if (ef.paid) {
                bucket.paidCount += 1;
                bucket.paidAmount += ef.amount;
            } else {
                bucket.unpaidCount += 1;
                bucket.unpaidAmount += ef.amount;
            }
            bucket.totalAmount += ef.amount;
        }
        const playersSummary = Array.from(playerSummaryMap.values()).sort((a, b) => {
            if (a.unpaidCount > 0 && b.unpaidCount === 0) return -1;
            if (a.unpaidCount === 0 && b.unpaidCount > 0) return 1;
            if (b.unpaidCount !== a.unpaidCount) return b.unpaidCount - a.unpaidCount;
            if (b.unpaidAmount !== a.unpaidAmount) return b.unpaidAmount - a.unpaidAmount;
            return a.displayName.localeCompare(b.displayName);
        });

        const isSuperAdmin = req.user.role === 'SUPER_ADMIN';
        const isOwner = group.owner_user_id === req.user.id || group.created_by === req.user.id;
        const membership = await get('SELECT * FROM group_members WHERE user_id = ? AND group_id = ?', [req.user.id, actualGroupId]);
        const isGroupAdmin = isSuperAdmin || isOwner || (membership && (membership.role === 'ADMIN' || membership.role === 'SUPER_ADMIN'));

        return res.json({
            canManage: Boolean(isGroupAdmin),
            isAdmin: Boolean(isGroupAdmin),
            entryFees: formattedEntryFees,
            players: playersSummary
        });
    } catch (err) {
        console.error('Error fetching group entry fees:', err);
        return res.status(500).json({ error: 'Failed to fetch entry fees' });
    }
});

/**
 * PUT /api/groups/:id/entry-fees/:feeId
 * Update entry fee paid status and/or amount, sync with players table, emit entry_fee_updated
 */
router.put('/:id/entry-fees/:feeId', authenticateToken, async (req, res) => {
    try {
        const { id: groupId, feeId } = req.params;
        const { paid, amount, userId: bodyUserId } = req.body;

        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) return res.status(404).json({ error: 'Group not found' });

        const actualGroupId = group.id;

        // Authorization check: super admin / group creator/owner / group admin
        const isSuperAdmin = req.user.role === 'SUPER_ADMIN';
        const isOwner = group.owner_user_id === req.user.id || group.created_by === req.user.id;
        const membership = await get('SELECT * FROM group_members WHERE user_id = ? AND group_id = ?', [req.user.id, actualGroupId]);
        const isGroupAdmin = isSuperAdmin || isOwner || (membership && (membership.role === 'ADMIN' || membership.role === 'SUPER_ADMIN'));

        if (!isGroupAdmin) {
            return res.status(403).json({ error: 'Permission denied: admin privileges required' });
        }

        const { resolveIdentity } = await buildGroupEntryFeeIdentityResolver(actualGroupId, groupId);

        let record = await get(
            `SELECT * FROM entry_fee_records 
             WHERE (id = ? OR server_id = ?) AND (group_id = ? OR group_id = ?) AND is_deleted = 0`,
            [feeId, feeId, actualGroupId, groupId]
        );

        if (!record) {
            // Check if feeId is a player id
            const player = await get(
                `SELECT p.*, t.name as table_name, t.entry_fee, t.group_id
                 FROM players p
                 JOIN tables t ON p.table_id = t.id
                 WHERE (p.id = ? OR p.server_id = ?) AND (t.group_id = ? OR t.group_id = ?) AND p.is_deleted = 0`,
                [feeId, feeId, actualGroupId, groupId]
            );
            if (player) {
                const playerIdentity = resolveIdentity({
                    userId: player.user_id || bodyUserId || null,
                    playerName: player.name,
                    tableId: player.table_id
                });
                if (playerIdentity.userId) {
                    record = await get(
                        `SELECT * FROM entry_fee_records
                         WHERE table_id = ? AND user_id = ? AND is_deleted = 0`,
                        [player.table_id, playerIdentity.userId]
                    );
                }
                if (!record) {
                    record = await get(
                        `SELECT * FROM entry_fee_records
                         WHERE table_id = ? AND UPPER(TRIM(player_name)) = UPPER(TRIM(?)) AND is_deleted = 0`,
                        [player.table_id, player.name]
                    );
                }
                if (!record) {
                    const newEfId = crypto.randomUUID();
                    const now = Date.now();
                    await run(
                        `INSERT INTO entry_fee_records (id, group_id, table_id, table_name, user_id, player_name, amount, paid, timestamp, server_id, updated_at, is_synced, is_deleted)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
                        [
                            newEfId,
                            actualGroupId,
                            player.table_id,
                            player.table_name || 'Table',
                            playerIdentity.userId,
                            playerIdentity.displayName,
                            Number(player.entry_fee) || 0,
                            player.entry_fee_paid ? 1 : 0,
                            player.created_at || now,
                            newEfId,
                            now
                        ]
                    );
                    record = await get('SELECT * FROM entry_fee_records WHERE id = ?', [newEfId]);
                }
            }
        }

        if (!record) {
            return res.status(404).json({ error: 'Entry fee record not found' });
        }

        const identity = resolveIdentity({
            userId: record.user_id || bodyUserId || null,
            playerName: record.player_name,
            tableId: record.table_id
        });
        const effectiveUserId = identity.userId;
        const canonicalName = identity.displayName;

        const now = Date.now();
        const newPaid = paid !== undefined ? ((paid === true || paid === 1 || paid === 'true') ? 1 : 0) : record.paid;
        const newAmount = (amount !== undefined && !isNaN(Number(amount))) ? Number(amount) : record.amount;

        // Atomic update of entry fee record (and any duplicate row for same table + user_id)
        await run(
            `UPDATE entry_fee_records
             SET paid = ?, amount = ?, user_id = COALESCE(?, user_id), player_name = ?, updated_at = ?, is_synced = 1
             WHERE id = ?`,
            [newPaid, newAmount, effectiveUserId, canonicalName, now, record.id]
        );
        if (effectiveUserId && record.table_id) {
            await run(
                `UPDATE entry_fee_records
                 SET paid = ?, amount = ?, player_name = ?, updated_at = ?, is_synced = 1
                 WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                   AND user_id = ? AND is_deleted = 0 AND id != ?`,
                [newPaid, newAmount, canonicalName, now, record.table_id, record.table_id, record.table_id, effectiveUserId, record.id]
            );
        }

        // Synchronize with players table (match by user_id first, then fallback to player_name)
        let matchedPlayerId = null;
        if (record.table_id) {
            let matchedPlayer = null;
            if (effectiveUserId) {
                matchedPlayer = await get(
                    `SELECT id FROM players
                     WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                       AND user_id = ? AND is_deleted = 0`,
                    [record.table_id, record.table_id, record.table_id, effectiveUserId]
                );
            }
            if (!matchedPlayer && record.player_name) {
                matchedPlayer = await get(
                    `SELECT id FROM players 
                     WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                       AND (UPPER(TRIM(name)) = UPPER(TRIM(?)) OR UPPER(TRIM(name)) = UPPER(TRIM(?))) AND is_deleted = 0`,
                    [record.table_id, record.table_id, record.table_id, record.player_name, canonicalName]
                );
            }
            if (matchedPlayer) {
                matchedPlayerId = matchedPlayer.id;
                await run(
                    `UPDATE players SET entry_fee_paid = ?, updated_at = ? WHERE id = ?`,
                    [newPaid, now, matchedPlayer.id]
                );
            } else if (effectiveUserId) {
                await run(
                    `UPDATE players
                     SET entry_fee_paid = ?, updated_at = ?
                     WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                       AND user_id = ? AND is_deleted = 0`,
                    [newPaid, now, record.table_id, record.table_id, record.table_id, effectiveUserId]
                );
            } else if (record.player_name) {
                await run(
                    `UPDATE players
                     SET entry_fee_paid = ?, updated_at = ?
                     WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                       AND UPPER(TRIM(name)) = UPPER(TRIM(?)) AND is_deleted = 0`,
                    [newPaid, now, record.table_id, record.table_id, record.table_id, record.player_name]
                );
            }
        }

        let paidCount = null;
        let seatedCount = null;
        if (record.table_id) {
            const tPlayers = await all(
                `SELECT id, user_id, name, entry_fee_paid FROM players 
                 WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?)) AND is_deleted = 0`,
                [record.table_id, record.table_id, record.table_id]
            );
            const tFees = await all(
                `SELECT user_id, player_name, paid FROM entry_fee_records 
                 WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?)) AND is_deleted = 0`,
                [record.table_id, record.table_id, record.table_id]
            );
            seatedCount = tPlayers.length;
            paidCount = tPlayers.filter(p => {
                const f = (p.user_id ? tFees.find(x => x.user_id && String(x.user_id) === String(p.user_id)) : null) ||
                          tFees.find(x => (x.player_name || '').trim().toLowerCase() === (p.name || '').trim().toLowerCase());
                return Boolean(p.entry_fee_paid || (f && f.paid));
            }).length;
        }

        const eventPayload = {
            groupId: actualGroupId,
            feeId: record.id,
            paid: Boolean(newPaid),
            amount: newAmount,
            userId: effectiveUserId,
            playerName: canonicalName,
            displayName: canonicalName,
            username: identity.username,
            avatarId: identity.avatarId,
            tableId: record.table_id,
            playerId: matchedPlayerId,
            paidCount,
            seatedCount
        };

        // Emit entry_fee_updated to group room
        emitToGroup(actualGroupId, 'entry_fee_updated', eventPayload);
        if (actualGroupId !== groupId) {
            emitToGroup(groupId, 'entry_fee_updated', eventPayload);
        }
        if (record.table_id) {
            emitToTable(record.table_id, 'entry_fee_updated', eventPayload);
            emitToTable(record.table_id, 'player_updated', {
                tableId: record.table_id,
                playerId: matchedPlayerId,
                userId: effectiveUserId,
                playerName: canonicalName,
                entryFeePaid: Boolean(newPaid)
            });
            emitToTable(record.table_id, 'table_updated', {
                tableId: record.table_id
            });
        }

        return res.json({
            message: 'Entry fee updated successfully',
            entryFee: {
                id: record.id,
                groupId: actualGroupId,
                tableId: record.table_id,
                tableName: record.table_name,
                userId: effectiveUserId,
                playerName: canonicalName,
                displayName: canonicalName,
                username: identity.username,
                avatarId: identity.avatarId,
                canonicalKey: identity.key,
                amount: newAmount,
                paid: Boolean(newPaid),
                timestamp: record.timestamp,
                updatedAt: now
            }
        });
    } catch (err) {
        console.error('Error updating entry fee record:', err);
        return res.status(500).json({ error: 'Failed to update entry fee record' });
    }
});

/**
 * DELETE /api/groups/:id/entry-fees/:feeId
 * Soft delete entry fee record, admin only, emit entry_fee_updated
 */
router.delete('/:id/entry-fees/:feeId', authenticateToken, async (req, res) => {
    try {
        const { id: groupId, feeId } = req.params;
        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) return res.status(404).json({ error: 'Group not found' });

        const actualGroupId = group.id;

        const isSuperAdmin = req.user.role === 'SUPER_ADMIN';
        const isOwner = group.owner_user_id === req.user.id || group.created_by === req.user.id;
        const membership = await get('SELECT * FROM group_members WHERE user_id = ? AND group_id = ?', [req.user.id, actualGroupId]);
        const isGroupAdmin = isSuperAdmin || isOwner || (membership && (membership.role === 'ADMIN' || membership.role === 'SUPER_ADMIN'));

        if (!isGroupAdmin) {
            return res.status(403).json({ error: 'Permission denied: admin privileges required' });
        }

        const record = await get(
            `SELECT * FROM entry_fee_records 
             WHERE (id = ? OR server_id = ?) AND (group_id = ? OR group_id = ?) AND is_deleted = 0`,
            [feeId, feeId, actualGroupId, groupId]
        );
        if (!record) return res.status(404).json({ error: 'Entry fee record not found' });

        const now = Date.now();
        await run(`UPDATE entry_fee_records SET is_deleted = 1, updated_at = ? WHERE id = ?`, [now, record.id]);
        if (record.user_id && record.table_id) {
            await run(
                `UPDATE entry_fee_records SET is_deleted = 1, updated_at = ?
                 WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                   AND user_id = ? AND is_deleted = 0`,
                [now, record.table_id, record.table_id, record.table_id, record.user_id]
            );
        }

        if (record.table_id) {
            if (record.user_id) {
                await run(
                    `UPDATE players
                     SET entry_fee_paid = 0, updated_at = ?
                     WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                       AND user_id = ? AND is_deleted = 0`,
                    [now, record.table_id, record.table_id, record.table_id, record.user_id]
                );
            } else if (record.player_name) {
                await run(
                    `UPDATE players
                     SET entry_fee_paid = 0, updated_at = ?
                     WHERE (table_id = ? OR table_id IN (SELECT id FROM tables WHERE id = ? OR server_id = ?))
                       AND UPPER(TRIM(name)) = UPPER(TRIM(?)) AND is_deleted = 0`,
                    [now, record.table_id, record.table_id, record.table_id, record.player_name]
                );
            }
        }

        const eventPayload = {
            groupId: actualGroupId,
            feeId: record.id,
            tableId: record.table_id,
            deleted: true
        };

        emitToGroup(actualGroupId, 'entry_fee_updated', eventPayload);
        if (actualGroupId !== groupId) {
            emitToGroup(groupId, 'entry_fee_updated', eventPayload);
        }
        if (record.table_id) {
            emitToTable(record.table_id, 'entry_fee_updated', eventPayload);
        }

        return res.json({ message: 'Entry fee deleted successfully' });
    } catch (err) {
        console.error('Error deleting entry fee:', err);
        return res.status(500).json({ error: 'Failed to delete entry fee' });
    }
});

/**
 * GET /api/groups/:id/stats
 * (Requires Auth)
 * Return group statistics: tables count, closed tables count, players count, biggest winner, biggest debtor
 */
router.get('/:id/stats', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;

        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const tablesCountRow = await get(
            'SELECT COUNT(*) as total FROM tables WHERE group_id = ? AND is_deleted = 0',
            [groupId]
        );
        const totalTables = tablesCountRow ? Number(tablesCountRow.total) : 0;

        const closedTablesCountRow = await get(
            `SELECT COUNT(*) as closed_total 
             FROM tables 
             WHERE group_id = ? AND is_deleted = 0 AND (status = 'CLOSED' OR is_active = 0)`,
            [groupId]
        );
        const closedTables = closedTablesCountRow ? Number(closedTablesCountRow.closed_total) : 0;

        // Calculate Overall Group Totals across all tables in this group
        const groupBuyInsRow = await get(
            `SELECT COALESCE(SUM(b.amount), 0) as total
             FROM buy_ins b
             JOIN players p ON b.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND b.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
            [groupId]
        );
        const totalGroupBuyIns = groupBuyInsRow ? Number(groupBuyInsRow.total) : 0;

        const groupExitsRow = await get(
            `SELECT COALESCE(SUM(e.amount), 0) as total
             FROM exit_records e
             JOIN players p ON e.player_id = p.id
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND e.is_deleted = 0 AND p.is_deleted = 0 AND t.is_deleted = 0`,
            [groupId]
        );
        const totalGroupExits = groupExitsRow ? Number(groupExitsRow.total) : 0;
        const totalGroupBalance = totalGroupBuyIns - totalGroupExits;

        const balances = await calculateGroupBalances(groupId);
        const totalPlayers = balances.length;

        const winners = balances.filter(b => b.balance > 0);
        const biggestWinner = winners.length > 0 ? { name: winners[0].username, balance: winners[0].balance } : null;

        const debtors = balances.filter(b => b.balance < 0).sort((a, b) => a.balance - b.balance);
        const biggestDebtor = debtors.length > 0 ? { name: debtors[0].username, balance: debtors[0].balance } : null;

        return res.status(200).json({
            totalTables,
            closedTables,
            totalPlayers,
            totalGroupBuyIns,
            totalGroupExits,
            totalGroupBalance,
            totalBuyIns: totalGroupBuyIns,
            totalExits: totalGroupExits,
            totalBalance: totalGroupBalance,
            biggestWinner,
            biggestDebtor
        });
    } catch (error) {
        console.error('Error fetching group stats:', error);
        return res.status(500).json({ error: 'Internal server error while fetching group stats' });
    }
});

/**
 * GET /api/groups/:id/leaderboard
 * Chronological closed-table standings and rank progression history for bump chart
 */
router.get('/:id/leaderboard', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const group = await get(
            'SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0',
            [groupId, groupId]
        );
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const actualGroupId = group.id;

        // 1. Fetch all non-deleted CLOSED tables chronologically
        const closedTables = await all(
            `SELECT id, name, closed_at, created_at
             FROM tables
             WHERE (group_id = ? OR group_id = ?)
               AND is_deleted = 0
               AND UPPER(COALESCE(status, '')) = 'CLOSED'
             ORDER BY COALESCE(closed_at, created_at) ASC, id ASC`,
            [actualGroupId, groupId]
        );

        if (closedTables.length === 0) {
            return res.status(200).json({
                groupId: actualGroupId,
                snapshots: [],
                leaderboard: []
            });
        }

        const tableIds = closedTables.map(t => t.id);
        const placeholders = tableIds.map(() => '?').join(',');

        // 2. Single batch query for all player sessions + buy-ins + exits across closed tables (zero N+1)
        const sessionRows = await all(
            `SELECT p.id AS player_id,
                    p.table_id,
                    p.user_id,
                    p.name,
                    u.username,
                    u.display_name,
                    u.avatar_id,
                    COALESCE((SELECT SUM(b.amount) FROM buy_ins b WHERE b.player_id = p.id AND b.is_deleted = 0), 0) AS total_buy_ins,
                    COALESCE((SELECT SUM(e.amount) FROM exit_records e WHERE e.player_id = p.id AND e.is_deleted = 0), 0) AS total_exits
             FROM players p
             LEFT JOIN users u ON p.user_id = u.id
             WHERE p.table_id IN (${placeholders}) AND p.is_deleted = 0`,
            tableIds
        );

        // 3. Build unified player identity map (user_id takes precedence; link unlinked name rows matching username/display_name)
        const nameToUserKey = new Map();
        for (const row of sessionRows) {
            if (row.user_id) {
                const uKey = `u:${row.user_id}`;
                const candidates = [row.name, row.username, row.display_name]
                    .map(v => (typeof v === 'string' ? v.trim().toLowerCase() : ''))
                    .filter(Boolean);
                for (const c of candidates) {
                    if (!nameToUserKey.has(c)) {
                        nameToUserKey.set(c, uKey);
                    }
                }
            }
        }

        const resolveIdentityKey = (row) => {
            if (row.user_id) return `u:${row.user_id}`;
            const normName = (row.name || '').trim().toLowerCase();
            if (normName && nameToUserKey.has(normName)) {
                return nameToUserKey.get(normName);
            }
            return `n:${normName || row.player_id}`;
        };

        // Group session rows by table_id
        const rowsByTable = new Map();
        for (const row of sessionRows) {
            if (!rowsByTable.has(row.table_id)) {
                rowsByTable.set(row.table_id, []);
            }
            rowsByTable.get(row.table_id).push(row);
        }

        const formatDateLabel = (ts) => {
            const d = new Date(Number(ts) || Date.now());
            if (isNaN(d.getTime())) return '';
            return d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });
        };

        const snapshots = [];
        const playerStates = new Map(); // key -> running player state

        for (let i = 0; i < closedTables.length; i++) {
            const tbl = closedTables[i];
            const closedAt = Number(tbl.closed_at || tbl.created_at || 0);
            const dateLabel = formatDateLabel(closedAt);

            snapshots.push({
                index: i,
                tableId: tbl.id,
                tableName: tbl.name,
                closedAt,
                dateLabel
            });

            // Aggregate per-table net by unified identity (handles any duplicate seat rows safely)
            const tablePlayerNets = new Map();
            const tblRows = rowsByTable.get(tbl.id) || [];
            for (const r of tblRows) {
                const key = resolveIdentityKey(r);
                const buyIns = Number(r.total_buy_ins) || 0;
                const exits = Number(r.total_exits) || 0;
                const net = exits - buyIns;

                if (!tablePlayerNets.has(key)) {
                    tablePlayerNets.set(key, {
                        playerId: r.player_id,
                        userId: r.user_id || null,
                        name: (r.display_name || r.name || r.username || 'Player').trim(),
                        avatarId: r.avatar_id || 'avatar_1',
                        sessionNet: net
                    });
                } else {
                    const prev = tablePlayerNets.get(key);
                    prev.sessionNet += net;
                    if (!prev.userId && r.user_id) prev.userId = r.user_id;
                    if (r.display_name && r.display_name.trim()) prev.name = r.display_name.trim();
                    if (r.avatar_id && prev.avatarId === 'avatar_1') prev.avatarId = r.avatar_id;
                }
            }

            // Update running cumulative stats for players who participated in this table
            for (const [key, entry] of tablePlayerNets.entries()) {
                if (!playerStates.has(key)) {
                    playerStates.set(key, {
                        key,
                        playerId: entry.playerId,
                        userId: entry.userId,
                        name: entry.name,
                        avatarId: entry.avatarId,
                        cumulativeNet: 0,
                        tablesPlayed: 0,
                        winningSessions: 0,
                        bestSessionNet: null,
                        history: []
                    });
                }
                const st = playerStates.get(key);
                if (!st.userId && entry.userId) st.userId = entry.userId;
                if (entry.name && (!st.name || st.name === 'Player')) st.name = entry.name;
                if (entry.avatarId && st.avatarId === 'avatar_1') st.avatarId = entry.avatarId;

                st.cumulativeNet += entry.sessionNet;
                st.tablesPlayed += 1;
                if (entry.sessionNet > 0) st.winningSessions += 1;
                st.bestSessionNet = st.bestSessionNet === null
                    ? entry.sessionNet
                    : Math.max(st.bestSessionNet, entry.sessionNet);
            }

            // Rank all active-to-date players after snapshot t_i
            const activePlayers = Array.from(playerStates.values());
            activePlayers.sort((a, b) => {
                if (b.cumulativeNet !== a.cumulativeNet) return b.cumulativeNet - a.cumulativeNet;
                if (b.winningSessions !== a.winningSessions) return b.winningSessions - a.winningSessions;
                return a.name.localeCompare(b.name);
            });

            activePlayers.forEach((st, idx) => {
                const rank = idx + 1;
                const playedThisTable = tablePlayerNets.has(st.key);
                st.history.push({
                    snapshotIndex: i,
                    tableId: tbl.id,
                    tableName: tbl.name,
                    closedAt,
                    dateLabel,
                    rank,
                    cumulativeNet: st.cumulativeNet,
                    sessionNet: playedThisTable ? tablePlayerNets.get(st.key).sessionNet : null
                });
            });
        }

        // Filter out soft-removed group members from active leaderboard standings while preserving historical calculations
        const removedRows = await all(
            'SELECT user_id FROM group_members WHERE group_id = ? AND COALESCE(is_deleted, 0) = 1',
            [actualGroupId]
        );
        const removedUserIds = new Set(removedRows.map(r => String(r.user_id)));

        // Build final leaderboard sorted by latest rank ASC
        const leaderboard = Array.from(playerStates.values())
            .filter(st => !(st.userId && removedUserIds.has(String(st.userId))))
            .map(st => {
                const last = st.history[st.history.length - 1];
                const prev = st.history.length >= 2 ? st.history[st.history.length - 2] : null;
                const rank = last ? last.rank : 0;
                const previousRank = prev ? prev.rank : null;
                const rankDelta = previousRank !== null ? previousRank - rank : 0;
                const winRate = st.tablesPlayed > 0
                    ? Math.round((st.winningSessions / st.tablesPlayed) * 100)
                    : 0;

                return {
                    playerId: st.playerId,
                    userId: st.userId,
                    name: st.name,
                    displayName: st.name,
                    avatarId: st.avatarId,
                    rank,
                    previousRank,
                    rankDelta,
                    cumulativeNet: st.cumulativeNet,
                    tablesPlayed: st.tablesPlayed,
                    winningSessions: st.winningSessions,
                    winRate,
                    bestSessionNet: st.bestSessionNet ?? 0,
                    history: st.history
                };
            })
            .sort((a, b) => a.rank - b.rank)
            .map((item, idx) => ({ ...item, rank: idx + 1 }));

        return res.status(200).json({
            groupId: actualGroupId,
            snapshots,
            leaderboard
        });
    } catch (error) {
        console.error('Error computing group leaderboard:', error);
        return res.status(500).json({ error: 'Internal server error while computing leaderboard' });
    }
});

/**
 * GET /api/groups/:id/players-list and GET /api/groups/:id/players
 * (Requires Auth)
 * Return list of player identities in this group with claim status and aggregate balance
 */
const handleGetGroupPlayersList = async (req, res) => {
    try {
        const groupId = req.params.id;
        const userId = req.user?.id;

        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const players = await getGroupUniquePlayers(group.id, userId);
        // Sort players alphabetically by name for clear roster selection
        players.sort((a, b) => a.name.localeCompare(b.name));

        const userHasClaimed = players.some(p => p.isMe);
        const hasUnclaimedPlayers = players.some(p => !p.isClaimed);

        return res.status(200).json({
            groupId: group.id,
            groupName: group.name,
            userHasClaimed,
            hasUnclaimedPlayers,
            players
        });
    } catch (error) {
        console.error('Error fetching group players list:', error);
        return res.status(500).json({ error: 'Internal server error while fetching players list' });
    }
};

router.get('/:id/players-list', authenticateToken, handleGetGroupPlayersList);
router.get('/:id/players', authenticateToken, handleGetGroupPlayersList);

/**
 * POST /api/groups/:id/claim-player
 * (Requires Auth)
 * Claim an existing player record in an offline-to-online converted group.
 * Allows safe RE-CLAIM by unlinking user_id from previously claimed rows.
 */
router.post('/:id/claim-player', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const { playerId, playerName } = req.body;
        const userId = req.user.id;

        if (!playerId && !playerName) {
            return res.status(400).json({ error: 'playerId or playerName is required' });
        }

        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        let targetPlayer;
        if (playerId) {
            targetPlayer = await get(
                `SELECT p.* FROM players p
                 JOIN tables t ON p.table_id = t.id
                 WHERE t.group_id = ? AND p.id = ? AND p.is_deleted = 0 AND t.is_deleted = 0`,
                [group.id, playerId]
            );
        }

        if (!targetPlayer && playerName) {
            targetPlayer = await get(
                `SELECT p.* FROM players p
                 JOIN tables t ON p.table_id = t.id
                 WHERE t.group_id = ? AND LOWER(TRIM(p.name)) = LOWER(TRIM(?)) AND p.is_deleted = 0 AND t.is_deleted = 0
                 ORDER BY p.created_at DESC LIMIT 1`,
                [group.id, playerName.trim()]
            );
        }

        if (!targetPlayer) {
            return res.status(404).json({ error: 'Player identity not found in this group' });
        }

        const targetName = targetPlayer.name.trim();

        // Check if this player identity has already been claimed by another user
        const claimedByOther = await get(
            `SELECT p.id, p.user_id FROM players p
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND LOWER(TRIM(p.name)) = LOWER(TRIM(?))
               AND p.user_id IS NOT NULL AND p.user_id != ?
               AND p.is_deleted = 0 AND t.is_deleted = 0
             LIMIT 1`,
            [group.id, targetName, userId]
        );

        if (claimedByOther) {
            return res.status(400).json({ error: 'This player identity has already been claimed by another user' });
        }

        const now = Date.now();

        // 10-minute re-claim check: if user already claimed an identity in this group, verify within 10 minutes
        const existingClaimRow = await get(
            `SELECT p.user_linked_at FROM players p
             JOIN tables t ON p.table_id = t.id
             WHERE t.group_id = ? AND p.user_id = ? AND p.is_deleted = 0 AND t.is_deleted = 0
             ORDER BY p.user_linked_at DESC LIMIT 1`,
            [group.id, userId]
        );

        if (existingClaimRow && existingClaimRow.user_linked_at) {
            const tenMinutesMs = 10 * 60 * 1000;
            if (now - existingClaimRow.user_linked_at > tenMinutesMs) {
                return res.status(400).json({ error: 'Re-claim window has expired (10 minutes limit)' });
            }
        }

        const { newDisplayName } = req.body;
        const finalName = (newDisplayName && newDisplayName.trim()) ? newDisplayName.trim() : targetName;

        // RE-CLAIM: If user already claimed another player identity in this group, unlink the old one
        await run(
            `UPDATE players
             SET user_id = NULL, user_linked_at = NULL, updated_at = ?
             WHERE id IN (
                 SELECT p.id FROM players p
                 JOIN tables t ON p.table_id = t.id
                 WHERE t.group_id = ? AND p.user_id = ? AND LOWER(TRIM(p.name)) != LOWER(TRIM(?))
                   AND p.is_deleted = 0 AND t.is_deleted = 0
             )`,
            [now, group.id, userId, targetName]
        );

        // Set user_id and user_linked_at on ALL rows of the new identity in this group
        await run(
            `UPDATE players
             SET user_id = ?, name = ?, user_linked_at = ?, updated_at = ?
             WHERE id IN (
                 SELECT p.id FROM players p
                 JOIN tables t ON p.table_id = t.id
                 WHERE t.group_id = ? AND LOWER(TRIM(p.name)) = LOWER(TRIM(?))
                   AND p.is_deleted = 0 AND t.is_deleted = 0
             )`,
            [userId, finalName, now, now, group.id, targetName]
        );

        // Also update synced_balances if present
        await run(
            `UPDATE synced_balances
             SET user_id = NULL, updated_at = ?
             WHERE group_id = ? AND user_id = ? AND LOWER(TRIM(username)) != LOWER(TRIM(?))`,
            [now, group.id, userId, targetName]
        );
        await run(
            `UPDATE synced_balances
             SET user_id = ?, username = ?, updated_at = ?
             WHERE group_id = ? AND LOWER(TRIM(username)) = LOWER(TRIM(?))`,
            [userId, finalName, now, group.id, targetName]
        );

        // Ensure user is in group_members
        await run(
            `INSERT OR IGNORE INTO group_members (user_id, group_id, joined_at)
             VALUES (?, ?, ?)`,
            [userId, group.id, now]
        );

        emitToGroup(group.id, 'claim_done', {
            groupId: group.id,
            userId,
            playerName: finalName,
            userLinkedAt: now
        });

        return res.status(200).json({
            message: 'Player claimed successfully',
            playerId: targetPlayer.id,
            playerName: finalName,
            userId: userId,
            userLinkedAt: now,
            isMe: true
        });
    } catch (error) {
        console.error('Error claiming player:', error);
        return res.status(500).json({ error: 'Internal server error while claiming player' });
    }
});

/**
 * POST /api/groups/:id/join-new-player
 * (Requires Auth)
 * Create a new player identity in this group
 */
router.post('/:id/join-new-player', authenticateToken, async (req, res) => {
    try {
        const groupId = req.params.id;
        const { playerName, name, player_name } = req.body;
        const userId = req.user.id;

        const group = await get('SELECT * FROM groups WHERE id = ? AND is_deleted = 0', [groupId]);
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }

        const chosenName = (playerName || name || player_name || '').trim() || req.user.username;
        const now = Date.now();

        await run(
            `INSERT OR IGNORE INTO group_members (user_id, group_id, joined_at)
             VALUES (?, ?, ?)`,
            [userId, groupId, now]
        );

        const activeTables = await all(
            `SELECT id FROM tables WHERE group_id = ? AND is_deleted = 0 AND (status = 'ACTIVE' OR is_active = 1)`,
            [groupId]
        );

        let createdPlayerId = crypto.randomUUID();
        for (const t of activeTables) {
            const existing = await get(
                'SELECT id FROM players WHERE table_id = ? AND (user_id = ? OR name = ?) AND is_deleted = 0',
                [t.id, userId, chosenName]
            );
            if (!existing) {
                const pid = crypto.randomUUID();
                createdPlayerId = pid;
                await run(
                    `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
                     VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
                    [pid, t.id, userId, chosenName, now, pid, now]
                );
            }
        }

        return res.status(200).json({
            message: 'New player created',
            playerId: createdPlayerId,
            playerName: chosenName
        });
    } catch (error) {
        console.error('Error joining as new player:', error);
        return res.status(500).json({ error: 'Internal server error while creating new player' });
    }
});

const RESET_CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
function generateResetCode(length = 6) {
    const bytes = crypto.randomBytes(length);
    let code = '';
    for (let i = 0; i < length; i++) {
        code += RESET_CODE_ALPHABET[bytes[i] % RESET_CODE_ALPHABET.length];
    }
    return code;
}

async function isGroupAdminOrSuperAdmin(user, group) {
    if (!user || !group) return false;
    if (user.role === 'SUPER_ADMIN') return true;
    if (group.owner_user_id === user.id || group.created_by === user.id) return true;
    const membership = await get(
        'SELECT role FROM group_members WHERE user_id = ? AND group_id = ?',
        [user.id, group.id]
    );
    return Boolean(membership && (membership.role === 'ADMIN' || membership.role === 'SUPER_ADMIN'));
}

/**
 * GET /api/groups/:groupId/password-resets
 * List pending & active approved password reset requests for members of this group (SUPER_ADMIN only)
 */
router.get('/:groupId/password-resets', authenticateToken, requireSuperAdmin, async (req, res) => {
    try {
        const groupId = req.params.groupId;
        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) return res.status(404).json({ error: 'Group not found' });

        const now = Date.now();
        // Auto-expire stale requests
        await run(
            `UPDATE password_reset_requests SET status = 'EXPIRED'
             WHERE status IN ('PENDING', 'APPROVED') AND expires_at IS NOT NULL AND expires_at < ?`,
            [now]
        );

        const rows = await all(
            `SELECT pr.id, pr.user_id, pr.username, u.display_name, u.avatar_id,
                    pr.reset_code, pr.status, pr.expires_at, pr.created_at, pr.resolved_at
             FROM password_reset_requests pr
             JOIN users u ON u.id = pr.user_id
             WHERE pr.status IN ('PENDING', 'APPROVED')
               AND (pr.expires_at IS NULL OR pr.expires_at >= ?)
               AND (
                 pr.user_id IN (SELECT user_id FROM group_members WHERE group_id = ?)
                 OR pr.user_id IN (
                   SELECT DISTINCT p.user_id FROM players p
                   JOIN tables t ON p.table_id = t.id
                   WHERE t.group_id = ? AND p.user_id IS NOT NULL AND p.is_deleted = 0 AND t.is_deleted = 0
                 )
               )
             ORDER BY CASE WHEN pr.status = 'PENDING' THEN 0 ELSE 1 END, pr.created_at DESC`,
            [now, group.id, group.id]
        );

        return res.status(200).json({
            requests: rows.map(r => ({
                id: r.id,
                userId: r.user_id,
                username: r.username,
                displayName: r.display_name || r.username,
                avatarId: r.avatar_id || 'avatar_1',
                resetCode: r.reset_code || null,
                status: r.status,
                expiresAt: r.expires_at,
                createdAt: r.created_at,
                resolvedAt: r.resolved_at
            }))
        });
    } catch (error) {
        console.error('Error fetching group password resets:', error);
        return res.status(500).json({ error: 'Failed to load password reset requests' });
    }
});

/**
 * POST /api/groups/:groupId/members/:userId/reset-password
 * SUPER_ADMIN only: generates a 6-char reset code (24h) OR directly sets a temporary password
 */
router.post('/:groupId/members/:userId/reset-password', authenticateToken, requireSuperAdmin, async (req, res) => {
    try {
        const { groupId, userId: targetUserId } = req.params;
        const { newPassword, generateCode } = req.body || {};

        const group = await get('SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0', [groupId, groupId]);
        if (!group) return res.status(404).json({ error: 'Group not found' });

        const targetUser = await get('SELECT id, username, display_name, role FROM users WHERE id = ?', [targetUserId]);
        if (!targetUser) {
            return res.status(404).json({ error: 'Target user not found' });
        }

        if (req.user.role !== 'SUPER_ADMIN') {
            const memberRow = await get(
                `SELECT 1 AS ok FROM group_members WHERE user_id = ? AND group_id = ?
                 UNION
                 SELECT 1 AS ok FROM players p JOIN tables t ON p.table_id = t.id
                 WHERE p.user_id = ? AND t.group_id = ? AND p.is_deleted = 0 AND t.is_deleted = 0
                 LIMIT 1`,
                [targetUserId, group.id, targetUserId, group.id]
            );
            if (!memberRow) {
                return res.status(403).json({ error: 'Target user is not a member of this group' });
            }
        }

        const now = Date.now();
        if (newPassword !== undefined && newPassword !== null && String(newPassword).length > 0 && !generateCode) {
            if (String(newPassword).length < 6) {
                return res.status(400).json({ error: 'New password must be at least 6 characters long' });
            }
            const passwordHash = await bcrypt.hash(String(newPassword), 10);
            await run('UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?', [passwordHash, now, targetUser.id]);
            await run(
                `UPDATE password_reset_requests SET status = 'COMPLETED', resolved_by = ?, resolved_at = ?
                 WHERE user_id = ? AND status IN ('PENDING', 'APPROVED')`,
                [req.user.id, now, targetUser.id]
            );
            return res.status(200).json({
                message: `Password updated for ${targetUser.username}`,
                mode: 'direct',
                userId: targetUser.id,
                username: targetUser.username
            });
        }

        // Default / generateCode: create or approve a 6-char 24h reset code
        const resetCode = generateResetCode(6);
        const expiresAt = now + 24 * 60 * 60 * 1000;
        const existingPending = await get(
            `SELECT id FROM password_reset_requests WHERE user_id = ? AND status = 'PENDING' ORDER BY created_at DESC LIMIT 1`,
            [targetUser.id]
        );

        let requestId;
        if (existingPending) {
            requestId = existingPending.id;
            await run(
                `UPDATE password_reset_requests
                 SET reset_code = ?, status = 'APPROVED', expires_at = ?, resolved_by = ?, resolved_at = ?
                 WHERE id = ?`,
                [resetCode, expiresAt, req.user.id, now, requestId]
            );
        } else {
            requestId = crypto.randomUUID();
            await run(
                `INSERT INTO password_reset_requests (id, user_id, username, reset_code, status, expires_at, created_at, resolved_by, resolved_at)
                 VALUES (?, ?, ?, ?, 'APPROVED', ?, ?, ?, ?)`,
                [requestId, targetUser.id, targetUser.username, resetCode, expiresAt, now, req.user.id, now]
            );
        }

        return res.status(200).json({
            message: `Reset code generated for ${targetUser.username}`,
            mode: 'code',
            requestId,
            resetCode,
            expiresAt,
            userId: targetUser.id,
            username: targetUser.username
        });
    } catch (error) {
        console.error('Error resetting member password:', error);
        return res.status(500).json({ error: 'Failed to reset member password' });
    }
});

/**
 * Strict middleware ensuring caller is SUPER_ADMIN, group owner/creator, or active group ADMIN
 */
async function requireGroupAdmin(req, res, next) {
    try {
        const groupId = req.params.groupId || req.params.id;
        const group = await get(
            'SELECT * FROM groups WHERE (id = ? OR server_id = ?) AND is_deleted = 0',
            [groupId, groupId]
        );
        if (!group) {
            return res.status(404).json({ error: 'Group not found' });
        }
        const isSuperAdmin = req.user?.role === 'SUPER_ADMIN';
        const isOwner = group.owner_user_id === req.user?.id || group.created_by === req.user?.id;
        const membership = await get(
            'SELECT role FROM group_members WHERE user_id = ? AND group_id = ? AND COALESCE(is_deleted, 0) = 0',
            [req.user?.id, group.id]
        );
        const isAdmin = isSuperAdmin || isOwner || Boolean(membership && (membership.role === 'ADMIN' || membership.role === 'SUPER_ADMIN'));
        if (!isAdmin) {
            return res.status(403).json({ error: 'Permission denied: group admin privileges required' });
        }
        req.group = group;
        next();
    } catch (err) {
        console.error('Error in requireGroupAdmin:', err);
        return res.status(500).json({ error: 'Failed to verify group admin permissions' });
    }
}

/**
 * DELETE /api/groups/:groupId/members/:userId
 * Soft-remove a member from a group ONLY if their exact current net balance is $0 (abs <= 0.005).
 * Never deletes or mutates historical players, buy_ins, exit_records, or payments.
 */
router.delete('/:groupId/members/:userId', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const targetUserId = req.params.userId;

        if (targetUserId === group.owner_user_id || targetUserId === group.created_by) {
            return res.status(400).json({ error: 'Cannot remove the group owner/creator.' });
        }

        const membership = await get(
            'SELECT * FROM group_members WHERE group_id = ? AND user_id = ? AND COALESCE(is_deleted, 0) = 0',
            [group.id, targetUserId]
        );
        if (!membership) {
            return res.status(404).json({ error: 'Active group member not found' });
        }

        // Compute exact current net balance across all non-deleted tables & payments in this group
        const allBalances = await calculateGroupBalances(group.id, null, { includeRemoved: true });
        const targetBalanceRow = allBalances.find(b => b.userId && String(b.userId) === String(targetUserId));
        const netBalance = targetBalanceRow ? Number(targetBalanceRow.balance) || 0 : 0;

        if (Math.abs(netBalance) > 0.005) {
            return res.status(400).json({
                error: 'unsettled_balance',
                balance: netBalance,
                message: 'Cannot remove member until their balance is settled ($0).'
            });
        }

        const now = Date.now();
        await run(
            `UPDATE group_members
             SET is_deleted = 1, removed_at = ?, removed_by = ?
             WHERE group_id = ? AND user_id = ?`,
            [now, req.user.id, group.id, targetUserId]
        );

        emitToGroup(group.id, 'group_updated', { groupId: group.id });
        return res.status(200).json({
            message: 'Member removed from group',
            userId: targetUserId,
            groupId: group.id,
            removedAt: now
        });
    } catch (error) {
        console.error('Error soft-removing group member:', error);
        return res.status(500).json({ error: 'Failed to remove group member' });
    }
});

/**
 * PUT /api/groups/:groupId/members/:userId/role
 * Promote/demote a group member between ADMIN and MEMBER (owner protected)
 */
router.put('/:groupId/members/:userId/role', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const targetUserId = req.params.userId;
        const { role } = req.body || {};
        if (!['ADMIN', 'MEMBER'].includes(role)) {
            return res.status(400).json({ error: 'Role must be ADMIN or MEMBER' });
        }
        if ((targetUserId === group.owner_user_id || targetUserId === group.created_by) && role !== 'ADMIN') {
            return res.status(400).json({ error: 'Cannot demote the group owner/creator' });
        }
        const membership = await get(
            'SELECT * FROM group_members WHERE group_id = ? AND user_id = ? AND COALESCE(is_deleted, 0) = 0',
            [group.id, targetUserId]
        );
        if (!membership) {
            return res.status(404).json({ error: 'Active group member not found' });
        }
        await run(
            'UPDATE group_members SET role = ? WHERE group_id = ? AND user_id = ?',
            [role, group.id, targetUserId]
        );
        emitToGroup(group.id, 'group_updated', { groupId: group.id });
        return res.status(200).json({ message: 'Member role updated', userId: targetUserId, role });
    } catch (error) {
        console.error('Error updating group member role:', error);
        return res.status(500).json({ error: 'Failed to update member role' });
    }
});

/**
 * GET /api/groups/:groupId/admin/overview
 * Group-scoped admin overview: active members (with exact balances & roles), all tables, recent payments, password resets
 */
router.get('/:groupId/admin/overview', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const now = Date.now();

        const [memberRows, balances, tableRows, paymentRows, resetRows] = await Promise.all([
            all(
                `SELECT u.id AS user_id, u.username, u.display_name, u.avatar_id, gm.role AS group_role, gm.joined_at
                 FROM group_members gm
                 JOIN users u ON u.id = gm.user_id
                 WHERE gm.group_id = ? AND COALESCE(gm.is_deleted, 0) = 0`,
                [group.id]
            ),
            calculateGroupBalances(group.id, null, { includeRemoved: false }),
            all(
                `SELECT t.id, t.name, t.status, t.code, t.chip_value, t.entry_fee, t.created_at, t.closed_at,
                        (SELECT COUNT(*) FROM players p WHERE p.table_id = t.id AND p.is_deleted = 0) AS player_count,
                        COALESCE((SELECT SUM(b.amount) FROM buy_ins b WHERE b.table_id = t.id AND b.is_deleted = 0), 0) AS total_buy_ins,
                        COALESCE((SELECT SUM(e.amount) FROM exit_records e WHERE e.table_id = t.id AND e.is_deleted = 0), 0) AS total_exits
                 FROM tables t
                 WHERE t.group_id = ? AND t.is_deleted = 0
                 ORDER BY t.created_at DESC`,
                [group.id]
            ),
            all(
                `SELECT id, from_player, to_player, amount, created_at
                 FROM payments
                 WHERE group_id = ? AND is_deleted = 0
                 ORDER BY created_at DESC LIMIT 50`,
                [group.id]
            ),
            all(
                `SELECT pr.id, pr.user_id, pr.username, u.display_name, u.avatar_id,
                        pr.reset_code, pr.status, pr.expires_at, pr.created_at
                 FROM password_reset_requests pr
                 JOIN users u ON u.id = pr.user_id
                 WHERE pr.status IN ('PENDING', 'APPROVED')
                   AND (pr.expires_at IS NULL OR pr.expires_at >= ?)
                   AND pr.user_id IN (SELECT user_id FROM group_members WHERE group_id = ? AND COALESCE(is_deleted, 0) = 0)
                 ORDER BY pr.created_at DESC`,
                [now, group.id]
            )
        ]);

        const balanceByUserId = new Map();
        for (const b of balances) {
            if (b.userId) balanceByUserId.set(String(b.userId), Number(b.balance) || 0);
        }

        const members = memberRows
            .map(m => {
                const displayName = (m.display_name && m.display_name.trim()) || m.username;
                const isOwner = m.user_id === group.owner_user_id || m.user_id === group.created_by;
                const role = isOwner ? 'ADMIN' : (m.group_role === 'ADMIN' || m.group_role === 'SUPER_ADMIN' ? 'ADMIN' : 'MEMBER');
                return {
                    userId: m.user_id,
                    username: m.username,
                    displayName,
                    avatarId: m.avatar_id || null,
                    role,
                    isOwner,
                    balance: balanceByUserId.get(String(m.user_id)) || 0,
                    joinedAt: m.joined_at
                };
            })
            .sort((a, b) => a.displayName.localeCompare(b.displayName, undefined, { sensitivity: 'base' }));

        return res.status(200).json({
            groupId: group.id,
            groupName: group.name,
            members,
            tables: tableRows.map(t => ({
                id: t.id,
                name: t.name,
                status: t.status,
                code: t.code,
                chipValue: t.chip_value,
                entryFee: t.entry_fee,
                playerCount: Number(t.player_count) || 0,
                totalBuyIns: Number(t.total_buy_ins) || 0,
                totalExits: Number(t.total_exits) || 0,
                createdAt: t.created_at,
                closedAt: t.closed_at
            })),
            payments: paymentRows.map(p => ({
                id: p.id,
                fromPlayer: p.from_player,
                toPlayer: p.to_player,
                amount: Number(p.amount) || 0,
                createdAt: p.created_at
            })),
            passwordResets: resetRows.map(r => ({
                id: r.id,
                userId: r.user_id,
                username: r.username,
                displayName: (r.display_name && r.display_name.trim()) || r.username,
                avatarId: r.avatar_id || null,
                resetCode: r.reset_code || null,
                status: r.status,
                expiresAt: r.expires_at,
                createdAt: r.created_at
            }))
        });
    } catch (error) {
        console.error('Error fetching group admin overview:', error);
        return res.status(500).json({ error: 'Failed to load group admin overview' });
    }
});

/**
 * GET /api/groups/:groupId/admin/tables/:tableId
 * Full table detail (ACTIVE or CLOSED) with players, buyIns, exits for group admin correction
 */
router.get('/:groupId/admin/tables/:tableId', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const tableId = req.params.tableId;
        const table = await get(
            'SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0',
            [tableId, group.id]
        );
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        const [rawPlayers, rawBuyIns, rawExits] = await Promise.all([
            all(
                `SELECT p.id, p.user_id, p.name, p.status, p.entry_fee_paid, u.username, u.display_name, u.avatar_id
                 FROM players p
                 LEFT JOIN users u ON p.user_id = u.id
                 WHERE p.table_id = ? AND p.is_deleted = 0
                 ORDER BY p.created_at ASC`,
                [table.id]
            ),
            all(
                `SELECT b.id, b.player_id, b.amount, b.note, b.created_at, p.name AS player_name
                 FROM buy_ins b
                 JOIN players p ON p.id = b.player_id
                 WHERE b.table_id = ? AND b.is_deleted = 0
                 ORDER BY b.created_at DESC`,
                [table.id]
            ),
            all(
                `SELECT e.id, e.player_id, e.amount, e.note, e.created_at, p.name AS player_name
                 FROM exit_records e
                 JOIN players p ON p.id = e.player_id
                 WHERE e.table_id = ? AND e.is_deleted = 0
                 ORDER BY e.created_at DESC`,
                [table.id]
            )
        ]);

        return res.status(200).json({
            table: {
                id: table.id,
                name: table.name,
                status: table.status,
                createdAt: table.created_at,
                closedAt: table.closed_at
            },
            players: rawPlayers.map(p => ({
                id: p.id,
                userId: p.user_id || null,
                name: (p.display_name && p.display_name.trim()) || p.username || p.name,
                username: p.username || null,
                avatarId: p.avatar_id || null,
                status: p.status,
                entryFeePaid: Boolean(p.entry_fee_paid)
            })),
            buyIns: rawBuyIns.map(b => ({
                id: b.id,
                playerId: b.player_id,
                playerName: b.player_name,
                amount: Number(b.amount) || 0,
                note: b.note || '',
                createdAt: b.created_at
            })),
            exits: rawExits.map(e => ({
                id: e.id,
                playerId: e.player_id,
                playerName: e.player_name,
                amount: Number(e.amount) || 0,
                note: e.note || '',
                createdAt: e.created_at
            }))
        });
    } catch (error) {
        console.error('Error loading admin table detail:', error);
        return res.status(500).json({ error: 'Failed to load table detail' });
    }
});

const broadcastAdminTableCorrection = (groupId, tableId) => {
    emitToTable(tableId, 'table_updated', { tableId });
    emitToGroup(groupId, 'table_updated', { tableId });
    emitToGroup(groupId, 'group_updated', { groupId });
    emitToGroup(groupId, 'settlement_done', { groupId });
};

/**
 * PUT /api/groups/:groupId/admin/tables/:tableId/status
 * Reopen, close, or soft-delete a table in the group
 */
router.put('/:groupId/admin/tables/:tableId/status', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const tableId = req.params.tableId;
        const { status, isDeleted } = req.body || {};
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        const now = Date.now();
        if (isDeleted === true || isDeleted === 1) {
            await run('UPDATE tables SET is_deleted = 1, updated_at = ? WHERE id = ?', [now, table.id]);
            broadcastAdminTableCorrection(group.id, table.id);
            return res.status(200).json({ message: 'Table deleted', tableId: table.id });
        }

        if (!['ACTIVE', 'CLOSED'].includes(status)) {
            return res.status(400).json({ error: 'Status must be ACTIVE or CLOSED' });
        }
        const closedAt = status === 'CLOSED' ? (table.closed_at || now) : null;
        await run('UPDATE tables SET status = ?, closed_at = ?, updated_at = ? WHERE id = ?', [status, closedAt, now, table.id]);
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(200).json({ message: `Table status set to ${status}`, tableId: table.id, status });
    } catch (error) {
        console.error('Error updating table status:', error);
        return res.status(500).json({ error: 'Failed to update table status' });
    }
});

/**
 * Admin table players: POST / DELETE (works even on CLOSED tables)
 */
router.post('/:groupId/admin/tables/:tableId/players', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const tableId = req.params.tableId;
        const { name, userId } = req.body || {};
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        let resolvedName = (name || '').trim();
        let resolvedUserId = userId || null;
        if (resolvedUserId) {
            const u = await get('SELECT id, username, display_name FROM users WHERE id = ?', [resolvedUserId]);
            if (u) {
                resolvedName = (u.display_name && u.display_name.trim()) || u.username || resolvedName;
            }
        }
        if (!resolvedName) return res.status(400).json({ error: 'Player name is required' });

        const now = Date.now();
        const pid = crypto.randomUUID();
        await run(
            `INSERT INTO players (id, table_id, user_id, name, status, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, 1, 0)`,
            [pid, table.id, resolvedUserId, resolvedName, now, pid, now]
        );
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(201).json({ message: 'Player added', id: pid, name: resolvedName, userId: resolvedUserId });
    } catch (error) {
        console.error('Error adding admin table player:', error);
        return res.status(500).json({ error: 'Failed to add player' });
    }
});

router.delete('/:groupId/admin/tables/:tableId/players/:playerId', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const { tableId, playerId } = req.params;
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        const now = Date.now();
        await run('UPDATE buy_ins SET is_deleted = 1, updated_at = ? WHERE table_id = ? AND player_id = ?', [now, table.id, playerId]);
        await run('UPDATE exit_records SET is_deleted = 1, updated_at = ? WHERE table_id = ? AND player_id = ?', [now, table.id, playerId]);
        await run('UPDATE players SET is_deleted = 1, updated_at = ? WHERE id = ? AND table_id = ?', [now, playerId, table.id]);
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(200).json({ message: 'Player removed from table', playerId });
    } catch (error) {
        console.error('Error deleting admin table player:', error);
        return res.status(500).json({ error: 'Failed to delete player' });
    }
});

/**
 * Admin table buy-ins: POST / PUT / DELETE (works even on CLOSED tables)
 */
router.post('/:groupId/admin/tables/:tableId/buy-ins', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const tableId = req.params.tableId;
        const { playerId, amount, note } = req.body || {};
        const numAmount = Number(amount);
        if (!playerId || isNaN(numAmount) || numAmount < 0) {
            return res.status(400).json({ error: 'Valid playerId and non-negative amount are required' });
        }
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        const now = Date.now();
        const bid = crypto.randomUUID();
        await run(
            `INSERT INTO buy_ins (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
            [bid, table.id, playerId, numAmount, note ? String(note).trim() : null, req.user.id, now, bid, now]
        );
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(201).json({ message: 'Buy-in added', id: bid, amount: numAmount });
    } catch (error) {
        console.error('Error adding admin buy-in:', error);
        return res.status(500).json({ error: 'Failed to add buy-in' });
    }
});

router.put('/:groupId/admin/tables/:tableId/buy-ins/:buyInId', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const { tableId, buyInId } = req.params;
        const { amount, note } = req.body || {};
        const numAmount = Number(amount);
        if (isNaN(numAmount) || numAmount < 0) {
            return res.status(400).json({ error: 'Valid non-negative amount is required' });
        }
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        const existing = await get('SELECT * FROM buy_ins WHERE id = ? AND table_id = ? AND is_deleted = 0', [buyInId, table.id]);
        if (!existing) return res.status(404).json({ error: 'Buy-in not found' });

        const now = Date.now();
        const updatedNote = note !== undefined ? (note ? String(note).trim() : null) : existing.note;
        await run('UPDATE buy_ins SET amount = ?, note = ?, updated_at = ? WHERE id = ?', [numAmount, updatedNote, now, existing.id]);
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(200).json({ message: 'Buy-in updated', id: existing.id, amount: numAmount, note: updatedNote });
    } catch (error) {
        console.error('Error updating admin buy-in:', error);
        return res.status(500).json({ error: 'Failed to update buy-in' });
    }
});

router.delete('/:groupId/admin/tables/:tableId/buy-ins/:buyInId', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const { tableId, buyInId } = req.params;
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        await run('UPDATE buy_ins SET is_deleted = 1, updated_at = ? WHERE id = ? AND table_id = ?', [Date.now(), buyInId, table.id]);
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(200).json({ message: 'Buy-in deleted', id: buyInId });
    } catch (error) {
        console.error('Error deleting admin buy-in:', error);
        return res.status(500).json({ error: 'Failed to delete buy-in' });
    }
});

/**
 * Admin table exits: POST / PUT / DELETE (works even on CLOSED tables)
 */
router.post('/:groupId/admin/tables/:tableId/exits', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const tableId = req.params.tableId;
        const { playerId, amount, note } = req.body || {};
        const numAmount = Number(amount);
        if (!playerId || isNaN(numAmount) || numAmount < 0) {
            return res.status(400).json({ error: 'Valid playerId and non-negative amount are required' });
        }
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        const now = Date.now();
        const eid = crypto.randomUUID();
        await run(
            `INSERT INTO exit_records (id, table_id, player_id, amount, note, actor_user_id, created_at, server_id, updated_at, is_synced, is_deleted)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)`,
            [eid, table.id, playerId, numAmount, note ? String(note).trim() : null, req.user.id, now, eid, now]
        );
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(201).json({ message: 'Exit added', id: eid, amount: numAmount });
    } catch (error) {
        console.error('Error adding admin exit:', error);
        return res.status(500).json({ error: 'Failed to add exit' });
    }
});

router.put('/:groupId/admin/tables/:tableId/exits/:exitId', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const { tableId, exitId } = req.params;
        const { amount, note } = req.body || {};
        const numAmount = Number(amount);
        if (isNaN(numAmount) || numAmount < 0) {
            return res.status(400).json({ error: 'Valid non-negative amount is required' });
        }
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        const existing = await get('SELECT * FROM exit_records WHERE id = ? AND table_id = ? AND is_deleted = 0', [exitId, table.id]);
        if (!existing) return res.status(404).json({ error: 'Exit record not found' });

        const now = Date.now();
        const updatedNote = note !== undefined ? (note ? String(note).trim() : null) : existing.note;
        await run('UPDATE exit_records SET amount = ?, note = ?, updated_at = ? WHERE id = ?', [numAmount, updatedNote, now, existing.id]);
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(200).json({ message: 'Exit updated', id: existing.id, amount: numAmount, note: updatedNote });
    } catch (error) {
        console.error('Error updating admin exit:', error);
        return res.status(500).json({ error: 'Failed to update exit' });
    }
});

router.delete('/:groupId/admin/tables/:tableId/exits/:exitId', authenticateToken, requireGroupAdmin, async (req, res) => {
    try {
        const group = req.group;
        const { tableId, exitId } = req.params;
        const table = await get('SELECT * FROM tables WHERE id = ? AND group_id = ? AND is_deleted = 0', [tableId, group.id]);
        if (!table) return res.status(404).json({ error: 'Table not found in this group' });

        await run('UPDATE exit_records SET is_deleted = 1, updated_at = ? WHERE id = ? AND table_id = ?', [Date.now(), exitId, table.id]);
        broadcastAdminTableCorrection(group.id, table.id);
        return res.status(200).json({ message: 'Exit deleted', id: exitId });
    } catch (error) {
        console.error('Error deleting admin exit:', error);
        return res.status(500).json({ error: 'Failed to delete exit' });
    }
});

router.computeSettlementPlan = computeSettlementPlan;

module.exports = router;
