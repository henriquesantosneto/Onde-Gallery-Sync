package com.onegallery.sync.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget

class SyncEnumConverters {
    @TypeConverter
    fun fromCloudState(value: CloudSyncState): String = value.name

    @TypeConverter
    fun toCloudState(value: String): CloudSyncState = CloudSyncState.valueOf(value)

    @TypeConverter
    fun fromPendingDelete(value: PendingDeleteTarget): String = value.name

    @TypeConverter
    fun toPendingDelete(value: String): PendingDeleteTarget = PendingDeleteTarget.valueOf(value)
}

@Database(
    entities = [SyncMetadataEntity::class, UserAlbumEntity::class, RemoteListingSeenEntity::class],
    version = 14,
    exportSchema = false,
)
@TypeConverters(SyncEnumConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun syncMetadataDao(): SyncMetadataDao

    abstract fun userAlbumDao(): UserAlbumDao

    abstract fun remoteListingSeenDao(): RemoteListingSeenDao

    companion object {
        fun create(context: Context): AppDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "onegallery_sync.db",
            ).addMigrations(MIGRATION_12_13, MIGRATION_13_14)
                .fallbackToDestructiveMigration()
                .build()
        }

        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE sync_metadata ADD COLUMN localCaptureTimeProbed INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE sync_metadata ADD COLUMN localGpsProbed INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "UPDATE sync_metadata SET localCaptureTimeProbed = 1 " +
                        "WHERE capturedAtSeconds IS NOT NULL AND capturedAtSeconds > 0",
                )
                db.execSQL(
                    "UPDATE sync_metadata SET localGpsProbed = 1 " +
                        "WHERE latitude IS NOT NULL AND longitude IS NOT NULL",
                )
            }
        }

        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS remote_listing_seen (" +
                        "canonicalPath TEXT NOT NULL PRIMARY KEY)",
                )
            }
        }
    }
}
