package com.example.ui.gallery

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Groups gallery items into Today / Yesterday / formatted date sections,
 * mirroring Camera Pro's GalleryDateGrouping.
 */
object GalleryDateGrouping {

    fun groupByDate(
        items: List<GalleryMediaItem>,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<GalleryDateSection> {
        if (items.isEmpty()) return emptyList()
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val displayFormat = SimpleDateFormat("EEE, MMM d, yyyy", Locale.getDefault())
        val sameYearFormat = SimpleDateFormat("EEE, MMM d", Locale.getDefault())

        val todayKey = dayFormat.format(Date(nowMillis))
        val yesterdayCal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val yesterdayKey = dayFormat.format(yesterdayCal.time)
        val currentYear = nowCal.get(Calendar.YEAR)

        val grouped = linkedMapOf<String, Pair<String, MutableList<GalleryMediaItem>>>()
        items.forEach { item ->
            val millis = (if (item.dateAddedSec > 0L) item.dateAddedSec else item.dateModifiedSec) * 1000L
            val date = Date(millis)
            val key = dayFormat.format(date)
            val label = when (key) {
                todayKey -> "Today"
                yesterdayKey -> "Yesterday"
                else -> {
                    val cal = Calendar.getInstance().apply { time = date }
                    if (cal.get(Calendar.YEAR) == currentYear) sameYearFormat.format(date)
                    else displayFormat.format(date)
                }
            }
            val bucket = grouped.getOrPut(key) { label to mutableListOf() }
            bucket.second += item
        }
        return grouped.entries.map { (key, pair) ->
            GalleryDateSection(key = key, label = pair.first, items = pair.second)
        }
    }
}
