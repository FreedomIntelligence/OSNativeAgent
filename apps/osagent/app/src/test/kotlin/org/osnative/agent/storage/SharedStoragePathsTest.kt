package org.osnative.agent.storage

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedStoragePathsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun sharedFilesAndAppMediaAreWithinMountedVolume() {
        val root = temp.newFolder("volume")
        val paths = SharedStoragePaths(listOf(root))
        for (name in listOf("Download/example.pdf", "Documents/example.txt", "Android/media/app/photo.jpg"))
            assertTrue(name, paths.contains(File(root, name)))
        assertFalse(paths.contains(root))
        assertFalse(SharedStoragePaths(emptyList()).contains(File(root, "a.pdf")))
    }

    @Test fun privateTreesAndCanonicalEscapesAreRejected() {
        val root = temp.newFolder("volume")
        val paths = SharedStoragePaths(listOf(root))
        for (name in listOf("Android/data", "Android/data/app/private.pdf", "Android/obb/a",
                "Download/../Android/data/a", "../volume-other/a", "../private/a"))
            assertFalse(name, paths.contains(File(root, name)))
        val privateDir = temp.newFolder("private")
        Files.createSymbolicLink(File(root, "escape").toPath(), privateDir.toPath())
        assertFalse(paths.contains(File(root, "escape/secret.pdf")))
    }

    @Test fun symlinkedRootAndSecondMountedVolumeAreCanonicalized() {
        val root = temp.newFolder("volume")
        val alias = File(temp.root, "alias")
        Files.createSymbolicLink(alias.toPath(), root.toPath())
        val removable = temp.newFolder("card")
        val paths = SharedStoragePaths(listOf(alias, root, removable))
        assertEquals(2, paths.roots.size)
        assertTrue(paths.contains(File(alias, "Download/a.pdf")))
        assertTrue(paths.contains(File(removable, "Documents/b.pdf")))
    }
}
