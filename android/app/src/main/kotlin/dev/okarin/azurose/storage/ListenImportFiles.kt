package dev.okarin.azurose.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Stages picked listening-history files for the Rust importer, which reads local paths.
 *
 * Each picked document is copied into a private folder. A picked ZIP (Spotify and Google
 * Takeout deliver ZIPs, and extracting them first is awkward on a phone) is unpacked instead:
 * only `.json` / `.jsonl` / `.csv` / `.tsv` / `.txt` entries are kept, with entry, size and
 * compression-ratio limits, and entry names never become paths (each is written under an index).
 * The importer detects formats by content, so names are only labels in the report.
 */
object ListenImportFiles {
    /** Same as the Rust importer's per-file limit (`MAX_IMPORT_BYTES`). */
    const val MAX_FILE_BYTES = 256L * 1024 * 1024
    /** Files handed to one import (the Rust side refuses more). */
    const val MAX_FILES = 64
    private const val MAX_ZIP_ENTRIES_SCANNED = 20_000
    private const val MAX_STAGED_BYTES = 1024L * 1024 * 1024
    private const val RATIO_GRACE_BYTES = 8L * 1024 * 1024
    /** Everything one archive may inflate to, skipped entries included. */
    private const val MAX_INFLATED_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_RATIO = 100L
    private val TEXT_EXTENSIONS = setOf("json", "jsonl", "csv", "tsv", "txt")

    /** A staged file: [label] for the report, [file] for the importer; [fromArchive] if unpacked. */
    class Staged(val label: String, val file: File, val fromArchive: Boolean)

    class Result(val files: List<Staged>, val errors: List<Pair<String, String>>)

    /** Copies / unpacks [uris] into [dir] (created fresh). Blocking: call off the main thread. */
    fun stage(context: Context, uris: List<Uri>, dir: File): Result {
        dir.deleteRecursively()
        dir.mkdirs()
        val st = Stager(dir)
        val errors = ArrayList<Pair<String, String>>()
        for (uri in uris) {
            val name = displayName(context, uri)
            try {
                val input = context.contentResolver.openInputStream(uri) ?: error("cannot be opened")
                BufferedInputStream(input).use { buffered ->
                    if (isZip(buffered)) {
                        unzip(buffered, name, st)
                    } else {
                        require(st.files.size < MAX_FILES) { "too many files (max $MAX_FILES)" }
                        val out = st.nextFile()
                        st.copy(buffered, out, null) { "is larger than 256 MB" }
                        st.files += Staged(name, out, fromArchive = false)
                    }
                }
            } catch (e: Exception) {
                errors += name to (e.message ?: "could not be read")
            }
        }
        return Result(st.files, errors)
    }

    /** The staged files so far and the byte budget shared by every picked document. */
    private class Stager(val dir: File) {
        val files = ArrayList<Staged>()
        var used = 0L
        private var seq = 0

        fun nextFile(): File = File(dir, "f${seq++}")

        /**
         * Streams one file (or one archive entry) to [out], or discards it when [out] is null.
         * Limits are checked on every chunk, before anything more is written: the per-file size,
         * the total of written bytes and, inside an archive ([zip]), the compression ratio.
         * A failed copy deletes its partial file and gives its bytes back to the budget.
         */
        fun copy(input: InputStream, out: File?, zip: ZipBudget?, tooLarge: () -> String): Long {
            var total = 0L
            val buf = ByteArray(64 * 1024)
            val os = out?.outputStream()
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (out != null) {
                        used += n
                        if (total > MAX_FILE_BYTES) error(tooLarge())
                        require(used <= MAX_STAGED_BYTES) { "the picked files are too large together" }
                    }
                    zip?.inflated(n)
                    os?.write(buf, 0, n)
                }
                os?.close()
                return total
            } catch (e: Exception) {
                runCatching { os?.close() }
                out?.delete()
                if (out != null) used -= total
                throw e
            }
        }
    }

    /** Decompressed bytes of one archive against the compressed bytes read so far. */
    private class ZipBudget(private val counting: CountingInputStream) {
        private var inflated = 0L

        fun inflated(n: Int) {
            inflated += n
            require(inflated <= MAX_INFLATED_BYTES) { "the archive is too large" }
            require(inflated <= RATIO_GRACE_BYTES || inflated <= MAX_RATIO * counting.count) {
                "the archive looks like a zip bomb"
            }
        }
    }

    private fun isZip(input: BufferedInputStream): Boolean {
        input.mark(4)
        val magic = ByteArray(4)
        var read = 0
        while (read < 4) {
            val n = input.read(magic, read, 4 - read)
            if (n < 0) break
            read += n
        }
        input.reset()
        return read == 4 && magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte() &&
            magic[2] == 3.toByte() && magic[3] == 4.toByte()
    }

    /**
     * Unpacks the history files of one archive. All or nothing: when the archive fails part way
     * (a limit, a corrupt entry), the entries already staged from it are deleted again.
     */
    private fun unzip(input: InputStream, archiveName: String, st: Stager) {
        val counting = CountingInputStream(input)
        val zip = ZipBudget(counting)
        val mine = ArrayList<Staged>()
        var mineBytes = 0L
        var scanned = 0
        try {
            ZipInputStream(counting).use { zis ->
                while (st.files.size + mine.size < MAX_FILES) {
                    val entry = zis.nextEntry ?: break
                    scanned += 1
                    require(scanned <= MAX_ZIP_ENTRIES_SCANNED) { "archive has too many entries" }
                    val path = entry.name.replace('\\', '/')
                    val base = path.substringAfterLast('/')
                    val ext = base.substringAfterLast('.', "").lowercase()
                    val skip = entry.isDirectory || base.isEmpty() || base.startsWith("._") ||
                        path.split('/').any { it == "__MACOSX" } || ext !in TEXT_EXTENSIONS
                    if (skip) {
                        // Drained through the same ratio check: `closeEntry` alone inflates without limit.
                        st.copy(zis, null, zip) { "" }
                    } else {
                        val out = st.nextFile()
                        mineBytes += st.copy(zis, out, zip) { "'$base' in the archive is larger than 256 MB" }
                        mine += Staged("$archiveName › $base", out, fromArchive = true)
                    }
                    zis.closeEntry()
                }
            }
        } catch (e: Exception) {
            mine.forEach { it.file.delete() }
            st.used -= mineBytes
            throw e
        }
        st.files += mine
    }

    fun displayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0) c.getString(i)?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    /** Counts the compressed bytes pulled from the archive (the denominator of the bomb ratio). */
    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var count = 0L
            private set

        override fun read(): Int = super.read().also { if (it >= 0) count++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) count += it }

        override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) count += it }
    }
}
