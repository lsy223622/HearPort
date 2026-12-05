package com.hearport.android

import java.io.File
import java.io.IOException
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal data class RetainedLogSummary(val entries: Int, val bytes: Long)

/** Accessed only by the diagnostics writer. */
internal class RetainedDiagnostics(
    private val directory: File,
    private val maxFileBytes: Long,
    private var maxFiles: Int,
) {
    private val entryCounts = mutableMapOf<Int, Int>()

    init {
        retain(maxFiles)
        files().forEach { (index, file) ->
            entryCounts[index] = file.useLines { it.count() }
        }
    }

    fun append(line: String) {
        val bytes = "$line\n".toByteArray(Charsets.UTF_8)
        require(bytes.size <= maxFileBytes)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Unable to create the diagnostics directory")
        }
        val active = file(0)
        if (active.length() + bytes.size > maxFileBytes) {
            delete(maxFiles - 1)
            for (index in maxFiles - 2 downTo 0) {
                val source = file(index)
                if (source.exists()) {
                    Files.move(source.toPath(), file(index + 1).toPath(), REPLACE_EXISTING)
                    entryCounts[index + 1] = entryCounts.remove(index) ?: 0
                }
            }
        }
        active.appendBytes(bytes)
        entryCounts[0] = (entryCounts[0] ?: 0) + 1
    }

    fun retain(maxFiles: Int) {
        for ((index, _) in files()) {
            if (index >= maxFiles) delete(index)
        }
        this.maxFiles = maxFiles
    }

    fun summary() = RetainedLogSummary(entryCounts.values.sum(), files().sumOf { it.second.length() })

    fun copyTo(writer: Writer) {
        for ((_, file) in files().sortedByDescending { it.first }) {
            file.bufferedReader().use { it.copyTo(writer) }
        }
    }

    fun clear() {
        for ((index, _) in files()) delete(index)
    }

    private fun delete(index: Int) {
        Files.deleteIfExists(file(index).toPath())
        entryCounts.remove(index)
    }

    private fun file(index: Int) = File(directory, if (index == 0) "hearport.log" else "hearport.log.$index")

    private fun files(): List<Pair<Int, File>> = directory.listFiles().orEmpty().mapNotNull { candidate ->
        val index = if (candidate.name == "hearport.log") 0
        else candidate.name.substringAfter("hearport.log.", "").toIntOrNull()
        index?.takeIf { candidate.isFile && file(it) == candidate }?.let { it to candidate }
    }
}
