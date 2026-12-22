package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.data.DlItem
import com.phanoos.hoshyardashcam.data.DlStatus
import com.phanoos.hoshyardashcam.data.DownloadBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadBatchTest {
    private fun items(vararg l: DlItem) = l.associateBy { it.file.url }

    private fun item(name: String, status: DlStatus, done: Long = 0, total: Long = 100, batch: Int = 1) =
        DlItem(CamFile(name, name, "http://cam/$name", size = total), status, done, total, batch = batch)

    @Test
    fun nothingDownloadedYet() = assertNull(DownloadBatch.of(emptyMap()))

    @Test
    fun runningBatchCountsBytesOfAllFiles() {
        val b = DownloadBatch.of(items(item("a", DlStatus.DONE, 100), item("b", DlStatus.RUNNING, 50), item("c", DlStatus.QUEUED), item("d", DlStatus.QUEUED)))!!
        assertTrue(b.active)
        assertEquals("b", b.current?.file?.name)
        assertEquals(2, b.position)
        assertEquals(4, b.total)
        assertEquals(37, b.percent) // 150 of 400 bytes
    }

    @Test
    fun filesOfUnknownSizeAreCountedAsWholeFiles() {
        val b = DownloadBatch.of(items(item("a", DlStatus.DONE, 100), item("b", DlStatus.QUEUED, total = 0)))!!
        assertEquals(50, b.percent)
    }

    @Test
    fun earlierBatchesAndCanceledFilesAreLeftOut() {
        val b = DownloadBatch.of(items(item("old", DlStatus.DONE, 100, batch = 1), item("x", DlStatus.CANCELED, batch = 2), item("a", DlStatus.RUNNING, 10, batch = 2)))!!
        assertEquals(1, b.total)
        assertEquals(1, b.position)
        assertEquals(10, b.percent)
    }

    @Test
    fun finishedBatchReportsFailures() {
        val b = DownloadBatch.of(items(item("a", DlStatus.DONE, 100), item("b", DlStatus.FAILED), item("c", DlStatus.DONE, 100)))!!
        assertFalse(b.active)
        assertEquals(2, b.finished)
        assertEquals(1, b.failed)
        assertNull(b.current)
    }

    @Test
    fun failedFileDoesNotHoldTheProgressBack() {
        val b = DownloadBatch.of(items(item("a", DlStatus.FAILED, 20), item("b", DlStatus.RUNNING, 50)))!!
        assertEquals(2, b.position)
        assertEquals(75, b.percent) // the failed file is over: 100 + 50 of 200
    }

    @Test
    fun canceledBatchLeavesNothingToReport() {
        val b = DownloadBatch.of(items(item("a", DlStatus.CANCELED), item("b", DlStatus.CANCELED)))
        assertNull(b)
    }
}
