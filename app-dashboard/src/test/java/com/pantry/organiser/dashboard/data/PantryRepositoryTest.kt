package com.pantry.organiser.dashboard.data

import android.content.Context
import android.util.Log
import com.pantry.organiser.core.model.PantryItem
import com.pantry.organiser.core.model.PastItem
import com.pantry.organiser.core.network.SyncService
import io.mockk.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Past items are tracked per placement (barcode + shelf + zone): the same product removed from two
 * shelves must leave two past records, and restocking one placement must not erase the other.
 */
class PantryRepositoryTest {

    private val pantryDao = mockk<PantryDao>(relaxed = true)
    private val pastItemDao = mockk<PastItemDao>(relaxed = true)
    private val syncService = mockk<SyncService>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private lateinit var repository: PantryRepository

    private val barcode = "5010067349504"
    private val sugarOnShelf1 = PantryItem(
        id = "sugars1m0000001", name = "Icing Sugar", barcode = barcode,
        shelfNumber = 1, zoneIndex = 2, isAssigned = true
    )
    private val sugarOnShelf5 = PantryItem(
        id = "sugars5r0000001", name = "Icing Sugar", barcode = barcode,
        shelfNumber = 5, zoneIndex = 3, isAssigned = true
    )
    private val pastOnShelf1 = PastItem(id = "pasts1m00000001", name = "Icing Sugar", barcode = barcode, shelfNumber = 1, zoneIndex = 2)
    private val pastOnShelf5 = PastItem(id = "pasts5r00000001", name = "Icing Sugar", barcode = barcode, shelfNumber = 5, zoneIndex = 3)

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        every { pantryDao.getAllItems() } returns flowOf(emptyList())
        every { pastItemDao.getAllPastItems() } returns flowOf(emptyList())
        repository = PantryRepository(pantryDao, pastItemDao, syncService, context)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun `moving a second placement to past items keeps the first placement's past record`() = runTest {
        coEvery { syncService.fetchPastItems(any()) } returns listOf(pastOnShelf1)
        coEvery { syncService.createPastItem(any()) } answers { firstArg() }

        repository.moveToPastItems(sugarOnShelf5)

        coVerify(timeout = 2000) { syncService.createPastItem(match { it.shelfNumber == 5 && it.zoneIndex == 3 }) }
        coVerify(exactly = 0) { syncService.deletePastItem(pastOnShelf1.id) }
        coVerify(exactly = 1) { pastItemDao.deletePastItemsByBarcodeAtLocation(barcode, 5, 3) }
        coVerify(exactly = 0) { pastItemDao.deletePastItemsByBarcodeAtLocation(barcode, 1, 2) }
        coVerify { pastItemDao.insertPastItem(match { it.id == sugarOnShelf5.id && it.shelfNumber == 5 }) }
    }

    @Test
    fun `moving a placement to past items replaces an older past record at the same location`() = runTest {
        coEvery { syncService.fetchPastItems(any()) } returns listOf(pastOnShelf1, pastOnShelf5)
        coEvery { syncService.createPastItem(any()) } answers { firstArg() }

        repository.moveToPastItems(sugarOnShelf5)

        coVerify(timeout = 2000) { syncService.createPastItem(any()) }
        coVerify(exactly = 1) { syncService.deletePastItem(pastOnShelf5.id) }
        coVerify(exactly = 0) { syncService.deletePastItem(pastOnShelf1.id) }
    }

    @Test
    fun `restocking one placement only clears the past record at that location`() = runTest {
        coEvery { pastItemDao.getPastItemsByBarcodeAtLocation(barcode, 5, 3) } returns listOf(pastOnShelf5)
        coEvery { syncService.fetchPastItems(any()) } returns listOf(pastOnShelf1, pastOnShelf5)
        coEvery { syncService.updatePantryItem(any()) } answers { firstArg() }

        repository.updateItem(sugarOnShelf5)

        coVerify(exactly = 1) { pastItemDao.deletePastItemsByBarcodeAtLocation(barcode, 5, 3) }
        // Deleted once from the local lookup and once from the server scan, which also visits shelf 1's record first.
        coVerify(timeout = 2000, atLeast = 2) { syncService.deletePastItem(pastOnShelf5.id) }
        coVerify(exactly = 0) { syncService.deletePastItem(pastOnShelf1.id) }
        coVerify(exactly = 0) { pastItemDao.deletePastItemsByBarcodeAtLocation(barcode, 1, 2) }
    }

    @Test
    fun `removeAllPastItemsForBarcode clears every former placement locally and on the server`() = runTest {
        val otherProduct = PastItem(id = "pastother000001", name = "Rice", barcode = "999", shelfNumber = 4, zoneIndex = 2)
        coEvery { syncService.fetchPastItems(any()) } returns listOf(pastOnShelf1, otherProduct, pastOnShelf5)

        repository.removeAllPastItemsForBarcode(barcode)

        coVerify(exactly = 1) { pastItemDao.deletePastItemsByBarcode(barcode) }
        coVerify(timeout = 2000) { syncService.deletePastItem(pastOnShelf5.id) }
        coVerify(exactly = 1) { syncService.deletePastItem(pastOnShelf1.id) }
        coVerify(exactly = 0) { syncService.deletePastItem(otherProduct.id) }
    }

    @Test
    fun `removePastItem deletes that one past record locally and on the server`() = runTest {
        repository.removePastItem(pastOnShelf1.id)

        coVerify(exactly = 1) { pastItemDao.deleteByIdOrBarcode(pastOnShelf1.id, null) }
        coVerify(timeout = 2000) { syncService.deletePastItem(pastOnShelf1.id) }
    }
}
