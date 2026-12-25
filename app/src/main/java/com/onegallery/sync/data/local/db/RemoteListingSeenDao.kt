package com.onegallery.sync.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface RemoteListingSeenDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<RemoteListingSeenEntity>)

    @Query("SELECT EXISTS(SELECT 1 FROM remote_listing_seen WHERE canonicalPath = :canonicalPath)")
    suspend fun contains(canonicalPath: String): Boolean

    @Query(
        """
        SELECT canonicalPath FROM remote_listing_seen
        WHERE canonicalPath > :afterPath
        ORDER BY canonicalPath ASC
        LIMIT :limit
        """,
    )
    suspend fun pathPageAfter(afterPath: String, limit: Int): List<String>

    @Query("SELECT COUNT(*) FROM remote_listing_seen")
    suspend fun count(): Int

    @Query("DELETE FROM remote_listing_seen")
    suspend fun clear()
}
