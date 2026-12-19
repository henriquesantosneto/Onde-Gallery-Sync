package com.onegallery.sync.data.dropbox

import com.onegallery.sync.BuildConfig

object DropboxAppConfig {
    const val REDIRECT_URI = "onegallery://dropbox-auth"
    const val SCOPES =
        "account_info.read files.metadata.read files.content.read files.content.write"

    fun appKey(): String = BuildConfig.DROPBOX_APP_KEY.trim()

    fun isConfigured(): Boolean = appKey().isNotEmpty()
}
