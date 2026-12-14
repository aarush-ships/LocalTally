package com.aarush.localtally.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        TransactionEntity::class,
        MerchantRuleEntity::class,
        AlertLogEntity::class,
        AlertLogFts::class,
        MuteRuleEntity::class,
        OwnAccountEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class LocalTallyDatabase : RoomDatabase() {
    abstract fun transactionDao(): TransactionDao
    abstract fun merchantRuleDao(): MerchantRuleDao
    abstract fun alertLogDao(): AlertLogDao
    abstract fun muteRuleDao(): MuteRuleDao
    abstract fun ownAccountDao(): OwnAccountDao

    companion object {
        @Volatile
        private var INSTANCE: LocalTallyDatabase? = null

        fun getInstance(context: Context): LocalTallyDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    LocalTallyDatabase::class.java,
                    "localtally.db"
                )
                    // No destructive fallback: a ledger must never be wiped on upgrade.
                    // Add a Migration for every future version bump.
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
