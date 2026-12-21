package me.rerere.rikkahub.data.sync

import java.io.File
import java.net.URI

/** Only a staged attachment at the exact same relative path proves this backup contains it. */
internal class RestoredAttachmentUrls(
    private val stagedFiles: File,
    private val filesDir: File,
) {
    private val internalPath = Regex(
        """/(?:data/data|data/user/[0-9]+|mnt/expand/[A-Za-z0-9-]+/user/[0-9]+)/[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+/files/(.+)"""
    )

    fun remap(url: String): String {
        if (!url.startsWith("file:///")) return url
        return runCatching {
            val uri = URI(url)
            if (uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null) return url
            val path = uri.path ?: return url
            val relative = internalPath.matchEntire(path)?.groupValues?.get(1) ?: return url
            if (relative.split('/').any { it.isEmpty() } || "%2f" in uri.rawPath.lowercase()) return url
            val original = File(path)
            val target = File(filesDir, relative)
            if (original == target || original.isFile) return url
            val staged = PendingRestore.resolveInside(stagedFiles, relative)
            if (!staged.isFile || staged != File(stagedFiles.canonicalFile, relative)) return url
            if (PendingRestore.resolveInside(filesDir, relative) != File(filesDir.canonicalFile, relative)) return url
            URI("file", "", target.absolutePath, null).toASCIIString()
        }.getOrDefault(url)
    }
}
