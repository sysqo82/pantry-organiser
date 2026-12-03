package com.pantry.organiser.dashboard.ui

import com.pantry.organiser.core.model.PantryItem
import com.pantry.organiser.core.model.TrackingType
import org.junit.Assert.assertEquals
import org.junit.Test

class PantryShelfGridTest {

    private fun shelved(id: String, shelf: Int, zone: Int) = PantryItem(
        id = id, name = id, shelfNumber = shelf, zoneIndex = zone,
        // Single-unit items count stock by sealedCount, so 1 means one item in stock.
        trackingType = TrackingType.DISCRETE_COUNT, unitsPerPack = 1, activeCount = 1, sealedCount = 1,
        isAssigned = true
    )

    @Test
    fun `a cell holding exactly one item shows a count of 1 instead of looking empty`() {
        assertEquals("S4-R (1)", shelfCellLabel("S4-R", 1))
    }

    @Test
    fun `cells with several items show their count and empty cells show the bare label`() {
        assertEquals("S3-R (2)", shelfCellLabel("S3-R", 2))
        assertEquals("S4-L", shelfCellLabel("S4-L", 0))
    }

    @Test
    fun `cell count includes items on the lower shelves`() {
        val items = listOf(shelved("flour", 4, 3), shelved("rice", 4, 2), shelved("sugar", 5, 3))

        assertEquals(listOf("flour"), itemsInShelfCell(items, 4, 3).map { it.id })
        assertEquals(listOf("sugar"), itemsInShelfCell(items, 5, 3).map { it.id })
    }

    @Test
    fun `cell count matches the stock list by ignoring unshelved and used-up items`() {
        val inStock = shelved("salt", 3, 3)
        val unshelvedPlaceholder = shelved("scan_placeholder", 3, 3).copy(isAssigned = false)
        val usedUp = shelved("empty_jar", 3, 3).copy(activeCount = 0, sealedCount = 0)

        val inCell = itemsInShelfCell(listOf(inStock, unshelvedPlaceholder, usedUp), 3, 3)

        assertEquals(listOf("salt"), inCell.map { it.id })
    }
}
