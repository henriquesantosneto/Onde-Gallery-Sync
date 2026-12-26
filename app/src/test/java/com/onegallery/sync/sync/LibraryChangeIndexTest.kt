package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryChangeIndexTest {

    @Test
    fun newPhoneMedia_entersIndex() {
        assertTrue(
            localMediaIsNewToIndex(
                canonicalPath = "/storage/emulated/0/DCIM/Camera/nova.jpg",
                localMediaId = 42L,
                knownCanonicalPaths = setOf("/storage/emulated/0/DCIM/Camera/antiga.jpg"),
                knownLocalMediaIds = setOf(7L),
                deletedCanonicalPaths = emptySet(),
            ),
        )
    }

    @Test
    fun knownOrDeletedMedia_staysOut() {
        assertFalse(
            localMediaIsNewToIndex(
                canonicalPath = "/storage/emulated/0/DCIM/Camera/antiga.jpg",
                localMediaId = 7L,
                knownCanonicalPaths = setOf("/storage/emulated/0/DCIM/Camera/antiga.jpg"),
                knownLocalMediaIds = setOf(7L),
                deletedCanonicalPaths = emptySet(),
            ),
        )
        assertFalse(
            localMediaIsNewToIndex(
                canonicalPath = "/storage/emulated/0/DCIM/Camera/apagada.jpg",
                localMediaId = 9L,
                knownCanonicalPaths = emptySet(),
                knownLocalMediaIds = emptySet(),
                deletedCanonicalPaths = setOf("/storage/emulated/0/DCIM/Camera/apagada.jpg"),
            ),
        )
    }
}
