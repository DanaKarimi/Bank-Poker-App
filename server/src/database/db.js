const sqlite3 = require('sqlite3').verbose();
const fs = require('fs');
const path = require('path');
const dotenv = require('dotenv');

// Ensure environment variables are loaded if db.js is loaded standalone
if (!process.env.DATABASE_PATH) {
    dotenv.config({ path: path.resolve(__dirname, '../../.env') });
}

// Database file path: configurable via DATABASE_PATH, defaults to server/bankpoker.db
const defaultDbPath = path.resolve(__dirname, '../../bankpoker.db');
const dbPath = process.env.DATABASE_PATH ? path.resolve(process.env.DATABASE_PATH) : defaultDbPath;

// Ensure database directory exists before connecting
const dbDir = path.dirname(dbPath);
if (!fs.existsSync(dbDir)) {
    fs.mkdirSync(dbDir, { recursive: true });
}

// SQLite connection
const db = new sqlite3.Database(dbPath, (err) => {
    if (err) {
        console.error('Failed to connect to SQLite database:', err.message);
    } else {
        console.log(`Connected to SQLite database at ${dbPath}`);
    }
});

// Promisified helper methods
const run = (sql, params = []) => {
    return new Promise((resolve, reject) => {
        db.run(sql, params, function (err) {
            if (err) return reject(err);
            resolve({ lastID: this.lastID, changes: this.changes });
        });
    });
};

const get = (sql, params = []) => {
    return new Promise((resolve, reject) => {
        db.get(sql, params, (err, row) => {
            if (err) return reject(err);
            resolve(row);
        });
    });
};

const all = (sql, params = []) => {
    return new Promise((resolve, reject) => {
        db.all(sql, params, (err, rows) => {
            if (err) return reject(err);
            resolve(rows);
        });
    });
};

const exec = (sql) => {
    return new Promise((resolve, reject) => {
        db.exec(sql, (err) => {
            if (err) return reject(err);
            resolve();
        });
    });
};

// Initialize database schema
const initDb = async () => {
    try {
        // SQLite performance & integrity PRAGMAs
        await run('PRAGMA journal_mode = WAL;');
        await run('PRAGMA busy_timeout = 5000;');
        await run('PRAGMA synchronous = NORMAL;');
        await run('PRAGMA cache_size = -16000;');
        await run('PRAGMA temp_store = MEMORY;');
        await run('PRAGMA foreign_keys = ON;');

        const schemaPath = path.join(__dirname, 'schema.sql');
        const schemaSql = fs.readFileSync(schemaPath, 'utf8');
        await exec(schemaSql);

        // Safe column migrations for existing databases
        const usersColumns = await all("PRAGMA table_info(users)");
        const userColNames = usersColumns.map(c => c.name);
        if (!userColNames.includes('display_name')) {
            await run("ALTER TABLE users ADD COLUMN display_name TEXT DEFAULT ''");
        }
        if (!userColNames.includes('avatar_id')) {
            await run("ALTER TABLE users ADD COLUMN avatar_id TEXT DEFAULT 'avatar_1'");
        }
        if (!userColNames.includes('updated_at')) {
            await run("ALTER TABLE users ADD COLUMN updated_at INTEGER DEFAULT 0");
        }

        const groupsColumns = await all("PRAGMA table_info(groups)");
        const groupColNames = groupsColumns.map(c => c.name);
        if (!groupColNames.includes('owner_user_id')) {
            await run("ALTER TABLE groups ADD COLUMN owner_user_id TEXT");
        }

        const tablesColumns = await all("PRAGMA table_info(tables)");
        const tableColNames = tablesColumns.map(c => c.name);
        if (!tableColNames.includes('creator_user_id')) {
            await run("ALTER TABLE tables ADD COLUMN creator_user_id TEXT");
        }
        if (!tableColNames.includes('code')) {
            await run("ALTER TABLE tables ADD COLUMN code TEXT");
        }
        if (!tableColNames.includes('published_at')) {
            await run("ALTER TABLE tables ADD COLUMN published_at INTEGER");
        }

        const playersColumns = await all("PRAGMA table_info(players)");
        const playerColNames = playersColumns.map(c => c.name);
        if (!playerColNames.includes('user_linked_at')) {
            await run("ALTER TABLE players ADD COLUMN user_linked_at INTEGER");
        }

        const gmColumns = await all("PRAGMA table_info(group_members)");
        const gmColNames = gmColumns.map(c => c.name);
        if (!gmColNames.includes('is_deleted')) {
            await run("ALTER TABLE group_members ADD COLUMN is_deleted INTEGER DEFAULT 0");
        }
        if (!gmColNames.includes('removed_at')) {
            await run("ALTER TABLE group_members ADD COLUMN removed_at INTEGER");
        }
        if (!gmColNames.includes('removed_by')) {
            await run("ALTER TABLE group_members ADD COLUMN removed_by TEXT");
        }

        const efColumns = await all("PRAGMA table_info(entry_fee_records)");
        const efColNames = efColumns.map(c => c.name);
        if (!efColNames.includes('user_id')) {
            await run("ALTER TABLE entry_fee_records ADD COLUMN user_id TEXT");
        }

        // Ensure additive performance indexes exist on existing databases
        const perfIndexes = [
            'CREATE INDEX IF NOT EXISTS idx_players_table_deleted ON players(table_id, is_deleted)',
            'CREATE INDEX IF NOT EXISTS idx_players_user ON players(user_id)',
            'CREATE INDEX IF NOT EXISTS idx_buy_ins_table_deleted ON buy_ins(table_id, is_deleted)',
            'CREATE INDEX IF NOT EXISTS idx_buy_ins_player ON buy_ins(player_id)',
            'CREATE INDEX IF NOT EXISTS idx_exit_records_table_deleted ON exit_records(table_id, is_deleted)',
            'CREATE INDEX IF NOT EXISTS idx_exit_records_player ON exit_records(player_id)',
            'CREATE INDEX IF NOT EXISTS idx_tables_group_deleted_status ON tables(group_id, is_deleted, status)',
            'CREATE INDEX IF NOT EXISTS idx_payments_group_deleted ON payments(group_id, is_deleted)',
            'CREATE INDEX IF NOT EXISTS idx_entry_fee_records_group_deleted ON entry_fee_records(group_id, is_deleted)',
            'CREATE INDEX IF NOT EXISTS idx_entry_fee_records_table_player ON entry_fee_records(table_id, player_name)',
            'CREATE INDEX IF NOT EXISTS idx_entry_fee_records_user ON entry_fee_records(user_id)',
            'CREATE INDEX IF NOT EXISTS idx_notifications_user_read_created ON notifications(user_id, read, created_at)',
            'CREATE INDEX IF NOT EXISTS idx_password_resets_user_status ON password_reset_requests(user_id, status)',
            'CREATE INDEX IF NOT EXISTS idx_password_resets_code ON password_reset_requests(reset_code)',
            'CREATE INDEX IF NOT EXISTS idx_password_resets_created ON password_reset_requests(created_at)',
            'CREATE INDEX IF NOT EXISTS idx_processed_ops_created_at ON processed_client_ops(created_at)'
        ];
        for (const indexSql of perfIndexes) {
            await run(indexSql);
        }

        // Idempotent transactional backfill: link entry_fee_records & players to canonical user_id
        await backfillEntryFeeIdentities();

        // Prune idempotency records older than 30 days
        const thirtyDaysAgo = Date.now() - (30 * 24 * 60 * 60 * 1000);
        await run('DELETE FROM processed_client_ops WHERE created_at < ?', [thirtyDaysAgo]);

        // Auto-generate VAPID keys into system_settings if not already present
        const existingPubKey = await get("SELECT value FROM system_settings WHERE key = 'vapid_public_key'");
        if (!existingPubKey) {
            try {
                const webpush = require('web-push');
                const vapidKeys = webpush.generateVAPIDKeys();
                await run("INSERT OR REPLACE INTO system_settings (key, value) VALUES ('vapid_public_key', ?)", [vapidKeys.publicKey]);
                await run("INSERT OR REPLACE INTO system_settings (key, value) VALUES ('vapid_private_key', ?)", [vapidKeys.privateKey]);
                console.log('Generated fresh VAPID keys for Web Push');
            } catch (vapidErr) {
                console.warn('Failed to generate VAPID keys:', vapidErr.message);
            }
        }

        console.log('Database schema initialized successfully');
    } catch (error) {
        console.error('Error initializing database schema:', error);
        throw error;
    }
};

/**
 * Safe, idempotent transactional backfill that links historical players & entry_fee_records
 * where user_id IS NULL (or entry_fee_records.player_name is stale) to the matching group
 * member's canonical user_id and current display_name. Never deletes financial rows.
 */
const backfillEntryFeeIdentities = async () => {
    const now = Date.now();
    let linkedPlayers = 0;
    let updatedEntryFees = 0;

    await run('BEGIN IMMEDIATE');
    try {
        const allUsers = await all('SELECT id, username, display_name FROM users');
        const userCanonicalName = new Map();
        for (const u of allUsers) {
            const canonical = (u.display_name && u.display_name.trim()) || (u.username && u.username.trim()) || '';
            if (u.id) {
                userCanonicalName.set(String(u.id), canonical);
            }
        }

        const groupRows = await all(
            `SELECT DISTINCT id AS group_id FROM groups WHERE is_deleted = 0
             UNION
             SELECT DISTINCT group_id FROM tables WHERE group_id IS NOT NULL AND is_deleted = 0
             UNION
             SELECT DISTINCT group_id FROM entry_fee_records WHERE group_id IS NOT NULL AND is_deleted = 0`
        );

        const addAlias = (map, rawName, uid) => {
            const norm = (rawName || '').trim().toLowerCase();
            if (!norm || !uid) return;
            if (!map.has(norm)) map.set(norm, new Set());
            map.get(norm).add(String(uid));
        };

        for (const gRow of groupRows) {
            const gid = gRow.group_id;
            if (!gid) continue;

            const directAliasSets = new Map();
            const historyAliasSets = new Map();

            // 1. Active & past group members (username + display_name)
            const members = await all(
                `SELECT gm.user_id, u.username, u.display_name
                 FROM group_members gm
                 JOIN users u ON u.id = gm.user_id
                 WHERE gm.group_id = ?`,
                [gid]
            );
            for (const m of members) {
                addAlias(directAliasSets, m.username, m.user_id);
                addAlias(directAliasSets, m.display_name, m.user_id);
            }

            // 2. Linked players across this group's tables (preserves historical aliases like shayan -> Nik/BigDickOnTheTable)
            const linkedGroupPlayers = await all(
                `SELECT p.id, p.table_id, p.user_id, p.name, u.username, u.display_name
                 FROM players p
                 JOIN tables t ON (p.table_id = t.id OR p.table_id = t.server_id)
                 LEFT JOIN users u ON u.id = p.user_id
                 WHERE (t.group_id = ? OR t.group_id IN (SELECT server_id FROM groups WHERE id = ? AND server_id IS NOT NULL))
                   AND p.user_id IS NOT NULL AND p.is_deleted = 0 AND t.is_deleted = 0`,
                [gid, gid]
            );
            for (const lp of linkedGroupPlayers) {
                addAlias(directAliasSets, lp.username, lp.user_id);
                addAlias(directAliasSets, lp.display_name, lp.user_id);
                addAlias(historyAliasSets, lp.name, lp.user_id);
            }

            // 3. Already-linked entry_fee_records in this group
            const linkedFees = await all(
                `SELECT ef.user_id, ef.player_name, u.username, u.display_name
                 FROM entry_fee_records ef
                 LEFT JOIN users u ON u.id = ef.user_id
                 WHERE ef.group_id = ? AND ef.user_id IS NOT NULL AND ef.is_deleted = 0`,
                [gid]
            );
            for (const lf of linkedFees) {
                addAlias(directAliasSets, lf.username, lf.user_id);
                addAlias(directAliasSets, lf.display_name, lf.user_id);
                addAlias(historyAliasSets, lf.player_name, lf.user_id);
            }

            const resolveAlias = (rawName) => {
                const norm = (rawName || '').trim().toLowerCase();
                if (!norm) return null;
                const directSet = directAliasSets.get(norm);
                if (directSet && directSet.size === 1) {
                    return Array.from(directSet)[0];
                }
                const histSet = historyAliasSets.get(norm);
                if (histSet && histSet.size === 1) {
                    return Array.from(histSet)[0];
                }
                return null;
            };

            // 4. Link unlinked players rows in this group (preserve historical p.name so legacy payments remain intact)
            const unlinkedPlayers = await all(
                `SELECT p.id, p.table_id, p.name
                 FROM players p
                 JOIN tables t ON (p.table_id = t.id OR p.table_id = t.server_id)
                 WHERE (t.group_id = ? OR t.group_id IN (SELECT server_id FROM groups WHERE id = ? AND server_id IS NOT NULL))
                   AND (p.user_id IS NULL OR TRIM(p.user_id) = '')
                   AND p.is_deleted = 0 AND t.is_deleted = 0`,
                [gid, gid]
            );
            for (const up of unlinkedPlayers) {
                const matchedUid = resolveAlias(up.name);
                if (matchedUid && userCanonicalName.has(matchedUid)) {
                    await run(
                        `UPDATE players
                         SET user_id = ?, user_linked_at = COALESCE(user_linked_at, ?), updated_at = ?
                         WHERE id = ?`,
                        [matchedUid, now, now, up.id]
                    );
                    linkedPlayers++;
                }
            }

            // 5. Build table-scoped lookup from all linked players in this group (including newly linked rows)
            const allLinkedTablePlayers = await all(
                `SELECT p.table_id, t.server_id AS table_server_id, p.user_id, p.name
                 FROM players p
                 JOIN tables t ON (p.table_id = t.id OR p.table_id = t.server_id)
                 WHERE (t.group_id = ? OR t.group_id IN (SELECT server_id FROM groups WHERE id = ? AND server_id IS NOT NULL))
                   AND p.user_id IS NOT NULL AND p.is_deleted = 0 AND t.is_deleted = 0`,
                [gid, gid]
            );
            const tablePlayerUid = new Map();
            for (const tp of allLinkedTablePlayers) {
                const norm = (tp.name || '').trim().toLowerCase();
                if (!norm) continue;
                if (tp.table_id) tablePlayerUid.set(`${String(tp.table_id).trim()}::${norm}`, String(tp.user_id));
                if (tp.table_server_id) tablePlayerUid.set(`${String(tp.table_server_id).trim()}::${norm}`, String(tp.user_id));
            }

            // 6. Link & normalize entry_fee_records in this group
            const feeRows = await all(
                `SELECT id, table_id, user_id, player_name
                 FROM entry_fee_records
                 WHERE group_id = ? AND is_deleted = 0`,
                [gid]
            );
            for (const ef of feeRows) {
                const norm = (ef.player_name || '').trim().toLowerCase();
                let targetUid = (ef.user_id && userCanonicalName.has(String(ef.user_id))) ? String(ef.user_id) : null;
                if (!targetUid && ef.table_id && norm) {
                    targetUid = tablePlayerUid.get(`${String(ef.table_id).trim()}::${norm}`) || null;
                }
                if (!targetUid && norm) {
                    targetUid = resolveAlias(ef.player_name);
                }
                if (targetUid && userCanonicalName.has(targetUid)) {
                    const canonicalName = userCanonicalName.get(targetUid) || ef.player_name;
                    if (ef.user_id !== targetUid || ef.player_name !== canonicalName) {
                        await run(
                            `UPDATE entry_fee_records
                             SET user_id = ?, player_name = ?, updated_at = ?
                             WHERE id = ?`,
                            [targetUid, canonicalName, now, ef.id]
                        );
                        updatedEntryFees++;
                    }
                }
            }
        }

        await run('COMMIT');
        if (linkedPlayers > 0 || updatedEntryFees > 0) {
            console.log(`Entry fee identity backfill complete: linked ${linkedPlayers} players, normalized ${updatedEntryFees} entry_fee_records`);
        }
    } catch (err) {
        try {
            await run('ROLLBACK');
        } catch (_) {}
        console.error('Error during backfillEntryFeeIdentities:', err);
        throw err;
    }
};

module.exports = {
    db,
    run,
    get,
    all,
    exec,
    initDb,
    backfillEntryFeeIdentities
};
