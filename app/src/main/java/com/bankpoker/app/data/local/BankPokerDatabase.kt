package com.bankpoker.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.bankpoker.app.data.local.dao.BuyInDao
import com.bankpoker.app.data.local.dao.ExitRecordDao
import com.bankpoker.app.data.local.dao.GroupBalanceDao
import com.bankpoker.app.data.local.dao.PaymentDao
import com.bankpoker.app.data.local.dao.PlayerDao
import com.bankpoker.app.data.local.dao.PlayerGroupDao
import com.bankpoker.app.data.local.dao.PokerTableDao
import com.bankpoker.app.data.local.dao.SettlementRecordDao
import com.bankpoker.app.data.local.dao.EntryFeeRecordDao
import com.bankpoker.app.data.local.dao.OutboxDao
import com.bankpoker.app.data.local.dao.SyncIdMapDao
import com.bankpoker.app.data.local.dao.CachedGroupMemberDao
import com.bankpoker.app.data.local.entity.BuyIn
import com.bankpoker.app.data.local.entity.ExitRecord
import com.bankpoker.app.data.local.entity.GroupBalance
import com.bankpoker.app.data.local.entity.Payment
import com.bankpoker.app.data.local.entity.Player
import com.bankpoker.app.data.local.entity.PlayerGroup
import com.bankpoker.app.data.local.entity.PokerTable
import com.bankpoker.app.data.local.entity.SettlementRecord
import com.bankpoker.app.data.local.entity.EntryFeeRecord
import com.bankpoker.app.data.local.entity.OutboxRecord
import com.bankpoker.app.data.local.entity.SyncIdMapEntity
import com.bankpoker.app.data.local.entity.CachedGroupMember

@Database(
    entities = [
        PokerTable::class,
        Player::class,
        BuyIn::class,
        ExitRecord::class,
        PlayerGroup::class,
        GroupBalance::class,
        Payment::class,
        SettlementRecord::class,
        EntryFeeRecord::class,
        OutboxRecord::class,
        SyncIdMapEntity::class,
        CachedGroupMember::class
    ],
    version = 10,
    exportSchema = false
)
abstract class BankPokerDatabase : RoomDatabase() {
    abstract fun pokerTableDao(): PokerTableDao
    abstract fun playerDao(): PlayerDao
    abstract fun buyInDao(): BuyInDao
    abstract fun exitRecordDao(): ExitRecordDao
    abstract fun playerGroupDao(): PlayerGroupDao
    abstract fun groupBalanceDao(): GroupBalanceDao
    abstract fun paymentDao(): PaymentDao
    abstract fun settlementRecordDao(): SettlementRecordDao
    abstract fun entryFeeRecordDao(): EntryFeeRecordDao
    abstract fun outboxDao(): OutboxDao
    abstract fun syncIdMapDao(): SyncIdMapDao
    abstract fun cachedGroupMemberDao(): CachedGroupMemberDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS `player_groups` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                database.execSQL("CREATE TABLE IF NOT EXISTS `group_balances` (`id` TEXT NOT NULL, `groupId` TEXT NOT NULL, `playerName` TEXT NOT NULL, `balance` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                database.execSQL("CREATE TABLE IF NOT EXISTS `payments` (`id` TEXT NOT NULL, `groupId` TEXT NOT NULL, `fromPlayer` TEXT NOT NULL, `toPlayer` TEXT NOT NULL, `amount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                database.execSQL("ALTER TABLE `poker_tables` ADD COLUMN `groupId` TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `poker_tables` ADD COLUMN `hasEntryFee` INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE `poker_tables` ADD COLUMN `entryFee` INTEGER")
                database.execSQL("ALTER TABLE `players` ADD COLUMN `entryFeePaid` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `settlements` (" +
                        "`id` TEXT NOT NULL, " +
                        "`groupId` TEXT NOT NULL, " +
                        "`tableId` TEXT NOT NULL, " +
                        "`tableName` TEXT NOT NULL, " +
                        "`payerName` TEXT NOT NULL, " +
                        "`receiverName` TEXT NOT NULL, " +
                        "`amount` INTEGER NOT NULL, " +
                        "`paid` INTEGER NOT NULL DEFAULT 0, " +
                        "`timestamp` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `settlements` ADD COLUMN `initialAmount` INTEGER NOT NULL DEFAULT 0")
                database.execSQL("UPDATE `settlements` SET `initialAmount` = `amount` WHERE `initialAmount` = 0")
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `entry_fee_records` (" +
                        "`id` TEXT NOT NULL, " +
                        "`groupId` TEXT NOT NULL, " +
                        "`tableId` TEXT NOT NULL, " +
                        "`tableName` TEXT NOT NULL, " +
                        "`playerName` TEXT NOT NULL, " +
                        "`amount` INTEGER NOT NULL, " +
                        "`paid` INTEGER NOT NULL DEFAULT 0, " +
                        "`timestamp` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `player_groups` ADD COLUMN `mode` TEXT NOT NULL DEFAULT 'OFFLINE'")
                database.execSQL("ALTER TABLE `player_groups` ADD COLUMN `serverId` TEXT")
                database.execSQL("ALTER TABLE `player_groups` ADD COLUMN `inviteCode` TEXT")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `poker_tables` ADD COLUMN `code` TEXT")
                database.execSQL("ALTER TABLE `poker_tables` ADD COLUMN `publishedAt` INTEGER")
                database.execSQL("ALTER TABLE `players` ADD COLUMN `userId` TEXT")
                database.execSQL("ALTER TABLE `players` ADD COLUMN `avatarId` TEXT")
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `outbox_operations` (" +
                        "`id` TEXT NOT NULL, " +
                        "`operationType` TEXT NOT NULL, " +
                        "`targetId` TEXT NOT NULL, " +
                        "`payloadJson` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`attempts` INTEGER NOT NULL DEFAULT 0, " +
                        "`status` TEXT NOT NULL DEFAULT 'PENDING', " +
                        "`lastError` TEXT, " +
                        "PRIMARY KEY(`id`))"
                )
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_poker_tables_groupId` ON `poker_tables` (`groupId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_poker_tables_status` ON `poker_tables` (`status`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_poker_tables_groupId_status` ON `poker_tables` (`groupId`, `status`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_players_tableId` ON `players` (`tableId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_players_userId` ON `players` (`userId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_players_tableId_status` ON `players` (`tableId`, `status`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_buy_ins_tableId` ON `buy_ins` (`tableId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_buy_ins_playerId` ON `buy_ins` (`playerId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_exit_records_tableId` ON `exit_records` (`tableId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_exit_records_playerId` ON `exit_records` (`playerId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_groupId` ON `payments` (`groupId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_entry_fee_records_groupId` ON `entry_fee_records` (`groupId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_entry_fee_records_tableId` ON `entry_fee_records` (`tableId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_group_balances_groupId` ON `group_balances` (`groupId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_settlements_groupId` ON `settlements` (`groupId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_settlements_tableId` ON `settlements` (`tableId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_operations_status` ON `outbox_operations` (`status`)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_id_map` (" +
                        "`localId` TEXT NOT NULL, " +
                        "`serverId` TEXT NOT NULL, " +
                        "`entityType` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`localId`))"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cached_group_members` (" +
                        "`groupId` TEXT NOT NULL, " +
                        "`userId` TEXT NOT NULL, " +
                        "`username` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, " +
                        "`avatarId` TEXT, " +
                        "`role` TEXT NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`groupId`, `userId`))"
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_cached_group_members_groupId` ON `cached_group_members` (`groupId`)")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `entry_fee_records` ADD COLUMN `userId` TEXT")
                database.execSQL("ALTER TABLE `entry_fee_records` ADD COLUMN `username` TEXT")
                database.execSQL("ALTER TABLE `entry_fee_records` ADD COLUMN `avatarId` TEXT")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_entry_fee_records_userId` ON `entry_fee_records` (`userId`)")
            }
        }

        @Volatile
        private var INSTANCE: BankPokerDatabase? = null

        fun getDatabase(context: Context): BankPokerDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    BankPokerDatabase::class.java,
                    "bank_poker_database"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).build()
                INSTANCE = instance
                instance
            }
        }
    }
}
