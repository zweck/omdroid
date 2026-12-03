package com.phoshdroid.app.proot

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Durable backing files for PRoot's hard-link emulation, shared by both sessions. */
object ProotLinkStorage {
    // PRoot canonicalizes -r, but records PROOT_L2S_DIR literally in links.
    // Android's /data/user/0 and /data/data aliases must use the same spelling.
    // Resolve the root only: prepare() must still reject a redirected .l2s.
    fun directory(rootfs: File): File = File(rootfs.canonicalFile, ".l2s")

    fun prepare(rootfs: File) {
        val path = File(rootfs, ".l2s").toPath()
        try {
            Files.createDirectory(path)
        } catch (_: FileAlreadyExistsException) {
            // Reuse existing backing files; clearing them would lose guest data.
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Guest link storage is not a directory")
        }
    }
}
