package com.example.core.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        CameraEntity::class,
        TopicEntity::class,
        ClipLedgerEntity::class,
        MissingGapEntity::class,
        PacerStateEntity::class,
        FgsRuntimeLedgerEntity::class,
        PtzPresetEntity::class,
        SurveillanceEventEntity::class,
        SurveillanceSummaryEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class MiCamDatabase : RoomDatabase() {
    abstract fun micamDao(): MiCamDao
    abstract fun surveillanceDao(): SurveillanceDao

    companion object {
        @Volatile
        private var instance: MiCamDatabase? = null

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `surveillance_events` (
                        `id` TEXT NOT NULL,
                        `cameraDid` TEXT NOT NULL,
                        `timestampMs` INTEGER NOT NULL,
                        `kind` TEXT NOT NULL,
                        `label` TEXT NOT NULL,
                        `confidence` REAL NOT NULL,
                        `bboxNormJson` TEXT NOT NULL,
                        `motionCentroidJson` TEXT NOT NULL,
                        `zoneName` TEXT NOT NULL,
                        `snapshotPath` TEXT NOT NULL,
                        `durationSec` INTEGER NOT NULL,
                        `linkedEventId` TEXT,
                        `aiTag` TEXT,
                        `aiAction` TEXT,
                        `aiSuspicious` INTEGER NOT NULL,
                        `aiNote` TEXT,
                        `linkedRdtClipTs` INTEGER,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_surveillance_events_timestampMs` ON `surveillance_events` (`timestampMs`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_surveillance_events_cameraDid_timestampMs` ON `surveillance_events` (`cameraDid`, `timestampMs`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_surveillance_events_kind` ON `surveillance_events` (`kind`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `surveillance_summaries` (
                        `id` TEXT NOT NULL,
                        `scope` TEXT NOT NULL,
                        `startMs` INTEGER NOT NULL,
                        `endMs` INTEGER NOT NULL,
                        `cameraFilter` TEXT NOT NULL,
                        `summaryText` TEXT NOT NULL,
                        `notableEventIdsJson` TEXT NOT NULL,
                        `modelUsed` TEXT NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_surveillance_summaries_createdAtMs` ON `surveillance_summaries` (`createdAtMs`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_surveillance_summaries_scope_startMs` ON `surveillance_summaries` (`scope`, `startMs`)"
                )
            }
        }

        fun getInstance(context: Context): MiCamDatabase =
            instance ?: synchronized(this) {
                instance ?: run {
                    com.example.core.data.BootGate.auditRoomOpen()
                    Room.databaseBuilder(
                        context.applicationContext,
                        MiCamDatabase::class.java,
                        "micam_wal.db"
                    )
                        .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                        .addMigrations(MIGRATION_3_4)
                        .build()
                        .also { instance = it }
                }
            }
    }
}
