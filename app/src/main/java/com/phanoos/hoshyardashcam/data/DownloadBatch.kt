package com.phanoos.hoshyardashcam.data

/** The files queued since the download queue was last empty, summed up for the progress notification. */
data class DownloadBatch(
    val total: Int,
    val finished: Int,
    val failed: Int,
    /** The file being downloaded right now. */
    val current: DlItem?,
    val percent: Int,
) {
    val active: Boolean get() = finished + failed < total

    /** Number of the current file, as in "2 of 5". */
    val position: Int get() = (finished + failed + 1).coerceAtMost(total)

    companion object {
        /** The latest batch, or null if there is none or all of it was canceled. */
        fun of(items: Map<String, DlItem>): DownloadBatch? {
            val latest = items.values.maxOfOrNull { it.batch } ?: return null
            val files = items.values.filter { it.batch == latest && it.status != DlStatus.CANCELED }
            if (latest == 0 || files.isEmpty()) return null
            // Bytes are exact, but not every camera tells the file sizes in advance.
            val bySize = files.all { it.total > 0 }
            fun weight(i: DlItem) = if (bySize) i.total.toDouble() else 1.0
            val done = files.sumOf {
                weight(it) * when (it.status) {
                    DlStatus.DONE, DlStatus.FAILED -> 1.0
                    else -> it.progress.toDouble()
                }
            }
            return DownloadBatch(
                total = files.size,
                finished = files.count { it.status == DlStatus.DONE },
                failed = files.count { it.status == DlStatus.FAILED },
                current = files.firstOrNull { it.status == DlStatus.RUNNING },
                percent = (done / files.sumOf(::weight) * 100).toInt().coerceIn(0, 100),
            )
        }
    }
}
