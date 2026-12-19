package com.onegallery.sync.data.dropbox

import org.junit.Assert.assertEquals
import org.junit.Test

class DropboxPathsTest {
    @Test
    fun detectsAppFolderPrefixFromRootListing() {
        val prefix = DropboxPaths.mountPrefix(
            listOf(
                "DCIM" to "/Apps/OneGallerySync/DCIM",
                "Camera" to "/Apps/OneGallerySync/Camera",
            ),
        )
        assertEquals("/Apps/OneGallerySync", prefix)
        assertEquals("/DCIM/a.jpg", DropboxPaths.apiPath("/Apps/OneGallerySync/DCIM/a.jpg", prefix))
    }

    @Test
    fun keepsFullDropboxPaths() {
        val prefix = DropboxPaths.mountPrefix(
            listOf(
                "DCIM" to "/DCIM",
                "Apps" to "/Apps",
            ),
        )
        assertEquals("", prefix)
        assertEquals("/DCIM/a.jpg", DropboxPaths.apiPath("/DCIM/a.jpg", prefix))
    }

    @Test
    fun childPathStaysOnApiRoot() {
        assertEquals("/OneGallerySync", DropboxPaths.childPath("", "OneGallerySync"))
        assertEquals("/Fotos/Camera", DropboxPaths.childPath("/Fotos", "Camera"))
    }
}
