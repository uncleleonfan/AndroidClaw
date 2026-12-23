package com.androidclaw.core.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.androidclaw.core.data.security.SecureStore
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        SessionEntity::class,
        MessageEntity::class,
        GenerationRunEntity::class,
        SessionDraftEntity::class,
        RollingSummaryEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class ClawDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao
    abstract fun generationRunDao(): GenerationRunDao
    abstract fun sessionDraftDao(): SessionDraftDao
    abstract fun rollingSummaryDao(): RollingSummaryDao
}

object ClawDatabaseFactory {
    const val DATABASE_NAME = "androidclaw.db"

    fun create(context: Context, secureStore: SecureStore): ClawDatabase {
        System.loadLibrary("sqlcipher")
        val passphrase = secureStore.getOrCreateDatabasePassphrase()
        return Room.databaseBuilder(
            context.applicationContext,
            ClawDatabase::class.java,
            DATABASE_NAME,
        )
            .openHelperFactory(SupportOpenHelperFactory(passphrase))
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
    }
}
