package dev.cloudsaver.core

import java.time.Instant
import java.time.OffsetDateTime

/** Ways to order a list. Folders always come before files. */
enum class SortOrder(private val descending: Boolean, private val value: (DriveItem) -> Comparable<*>?) {
    NAME_ASC(false, { null }),
    NAME_DESC(true, { null }),
    MODIFIED_NEWEST(true, { parseDate(it.modifiedAt) }),
    MODIFIED_OLDEST(false, { parseDate(it.modifiedAt) }),
    CREATED_NEWEST(true, { parseDate(it.createdAt) }),
    CREATED_OLDEST(false, { parseDate(it.createdAt) }),
    SIZE_LARGEST(true, { item -> item.size.takeIf { it >= 0 && !item.isFolder } }),
    SIZE_SMALLEST(false, { item -> item.size.takeIf { it >= 0 && !item.isFolder } }),
    TYPE(false, { item -> searchKey(item.name).substringAfterLast('.', "").takeIf { it.isNotEmpty() && !item.isFolder } }),
    ;

    /**
     * Sorts [list]. Items iCloud gives no value for come last in either direction, and
     * equal ones are ordered by name.
     */
    fun <T> sort(list: List<T>, item: (T) -> DriveItem): List<T> {
        // Work the keys out once each; parsing dates inside a comparison would be slow.
        val rows = list.map { Row(it, item(it).isFolder, value(item(it)), searchKey(item(it).name)) }
        val byName = compareBy<Row<T>> { it.name }
        val order = when (this) {
            NAME_ASC -> byName
            NAME_DESC -> byName.reversed()
            else -> {
                val byValue = Comparator<Row<T>> { a, b -> compareValues(a.comparable, b.comparable) }
                compareBy<Row<T>> { it.value == null }
                    .then(if (descending) byValue.reversed() else byValue)
                    .then(byName)
            }
        }
        return rows.sortedWith(compareBy<Row<T>> { !it.isFolder }.then(order)).map { it.source }
    }

    private class Row<T>(val source: T, val isFolder: Boolean, val value: Comparable<*>?, val name: String) {
        // All rows of one list hold the same type, as they come from the same order.
        @Suppress("UNCHECKED_CAST")
        val comparable get() = value as Comparable<Any>?
    }
}

/** Reads a date as iCloud writes it, with any time zone; null when there is none. */
fun parseDate(text: String): Instant? =
    if (text.isEmpty()) null else runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()
