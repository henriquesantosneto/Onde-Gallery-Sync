package com.onegallery.sync.data.onedrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphDeltaPathsTest {

    @Test
    fun deltaFileUsesRememberedParentPath() {
        val paths = mapOf("folder-dcim" to "DCIM/Camera")
        assertEquals(
            "DCIM/Camera/IMG_1.jpg",
            canonicalPathFromKnownParent(
                itemName = "IMG_1.jpg",
                parentId = "folder-dcim",
                syncRootId = "root",
                pathsByItemId = paths,
            ),
        )
        assertEquals(
            "IMG_2.jpg",
            canonicalPathFromKnownParent(
                itemName = "IMG_2.jpg",
                parentId = "root",
                syncRootId = "root",
                pathsByItemId = paths,
            ),
        )
        assertNull(
            canonicalPathFromKnownParent(
                itemName = "IMG_3.jpg",
                parentId = "missing",
                syncRootId = "root",
                pathsByItemId = paths,
            ),
        )
    }

    @Test
    fun renamedFolderRewritesChildren() {
        val paths = mutableMapOf(
            "folder" to "DCIM/Camera",
            "photo" to "DCIM/Camera/IMG_1.jpg",
            "other" to "Download/a.jpg",
        )
        rewriteGraphPathPrefix(paths, "DCIM/Camera", "DCIM/Viagem")
        assertEquals("DCIM/Viagem", paths["folder"])
        assertEquals("DCIM/Viagem/IMG_1.jpg", paths["photo"])
        assertEquals("Download/a.jpg", paths["other"])
    }

    @Test
    fun routineDeltaDoesNotRelistTheWholeFolder() {
        assertFalse(
            shouldRunRecursiveRemoteComplement(
                forceRecursiveComplement = false,
                indexBaselineSize = 800,
                mergedFileCount = 800,
                unresolvedDeltaSkips = 0,
                lastRecursiveRemoteFileCount = 800,
                completedFullListing = true,
            ),
        )
        assertTrue(
            shouldRunRecursiveRemoteComplement(
                forceRecursiveComplement = false,
                indexBaselineSize = 800,
                mergedFileCount = 800,
                unresolvedDeltaSkips = 1,
                lastRecursiveRemoteFileCount = 800,
                completedFullListing = true,
            ),
        )
        assertTrue(
            shouldRunRecursiveRemoteComplement(
                forceRecursiveComplement = false,
                indexBaselineSize = 10,
                mergedFileCount = 10,
                unresolvedDeltaSkips = 0,
                lastRecursiveRemoteFileCount = 0,
                completedFullListing = false,
            ),
        )
    }
}
