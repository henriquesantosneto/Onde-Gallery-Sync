package com.onegallery.sync.sync

import com.onegallery.sync.data.local.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncPathsMirrorFolderTest {
    @Test
    fun collapsesRepeatedOneGallerySync() {
        assertEquals(
            "Pictures/OneGallerySync/Camera/a.jpg",
            SyncPaths.collapseRepeatedMirrorFolder("Pictures/OneGallerySync/OneGallerySync/Camera/a.jpg"),
        )
    }

    @Test
    fun dropsMirrorNameWhenChosenFolderAlreadyHasIt() {
        assertEquals(
            "Camera/a.jpg",
            SyncPaths.collapseRepeatedMirrorFolder("OneGallerySync/Camera/a.jpg", chosenRoot = "/OneGallerySync"),
        )
    }

    @Test
    fun importKeepsSingleOneGallerySyncFolder() {
        assertEquals(
            "Pictures/OneGallerySync/",
            SyncPaths.galleryFolderFromCanonicalForImport("OneGallerySync/a.jpg", MediaKind.IMAGE),
        )
        assertEquals(
            "Pictures/OneGallerySync/Camera/",
            SyncPaths.galleryFolderFromCanonicalForImport("OneGallerySync/Camera/a.jpg", MediaKind.IMAGE),
        )
    }
}
