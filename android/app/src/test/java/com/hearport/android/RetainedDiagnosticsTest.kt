package com.hearport.android

import java.io.StringWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RetainedDiagnosticsTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun rotationKeepsTheNewestFilesInExportOrderAcrossRestarts() {
        val directory = temporaryFolder.newFolder()
        val logs = RetainedDiagnostics(directory, maxFileBytes = 12, maxFiles = 2)
        for (entry in 1..6) logs.append("log-$entry")

        val reopened = RetainedDiagnostics(directory, maxFileBytes = 12, maxFiles = 2)
        val export = StringWriter().also(reopened::copyTo).toString()

        assertEquals("log-3\nlog-4\nlog-5\nlog-6\n", export)
        assertEquals(4, reopened.summary().entries)
        assertEquals(24L, reopened.summary().bytes)
    }

    @Test
    fun reducingRetentionKeepsTheActiveAndNewestRotatedFile() {
        val logs = RetainedDiagnostics(temporaryFolder.newFolder(), maxFileBytes = 6, maxFiles = 3)
        for (entry in 1..3) logs.append("log-$entry")

        logs.retain(maxFiles = 2)

        assertEquals("log-2\nlog-3\n", StringWriter().also(logs::copyTo).toString())
        assertEquals(12L, logs.summary().bytes)
    }

    @Test
    fun clearingRemovesActiveAndRotatedLogsAcrossRestarts() {
        val directory = temporaryFolder.newFolder()
        val logs = RetainedDiagnostics(directory, maxFileBytes = 6, maxFiles = 2)
        logs.append("log-1")
        logs.append("log-2")
        logs.clear()

        val reopened = RetainedDiagnostics(directory, maxFileBytes = 6, maxFiles = 2)
        assertTrue(StringWriter().also(reopened::copyTo).toString().isEmpty())
        assertEquals(0, reopened.summary().entries)
        assertEquals(0L, reopened.summary().bytes)
    }
}
