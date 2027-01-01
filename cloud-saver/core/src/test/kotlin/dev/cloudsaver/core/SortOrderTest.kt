package dev.cloudsaver.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SortOrderTest {
    private fun item(name: String, folder: Boolean = false, size: Long = -1, modified: String = "", created: String = "") =
        DriveItem(name, folder, name, name, "z", size = size, modifiedAt = modified, createdAt = created)

    private val items = listOf(
        item("b.txt", size = 10, modified = "2026-01-02T00:00:00Z", created = "2020-01-01T00:00:00Z"),
        // Later than b.txt as text, earlier as a moment in time.
        item("Ảnh.jpg", size = 9, modified = "2026-01-02T05:00:00+07:00", created = "2021-01-01T00:00:00Z"),
        item("c.pdf", size = 200),
        item("Zoo", folder = true, created = "2019-01-01T00:00:00Z"),
        item("đồ án", folder = true, created = "2022-01-01T00:00:00Z"),
    )

    private fun names(order: SortOrder) = order.sort(items) { it }.joinToString(",") { it.name }

    @Test fun `every order keeps folders first and unknown values last`() {
        assertEquals("đồ án,Zoo,Ảnh.jpg,b.txt,c.pdf", names(SortOrder.NAME_ASC))
        assertEquals("Zoo,đồ án,c.pdf,b.txt,Ảnh.jpg", names(SortOrder.NAME_DESC))
        assertEquals("đồ án,Zoo,b.txt,Ảnh.jpg,c.pdf", names(SortOrder.MODIFIED_NEWEST))
        assertEquals("đồ án,Zoo,Ảnh.jpg,b.txt,c.pdf", names(SortOrder.MODIFIED_OLDEST))
        assertEquals("đồ án,Zoo,Ảnh.jpg,b.txt,c.pdf", names(SortOrder.CREATED_NEWEST))
        assertEquals("Zoo,đồ án,b.txt,Ảnh.jpg,c.pdf", names(SortOrder.CREATED_OLDEST))
        assertEquals("đồ án,Zoo,c.pdf,b.txt,Ảnh.jpg", names(SortOrder.SIZE_LARGEST))
        assertEquals("đồ án,Zoo,Ảnh.jpg,b.txt,c.pdf", names(SortOrder.SIZE_SMALLEST))
        assertEquals("đồ án,Zoo,Ảnh.jpg,c.pdf,b.txt", names(SortOrder.TYPE))
    }
}
