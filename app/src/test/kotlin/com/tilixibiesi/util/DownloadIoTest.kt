package com.tilixibiesi.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import java.io.ByteArrayInputStream
import java.io.File

class DownloadIoTest {

    @Test
    fun copyToFile_copiesAllBytesAndReportsProgress() {
        val file = File.createTempFile("download-io-", ".bin")
        try {
            val bytes = ByteArray(40_000) { (it % 251).toByte() }
            val progress = mutableListOf<Long>()
            val result = DownloadIo.copyToFile(
                input = ByteArrayInputStream(bytes),
                target = file,
                expectedBytes = bytes.size.toLong(),
                onProgress = { downloaded, _ -> progress.add(downloaded) }
            )
            assertEquals(bytes.size.toLong(), result.bytes)
            assertEquals(bytes.size.toLong(), result.expectedBytes)
            assertTrue(result.complete)
            assertTrue(file.readBytes().contentEquals(bytes))
            assertEquals(bytes.size.toLong(), progress.last())
        } finally {
            file.delete()
        }
    }

    @Test
    fun copyToFile_marksTruncatedResponseIncomplete() {
        val file = File.createTempFile("download-io-", ".bin")
        try {
            val result = DownloadIo.copyToFile(
                input = ByteArrayInputStream(ByteArray(10)),
                target = file,
                expectedBytes = 100
            )
            assertEquals(10L, result.bytes)
            assertEquals(100L, result.expectedBytes)
            assertFalse(result.complete)
        } finally {
            file.delete()
        }
    }

    @Test
    fun copyToFile_acceptsUnknownLength() {
        val file = File.createTempFile("download-io-", ".bin")
        try {
            val result = DownloadIo.copyToFile(
                input = ByteArrayInputStream(ByteArray(3)),
                target = file,
                expectedBytes = -1
            )
            assertTrue(result.complete)
            assertEquals(3L, result.bytes)
        } finally {
            file.delete()
        }
    }
}
