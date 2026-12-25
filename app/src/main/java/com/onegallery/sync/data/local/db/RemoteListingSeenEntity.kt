package com.onegallery.sync.data.local.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Caminho visto na listagem completa em curso. A retomada não recomeça essa marca. */
@Entity(tableName = "remote_listing_seen")
data class RemoteListingSeenEntity(
    @PrimaryKey val canonicalPath: String,
)
