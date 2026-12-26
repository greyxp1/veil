package io.github.greyxp1.veil

import android.content.Context
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val KEEP_MS = 30L * 24 * 60 * 60_000

/** Copies of files from before each edit, private to Veil, so edits can be undone for 30 days. */
class Versions(context: Context) {
    private val root = File(context.noBackupFilesDir, "versions")

    // IDs point to other files once MediaStore rebuilds its database, which also changes its version.
    private val store by lazy { MediaStore.getVersion(context, MediaStore.VOLUME_EXTERNAL_PRIMARY).replace(Regex("\\W"), "-") }

    private fun dir(id: Long) = File(root, "$store-$id")

    /** Each file is named after the time of the edit and its name before it. */
    private fun list(id: Long) = dir(id).listFiles().orEmpty().sortedBy { it.name }

    fun has(id: Long) = list(id).isNotEmpty()

    fun keep(id: Long, file: File) {
        val copy = File(dir(id).apply { mkdirs() }, "${System.currentTimeMillis()} ${file.name}")
        try {
            file.copyTo(copy)
            copy.setLastModified(file.lastModified())
        } catch (e: Exception) {
            copy.delete()
            throw e
        }
    }

    /** Drops the latest copies that match [file], left by edits that were never saved. */
    fun dropUnchanged(id: Long, file: File) {
        for (copy in list(id).asReversed()) if (original(copy) != file.name || !same(copy, file)) return else copy.delete()
    }

    /** Puts [file] back to before its last edit and returns it under its name from then, or null without an edit. */
    fun undo(id: Long, file: File): File? {
        dropUnchanged(id, file)
        val copy = list(id).lastOrNull() ?: return null
        val parent = file.parentFile ?: throw IOException("No parent directory for $file")
        val ext = file.extension.takeIf { it.isNotEmpty() && it.length <= 16 && it.all(Char::isLetterOrDigit) }
        val staged = File.createTempFile(".veil_undo_", if (ext != null) ".$ext" else ".tmp", parent)
        try {
            copy.inputStream().use { input ->
                FileOutputStream(staged).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            staged.setLastModified(copy.lastModified())
            Files.move(staged.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (t: Throwable) {
            staged.delete()
            throw t
        }
        val target = File(parent, original(copy))
        val named = if (target == file || target.exists() || !file.renameTo(target)) file else target
        copy.delete()
        return named
    }

    /** Follows a file that got a new ID by being replaced. */
    fun move(from: Long, to: Long) {
        if (from != to) dir(from).renameTo(dir(to))
    }

    fun forget(id: Long) = dir(id).deleteRecursively()

    fun expire() {
        val oldest = System.currentTimeMillis() - KEEP_MS
        for (dir in root.listFiles().orEmpty()) {
            for (copy in dir.listFiles().orEmpty()) if ((copy.name.substringBefore(' ').toLongOrNull() ?: 0) < oldest) copy.delete()
            // Only succeeds once empty.
            dir.delete()
        }
    }

    private fun original(copy: File) = copy.name.substringAfter(' ')

    private fun same(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        a.inputStream().buffered().use { x ->
            b.inputStream().buffered().use { y ->
                while (true) {
                    val byte = x.read()
                    if (byte != y.read()) return false
                    if (byte < 0) return true
                }
            }
        }
    }
}
