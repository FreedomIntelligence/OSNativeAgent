package org.osnative.agent.storage

import java.io.File

/** The same path boundary is used for discovery and every direct-file read. */
class SharedStoragePaths(roots: List<File>) {
    val roots = roots.map { it.canonicalFile }.distinct()

    fun contains(file: File): Boolean {
        val path = file.canonicalFile.toPath()
        return roots.any { root ->
            val base = root.toPath()
            if (!path.startsWith(base) || path == base) false else {
                val relative = base.relativize(path)
                !(relative.nameCount >= 2 && relative.getName(0).toString().equals("Android", true) &&
                    relative.getName(1).toString().lowercase(java.util.Locale.ROOT) in setOf("data", "obb"))
            }
        }
    }
}
