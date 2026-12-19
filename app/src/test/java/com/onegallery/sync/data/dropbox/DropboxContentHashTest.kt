package com.onegallery.sync.data.dropbox

import org.junit.Assert.assertEquals
import org.junit.Test

class DropboxContentHashTest {
    @Test
    fun emptyFileUsesDropboxContentHash() {
        val hash = DropboxContentHash.hex(ByteArray(0).inputStream())
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", hash)
    }

    @Test
    fun folderPathKeepsDropboxRootForm() {
        assertEquals("", DropboxFolderPreferences.normalize("/"))
        assertEquals("/Fotos", DropboxFolderPreferences.normalize("Fotos/"))
        assertEquals("/Fotos/Camera", DropboxFolderPreferences.normalize("/Fotos/Camera"))
    }

    @Test
    fun contentHashShapeIsSixtyFourHexChars() {
        assertEquals(true, DropboxContentHash.looksLikeContentHash("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"))
        assertEquals(false, DropboxContentHash.looksLikeContentHash("abc="))
    }
}
