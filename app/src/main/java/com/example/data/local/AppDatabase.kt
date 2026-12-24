package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TimerPresetEntity::class,
        SessionHistoryEntity::class,
        ActiveTimerStateEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun timerPresetDao(): TimerPresetDao
    abstract fun sessionHistoryDao(): SessionHistoryDao
    abstract fun activeTimerStateDao(): ActiveTimerStateDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE active_timer_state ADD COLUMN phaseSegmentDurationMs INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE active_timer_state ADD COLUMN phaseSequence INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE active_timer_state ADD COLUMN snoozeEndElapsedRealtimeMs INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE active_timer_state ADD COLUMN snoozeEndEpochMs INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "UPDATE active_timer_state SET phaseSegmentDurationMs = phaseTotalDurationMs WHERE phaseSegmentDurationMs = 0"
                )
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "cadence_timer.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
