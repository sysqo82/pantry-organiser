package com.pantry.organiser.ingestion

import app.cash.turbine.test
import com.pantry.organiser.core.model.BatchPayload
import com.pantry.organiser.core.model.PantryItem
import com.pantry.organiser.core.network.OffProduct
import com.pantry.organiser.core.network.OpenFoodFactsRepository
import com.pantry.organiser.core.network.SyncService
import com.pantry.organiser.ingestion.scanner.ContinuousScanner
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IngestionViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private val scanner: ContinuousScanner = mockk(relaxed = true)
    private val feedbackController: FeedbackController = mockk(relaxed = true)
    private val syncService: SyncService = mockk(relaxed = true)
    private val offRepository: OpenFoodFactsRepository = mockk(relaxed = true)

    private val barcodeFlow = MutableSharedFlow<String>()

    private lateinit var viewModel: IngestionViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockkStatic(android.util.Log::class)
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0

        every { scanner.barcodes } returns barcodeFlow
        every { feedbackController.effects } returns flowOf()
        val authRepository = mockk<com.pantry.organiser.core.network.AuthRepository>(relaxed = true)
        every { authRepository.isLoggedIn } returns kotlinx.coroutines.flow.MutableStateFlow(true)
        viewModel = IngestionViewModel(scanner, feedbackController, syncService, offRepository, authRepository)
    }

    @After
    fun tearDown() {
        unmockkStatic(android.util.Log::class)
        Dispatchers.resetMain()
    }

    @Test
    fun `initial state is HOME with empty items`() {
        val state = viewModel.uiState.value
        assertEquals(IngestionMode.HOME, state.mode)
        assertTrue(state.scannedItems.isEmpty())
        assertTrue(state.items.isEmpty())
        assertFalse(state.isSending)
    }

    @Test
    fun `setMode updates UI state mode`() {
        viewModel.setMode(IngestionMode.INSERT)
        assertEquals(IngestionMode.INSERT, viewModel.uiState.value.mode)

        viewModel.setMode(IngestionMode.CHECK)
        assertEquals(IngestionMode.CHECK, viewModel.uiState.value.mode)
    }

    @Test
    fun `scanning barcode in CHECK mode for existing item signals success and sets scannedCheckItem`() = runTest {
        val existing = PantryItem(id = "123", name = "Sweetcorn", barcode = "5000123456789", shelfNumber = 1, zoneIndex = 1, isAssigned = true)
        coEvery { syncService.fetchPantryItems(any()) } returns listOf(existing)

        viewModel.setMode(IngestionMode.CHECK)

        barcodeFlow.emit("5000123456789")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(IngestionMode.HOME, viewModel.uiState.value.mode)
        assertEquals(existing, viewModel.uiState.value.scannedCheckItem)
        verify { feedbackController.signalSuccess() }
    }

    @Test
    fun `scanning barcode in CHECK mode for item not in pantry signals unknown and populates checkedNotFound`() = runTest {
        coEvery { syncService.fetchPantryItems(any()) } returns emptyList()

        viewModel.setMode(IngestionMode.CHECK)

        barcodeFlow.emit("9999999999999")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(IngestionMode.HOME, viewModel.uiState.value.mode)
        assertNull(viewModel.uiState.value.scannedCheckItem)
        assertNotNull(viewModel.uiState.value.checkedNotFound)
        assertEquals("9999999999999", viewModel.uiState.value.checkedNotFound?.barcode)
        verify { feedbackController.signalUnknown() }
    }

    @Test
    fun `scanning barcode in INSERT mode enriches item via OpenFoodFacts`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)

        val mockProduct = OffProduct(
            productName = "Tesco Milk",
            brands = "Tesco",
            imageUrl = "https://example.com/milk.jpg",
            weight = "1L"
        )
        coEvery { offRepository.getProduct("5000123456789") } returns mockProduct

        barcodeFlow.emit("5000123456789")
        testDispatcher.scheduler.advanceUntilIdle()

        val scanned = viewModel.uiState.value.scannedItems
        assertEquals(1, scanned.size)
        assertEquals("5000123456789", scanned[0].barcode)
        assertEquals("Tesco Milk", scanned[0].productName)
        assertEquals("Tesco", scanned[0].brand)
        assertEquals("https://example.com/milk.jpg", scanned[0].imageUrl)
        assertEquals("1L", scanned[0].quantity)

        verify { feedbackController.signalSuccess() }
    }

    @Test
    fun `scanning duplicate barcode in INSERT mode signals duplicate without adding new item`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)

        coEvery { offRepository.getProduct("5000123456789") } returns null

        barcodeFlow.emit("5000123456789")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.scannedItems.size)

        // Rescan duplicate
        barcodeFlow.emit("5000123456789")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.scannedItems.size)
        verify { feedbackController.signalDuplicate() }
    }

    @Test
    fun `scanning barcode in INSERT mode sets Unknown Product when OFF returns null`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)
        coEvery { offRepository.getProduct("1111111111111") } returns null

        barcodeFlow.emit("1111111111111")
        testDispatcher.scheduler.advanceUntilIdle()

        val scanned = viewModel.uiState.value.scannedItems
        assertEquals(1, scanned.size)
        assertEquals("Unknown Product", scanned[0].productName)
    }

    @Test
    fun `scanning barcode in INSERT mode sets Network Error when OFF repository throws exception`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)
        coEvery { offRepository.getProduct("2222222222222") } throws RuntimeException("Network down")

        barcodeFlow.emit("2222222222222")
        testDispatcher.scheduler.advanceUntilIdle()

        val scanned = viewModel.uiState.value.scannedItems
        assertEquals(1, scanned.size)
        assertEquals("Network Error", scanned[0].productName)
    }

    @Test
    fun `sendToPantry dispatches batch payload with itemIds and resets mode to HOME`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)
        coEvery { offRepository.getProduct(any()) } returns null
        coEvery { syncService.createPantryItem(any()) } returns PantryItem(id = "pb_id_123", name = "Test Item", barcode = "5000123456789", shelfNumber = 1, zoneIndex = 1)

        barcodeFlow.emit("5000123456789")
        testDispatcher.scheduler.advanceUntilIdle()

        val slot = slot<BatchPayload>()
        coEvery { syncService.dispatchBatch(capture(slot)) } returns Unit

        viewModel.sendToPantry()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { syncService.dispatchBatch(any()) }
        assertEquals("default-pantry", slot.captured.pantryId)
        assertEquals(1, slot.captured.safeItems.size)
        assertEquals("5000123456789", slot.captured.safeItems[0].barcode)

        val state = viewModel.uiState.value
        assertTrue(state.scannedItems.isEmpty())
        assertFalse(state.isSending)
        assertEquals(IngestionMode.HOME, state.mode)
    }

    @Test
    fun `sendToPantry resets isSending to false on exception`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)
        coEvery { offRepository.getProduct(any()) } returns null

        barcodeFlow.emit("5000123456789")
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery { syncService.dispatchBatch(any()) } throws RuntimeException("Server error")

        viewModel.sendToPantry()
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isSending)
        assertEquals(1, state.scannedItems.size)
    }

    @Test
    fun `removeScannedItem removes only the misread barcode and keeps the rest`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)
        coEvery { offRepository.getProduct(any()) } returns null

        barcodeFlow.emit("5010067349504")
        testDispatcher.scheduler.advanceUntilIdle()
        barcodeFlow.emit("5010067349511")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, viewModel.uiState.value.scannedItems.size)

        viewModel.removeScannedItem("5010067349511")

        val scanned = viewModel.uiState.value.scannedItems
        assertEquals(listOf("5010067349504"), scanned.map { it.barcode })
        assertEquals(IngestionMode.INSERT, viewModel.uiState.value.mode)
    }

    @Test
    fun `removed barcode can be scanned again without being flagged as duplicate`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)
        coEvery { offRepository.getProduct(any()) } returns null

        barcodeFlow.emit("5010067349504")
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.removeScannedItem("5010067349504")

        barcodeFlow.emit("5010067349504")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.scannedItems.size)
        verify(exactly = 0) { feedbackController.signalDuplicate() }
    }

    @Test
    fun `clearScannedItems empties the scan list without sending anything`() = runTest {
        viewModel.setMode(IngestionMode.INSERT)
        coEvery { offRepository.getProduct(any()) } returns null

        barcodeFlow.emit("5010067349504")
        testDispatcher.scheduler.advanceUntilIdle()
        barcodeFlow.emit("5010067349511")
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.clearScannedItems()

        val state = viewModel.uiState.value
        assertTrue(state.scannedItems.isEmpty())
        assertEquals(IngestionMode.INSERT, state.mode)
        coVerify(exactly = 0) { syncService.dispatchBatch(any()) }
    }

    @Test
    fun `startRealtimeSync waits for login and loads items once logged in`() = runTest {
        val loggedIn = kotlinx.coroutines.flow.MutableStateFlow(false)
        val authRepository = mockk<com.pantry.organiser.core.network.AuthRepository>(relaxed = true)
        every { authRepository.isLoggedIn } returns loggedIn
        coEvery { syncService.fetchPantryItems("default-pantry") } returns listOf(
            PantryItem(id = "1", name = "Sweetcorn", barcode = "100", shelfNumber = 4, zoneIndex = 2, isAssigned = true)
        )
        every { syncService.observePantryItems("default-pantry") } returns MutableSharedFlow()
        val vm = IngestionViewModel(scanner, feedbackController, syncService, offRepository, authRepository)

        vm.startRealtimeSync()
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { syncService.fetchPantryItems(any()) }

        loggedIn.value = true
        vm.startRealtimeSync()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("Sweetcorn", vm.uiState.value.items.single().name)
        vm.stopRealtimeSync()
    }

    @Test
    fun `startRealtimeSync fetches initial items and observes updates`() = runTest {
        val initialItems = listOf(
            PantryItem(id = "1", name = "Sweetcorn", barcode = "100", shelfNumber = 4, zoneIndex = 2, isAssigned = true)
        )
        val realtimeFlow = MutableSharedFlow<PantryItem>()

        coEvery { syncService.fetchPantryItems("default-pantry") } returns initialItems
        every { syncService.observePantryItems("default-pantry") } returns realtimeFlow

        viewModel.startRealtimeSync()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.items.size)
        assertEquals("Sweetcorn", viewModel.uiState.value.items[0].name)

        // Emit new realtime item
        val newItem = PantryItem(id = "2", name = "Soy Sauce", barcode = "200", shelfNumber = 3, zoneIndex = 3, isAssigned = true)
        realtimeFlow.emit(newItem)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.items.size)
        assertEquals("Soy Sauce", viewModel.uiState.value.items[0].name)
        assertEquals("Sweetcorn", viewModel.uiState.value.items[1].name)

        // Emit deleted item event (sealedCount = -1)
        val deletedItem = PantryItem(id = "1", name = "Sweetcorn", barcode = "100", shelfNumber = 4, zoneIndex = 2, isAssigned = true, sealedCount = -1)
        realtimeFlow.emit(deletedItem)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.items.size)
        assertEquals("Soy Sauce", viewModel.uiState.value.items[0].name)
    }

    @Test
    fun `receiving unassigned item update does not remove assigned item with same barcode`() = runTest {
        val initialItems = listOf(
            PantryItem(id = "assigned_1", name = "Pizza Topper", barcode = "12345", shelfNumber = 3, zoneIndex = 2, isAssigned = true)
        )
        val realtimeFlow = MutableSharedFlow<PantryItem>()

        coEvery { syncService.fetchPantryItems("default-pantry") } returns initialItems
        every { syncService.observePantryItems("default-pantry") } returns realtimeFlow

        viewModel.startRealtimeSync()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.items.size)

        // Emit an unassigned scan event with same barcode
        val unassignedItem = PantryItem(id = "unassigned_2", name = "Pizza Topper", barcode = "12345", shelfNumber = 1, zoneIndex = 1, isAssigned = false)
        realtimeFlow.emit(unassignedItem)
        testDispatcher.scheduler.advanceUntilIdle()

        // Assigned item should NOT be removed from items list!
        assertEquals(1, viewModel.uiState.value.items.size)
        assertEquals("assigned_1", viewModel.uiState.value.items[0].id)
    }

    @Test
    fun `startRealtimeSync orders items by shelf ascending, zone ascending, and name ascending`() = runTest {
        val unsortedItems = listOf(
            PantryItem(id = "1", name = "Zucchini", barcode = "100", shelfNumber = 1, zoneIndex = 1, isAssigned = true),
            PantryItem(id = "2", name = "Apples", barcode = "200", shelfNumber = 4, zoneIndex = 2, isAssigned = true),
            PantryItem(id = "3", name = "Bananas", barcode = "300", shelfNumber = 4, zoneIndex = 1, isAssigned = true),
            PantryItem(id = "4", name = "Avocado", barcode = "400", shelfNumber = 4, zoneIndex = 2, isAssigned = true)
        )
        val realtimeFlow = MutableSharedFlow<PantryItem>()

        coEvery { syncService.fetchPantryItems("default-pantry") } returns unsortedItems
        every { syncService.observePantryItems("default-pantry") } returns realtimeFlow

        viewModel.startRealtimeSync()
        testDispatcher.scheduler.advanceUntilIdle()

        val itemNames = viewModel.uiState.value.items.map { it.name }
        assertEquals(listOf("Zucchini", "Bananas", "Apples", "Avocado"), itemNames)
    }

    @Test
    fun `scanning unknown barcode in CHECK mode sets CheckedNotFoundItem with similarItem when fuzzy match exists`() = runTest {
        val existingSugar = PantryItem(
            id = "sugar1",
            name = "Sainsbury's Granulated White Sugar",
            brand = "Sainsbury's",
            shelfNumber = 2,
            zoneIndex = 2,
            barcode = "5012345678901",
            isAssigned = true
        )
        coEvery { syncService.fetchPantryItems(any()) } returns listOf(existingSugar)

        val aldiProduct = OffProduct(
            productName = "Aldi Granulated Sugar 1kg",
            brands = "Aldi"
        )
        coEvery { offRepository.getProduct("4088123456789") } returns aldiProduct

        viewModel.setMode(IngestionMode.CHECK)
        barcodeFlow.emit("4088123456789")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertNull(state.scannedCheckItem)
        assertNotNull(state.checkedNotFound)
        assertEquals("4088123456789", state.checkedNotFound?.barcode)
        assertTrue(state.checkedNotFound?.similarItems?.isNotEmpty() == true)
        assertEquals("sugar1", state.checkedNotFound?.similarItems?.first()?.id)
        // Verify inventory list is filtered to show only matching item
        assertEquals(1, state.items.size)
        assertEquals("sugar1", state.items.first().id)
    }
}
