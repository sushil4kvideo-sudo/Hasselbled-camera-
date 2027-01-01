package com.example.ui.gallery

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
class GalleryDateGroupingTest {

    private fun item(id: Long, dateAddedSec: Long, isVideo: Boolean = false, durationMs: Long = 0L) =
        GalleryMediaItem(
            id = id,
            uri = Uri.parse("content://media/external/video/media/$id"),
            displayName = "item_$id",
            mimeType = if (isVideo) "video/mp4" else "image/jpeg",
            isVideo = isVideo,
            dateAddedSec = dateAddedSec,
            dateModifiedSec = dateAddedSec,
            sizeBytes = 2_097_152L,
            width = 1920,
            height = 1080,
            durationMs = durationMs,
        )

    @Test
    fun groupsItemsIntoTodayAndYesterday() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.MAY, 15, 14, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val todaySec = now / 1000L
        val yesterdaySec = todaySec - 86_400L

        val sections = GalleryDateGrouping.groupByDate(
            items = listOf(
                item(1, todaySec),
                item(2, todaySec - 60L),
                item(3, yesterdaySec),
            ),
            nowMillis = now,
        )

        assertEquals(2, sections.size)
        assertEquals("Today", sections[0].label)
        assertEquals(2, sections[0].items.size)
        assertEquals("Yesterday", sections[1].label)
        assertEquals(1, sections[1].items.size)
    }

    @Test
    fun emptyListReturnsNoSections() {
        assertTrue(GalleryDateGrouping.groupByDate(emptyList()).isEmpty())
    }

    @Test
    fun formatsDurationResolutionAndSize() {
        val shortVideo = item(1, 1_000L, isVideo = true, durationMs = 65_000L)
        assertEquals("1:05", shortVideo.formattedDuration())
        assertEquals("1920 × 1080", shortVideo.formattedResolution())
        assertEquals("2.0 MB", shortVideo.formattedSize())

        val longVideo = item(2, 1_000L, isVideo = true, durationMs = 3_661_000L)
        assertEquals("1:01:01", longVideo.formattedDuration())
    }
}
