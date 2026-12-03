package com.pantry.organiser.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pantry.organiser.core.model.FillLevel
import com.pantry.organiser.core.model.FuzzyMatchEngine
import com.pantry.organiser.core.model.PantryConstants
import com.pantry.organiser.core.model.PantryItem
import com.pantry.organiser.core.model.PastItem
import com.pantry.organiser.core.model.TrackingType
import com.pantry.organiser.core.model.toPantryItem
import com.pantry.organiser.dashboard.data.OpenFoodFactsProber
import com.pantry.organiser.dashboard.data.PantryRepository
import com.pantry.organiser.dashboard.data.SyncQueueItem
import com.pantry.organiser.dashboard.data.SyncQueueRepository
import com.pantry.organiser.dashboard.ui.OverlayContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

data class DashboardUiState(
    val pendingItems: List<SyncQueueItem> = emptyList(),
    val pantryItems: List<PantryItem> = emptyList(),
    val pastItems: List<PastItem> = emptyList(),
    val activeOverlay: OverlayContext? = null,
    val pantryId: String = "default-pantry",
    val isSaving: Boolean = false,
    val isProbing: Boolean = false,
    val probeMessage: String? = null
)

@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val syncQueueRepository: SyncQueueRepository,
    private val pantryRepository: PantryRepository,
    private val openFoodFactsProber: OpenFoodFactsProber,
    private val authRepository: com.pantry.organiser.core.network.AuthRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(DashboardUiState())
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()
    
    val isLoggedIn = authRepository.isLoggedIn

    fun login(email: String, pass: String): Result<Unit> {
        return kotlinx.coroutines.runBlocking { 
             authRepository.login(email, pass)
        }
    }
    
    fun logout() {
        authRepository.logout()
    }

    fun onAppEntered() {
        authRepository.onAppEntered()
    }

    fun onAppLeft() {
        authRepository.onAppLeft()
    }

    init {
        viewModelScope.launch {
            combine(
                syncQueueRepository.getPendingItems(),
                pantryRepository.allItems,
                pantryRepository.pastItems
            ) { pending, items, past ->
                val sortedItems = items.sortedWith(
                    compareBy<PantryItem> { it.shelfNumber }
                        .thenBy { it.zoneIndex }
                        .thenBy { it.name }
                )
                _uiState.update {
                    it.copy(
                        pendingItems = pending,
                        pantryItems = sortedItems,
                        pastItems = past
                    )
                }

                if (pending.isEmpty() && _uiState.value.activeOverlay is OverlayContext.SyncQueueEnrichment) {
                    _uiState.update { it.copy(activeOverlay = null) }
                }
            }.collect()
        }

        // The server can only be read once logged in, so sync after every login.
        viewModelScope.launch {
            isLoggedIn.collect { loggedIn ->
                if (loggedIn) pantryRepository.reconcileWithServer()
            }
        }
    }

    fun startRealtimeSync() {
        val pantryId = "default-pantry"
        syncQueueRepository.startObserving(pantryId)
        pantryRepository.startObservingRealtime()
    }

    fun stopRealtimeSync() {
        syncQueueRepository.stopObserving()
        pantryRepository.stopObservingRealtime()
    }

    /**
     * Process 1-Tap Intake:
     * - For items already in the pantry or previously bought (past items), automatically assign to their former
     *   location (shelf & zone) without showing the enrichment popup dialog.
     * - For brand new unassigned items, open the Enrichment overlay dialog to pick location.
     */
    fun processItem(item: SyncQueueItem) {
        viewModelScope.launch {
            val allItems = pantryRepository.allItems.firstOrNull() ?: emptyList()
            val assignedMatch = if (item.barcode.isNotBlank()) {
                allItems.find { it.barcode == item.barcode && it.isAssigned }
                    ?: pantryRepository.getItemByBarcode(item.barcode)?.takeIf { it.isAssigned }
            } else null

            val activeExistingItem = assignedMatch
                ?: (if (item.itemId.isNotBlank()) allItems.find { it.id == item.itemId && it.isAssigned } else null)

            if (activeExistingItem != null) {
                // Known existing item: 1-Tap auto restock directly to its current location!
                saveEnrichedItem(
                    syncItem = item,
                    existingItem = activeExistingItem,
                    shelf = activeExistingItem.shelfNumber,
                    zone = activeExistingItem.zoneIndex,
                    quantityToAdd = 1,
                    fillLevel = FillLevel.FULL,
                    isPastItem = false
                )
            } else {
                val pastItem = if (item.barcode.isNotBlank()) {
                    pantryRepository.getPastItemByBarcode(item.barcode)
                } else null

                if (pastItem != null) {
                    // Previously bought item: 1-Tap auto assign directly to its former location!
                    val pastAsPantry = pastItem.toPantryItem().copy(isAssigned = false, activeFill = FillLevel.FULL)
                    saveEnrichedItem(
                        syncItem = item,
                        existingItem = pastAsPantry,
                        shelf = pastItem.shelfNumber,
                        zone = pastItem.zoneIndex,
                        quantityToAdd = 1,
                        fillLevel = FillLevel.FULL,
                        isPastItem = true
                    )
                } else {
                    val (similarItems, isPastSimilar, suggestedShelf) = resolveFuzzyMatches(item, allItems)
                    // New item: Open Enrichment Overlay so user can select location
                    _uiState.update {
                        it.copy(
                            activeOverlay = OverlayContext.SyncQueueEnrichment(
                                syncItem = item,
                                existingItem = null,
                                isPastItem = false,
                                suggestedShelf = suggestedShelf,
                                similarExistingItems = similarItems,
                                isPastSimilar = isPastSimilar
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * Explicitly open the Enrichment Modal (e.g. if user taps card body to change location manually).
     */
    fun openEnrichmentModal(item: SyncQueueItem) {
        viewModelScope.launch {
            val allItems = pantryRepository.allItems.firstOrNull() ?: emptyList()
            val assignedMatch = if (item.barcode.isNotBlank()) {
                allItems.find { it.barcode == item.barcode && it.isAssigned }
                    ?: pantryRepository.getItemByBarcode(item.barcode)?.takeIf { it.isAssigned }
            } else null

            val activeExistingItem = assignedMatch
                ?: (if (item.itemId.isNotBlank()) allItems.find { it.id == item.itemId && it.isAssigned } else null)

            if (activeExistingItem != null) {
                _uiState.update {
                    it.copy(
                        activeOverlay = OverlayContext.SyncQueueEnrichment(
                            syncItem = item,
                            existingItem = activeExistingItem,
                            isPastItem = false
                        )
                    )
                }
            } else {
                val pastItem = if (item.barcode.isNotBlank()) {
                    pantryRepository.getPastItemByBarcode(item.barcode)
                } else null

                if (pastItem != null) {
                    val pastAsPantry = pastItem.toPantryItem().copy(isAssigned = false, activeFill = FillLevel.FULL)
                    val suggestedRow = PantryConstants.shelfToRow(pastItem.shelfNumber)
                    val suggestedCol = pastItem.zoneIndex - 1
                    _uiState.update {
                        it.copy(
                            activeOverlay = OverlayContext.SyncQueueEnrichment(
                                syncItem = item,
                                existingItem = pastAsPantry,
                                isPastItem = true,
                                suggestedShelf = suggestedRow to suggestedCol
                            )
                        )
                    }
                } else {
                    val (similarItems, isPastSimilar, suggestedShelf) = resolveFuzzyMatches(item, allItems)
                    _uiState.update {
                        it.copy(
                            activeOverlay = OverlayContext.SyncQueueEnrichment(
                                syncItem = item,
                                existingItem = null,
                                isPastItem = false,
                                suggestedShelf = suggestedShelf,
                                similarExistingItems = similarItems,
                                isPastSimilar = isPastSimilar
                            )
                        )
                    }
                }
            }
        }
    }

    private suspend fun resolveFuzzyMatches(item: SyncQueueItem, allActiveItems: List<PantryItem>): Triple<List<PantryItem>, Boolean, Pair<Int, Int>?> {
        val activeMatches = FuzzyMatchEngine.findAllMatches(
            scannedProductName = item.productName ?: "",
            scannedBrand = item.brand,
            scannedBarcode = item.barcode,
            pantryItems = allActiveItems.filter { it.isAssigned }
        )

        if (activeMatches.isNotEmpty()) {
            return Triple(activeMatches.map { it.matchedItem }, false, null)
        }

        val pastItems = pantryRepository.pastItems.firstOrNull() ?: emptyList()
        val pastMatches = FuzzyMatchEngine.findAllMatches(
            scannedProductName = item.productName ?: "",
            scannedBrand = item.brand,
            scannedBarcode = item.barcode,
            pantryItems = pastItems.map { it.toPantryItem() }
        )

        if (pastMatches.isNotEmpty()) {
            val topMatch = pastMatches.first().matchedItem
            val row = PantryConstants.shelfToRow(topMatch.shelfNumber)
            val col = (topMatch.zoneIndex - 1).coerceIn(0, 2)
            return Triple(pastMatches.map { it.matchedItem }, true, row to col)
        }

        return Triple(emptyList(), false, null)
    }

    fun selectItem(item: PantryItem) {
        _uiState.update { it.copy(activeOverlay = OverlayContext.ItemDetail(item)) }
    }

    fun saveEnrichedItem(
        syncItem: SyncQueueItem,
        existingItem: PantryItem?,
        shelf: Int,
        zone: Int,
        quantityToAdd: Int,
        fillLevel: FillLevel,
        isPastItem: Boolean = false
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }

            val inferredUnits = PantryConstants.inferUnitsPerPack(syncItem.productName, syncItem.quantity)
            val determinedType = PantryItem.determineTrackingType(
                name = syncItem.productName ?: "Unknown Product",
                quantity = syncItem.quantity,
                unitsPerPack = inferredUnits
            )

            // An item already on a shelf is only restocked in place when the chosen location matches.
            // Choosing a different shelf/zone creates an additional placement of the same product there
            // (or restocks the placement already at that location) instead of moving the existing one.
            val isShelvedExisting = existingItem != null && existingItem.isAssigned && !isPastItem
            val restockTarget: PantryItem? = when {
                !isShelvedExisting -> null
                existingItem!!.shelfNumber == shelf && existingItem.zoneIndex == zone -> existingItem
                else -> {
                    val allItems = pantryRepository.allItems.firstOrNull() ?: emptyList()
                    val barcode = syncItem.barcode.ifBlank { existingItem.barcode.orEmpty() }
                    allItems.find {
                        it.isAssigned && it.id != existingItem.id &&
                            it.shelfNumber == shelf && it.zoneIndex == zone &&
                            (if (barcode.isNotBlank()) it.barcode == barcode else it.name == existingItem.name)
                    }
                }
            }
            val isNewPlacement = isShelvedExisting && restockTarget == null

            val itemToSave = if (restockTarget != null) {
                val existingItem = restockTarget
                val updatedType = if (determinedType == TrackingType.DISCRETE_COUNT && inferredUnits > 1) TrackingType.DISCRETE_COUNT else existingItem.trackingType
                val updatedUnits = if (inferredUnits > 1) inferredUnits else existingItem.unitsPerPack

                val isGenericName = existingItem.name.isBlank() ||
                                    existingItem.name == "Unnamed Item" ||
                                    existingItem.name == "Unknown Product" ||
                                    existingItem.name == "Network Error" ||
                                    existingItem.name == "Enriching..."

                val effectiveName = if (isGenericName && !syncItem.productName.isNullOrBlank()) {
                    syncItem.productName
                } else existingItem.name.ifBlank { syncItem.productName ?: "Unknown Product" }

                val effectiveBrand = existingItem.brand?.takeIf { it.isNotBlank() } ?: syncItem.brand
                val effectiveImageUrl = existingItem.imageUrl?.takeIf { it.isNotBlank() } ?: syncItem.imageUrl
                val effectiveApiImageUrl = existingItem.apiImageUrl?.takeIf { it.isNotBlank() } ?: syncItem.imageUrl
                val effectiveQuantity = existingItem.packageQuantity?.takeIf { it.isNotBlank() } ?: syncItem.quantity

                if (updatedType == TrackingType.DISCRETE_COUNT) {
                    val addAmount = quantityToAdd
                    val newActive = if (existingItem.activeCount == 0) updatedUnits else existingItem.activeCount
                    existingItem.copy(
                        name = effectiveName,
                        brand = effectiveBrand,
                        imageUrl = effectiveImageUrl,
                        apiImageUrl = effectiveApiImageUrl,
                        packageQuantity = effectiveQuantity,
                        shelfNumber = shelf,
                        zoneIndex = zone,
                        trackingType = updatedType,
                        unitsPerPack = updatedUnits,
                        activeCount = newActive,
                        isAssigned = true, // Assigned!
                        sealedCount = existingItem.sealedCount + addAmount,
                        updatedAt = System.currentTimeMillis()
                    )
                } else {
                    existingItem.copy(
                        name = effectiveName,
                        brand = effectiveBrand,
                        imageUrl = effectiveImageUrl,
                        apiImageUrl = effectiveApiImageUrl,
                        packageQuantity = effectiveQuantity,
                        shelfNumber = shelf,
                        zoneIndex = zone,
                        trackingType = updatedType,
                        activeFill = if (existingItem.activeFill == FillLevel.EMPTY) fillLevel else existingItem.activeFill,
                        isAssigned = true, // Assigned!
                        sealedCount = existingItem.sealedCount + (if (existingItem.activeFill == FillLevel.EMPTY) maxOf(0, quantityToAdd - 1) else quantityToAdd),
                        updatedAt = System.currentTimeMillis()
                    )
                }
            } else {
                // A new placement keeps the product's existing tracking settings so both locations count alike.
                val placementType = if (isNewPlacement) existingItem!!.trackingType else determinedType
                val placementUnits = if (isNewPlacement) existingItem!!.unitsPerPack else inferredUnits

                val initialSealed = if (placementType == TrackingType.DISCRETE_COUNT) {
                    if (placementUnits > 1) maxOf(0, quantityToAdd - 1) else quantityToAdd
                } else {
                    maxOf(0, quantityToAdd - 1)
                }

                val targetId = if (isPastItem) {
                    "local_" + UUID.randomUUID().toString()
                } else if (isNewPlacement) {
                    // Never reuse the existing placement's id, or the save would move it.
                    syncItem.itemId.takeIf { it.isNotBlank() && !it.startsWith("local_") && it != existingItem!!.id }
                        ?: ("local_" + UUID.randomUUID().toString())
                } else {
                    existingItem?.id?.takeIf { it.isNotBlank() && !it.startsWith("local_") && !it.startsWith("past_") }
                        ?: syncItem.itemId.takeIf { it.isNotBlank() && !it.startsWith("local_") }
                        ?: ("local_" + UUID.randomUUID().toString())
                }

                val effectiveName = existingItem?.name?.takeIf {
                    it.isNotBlank() && it != "Unknown Product" && it != "Unnamed Item" && it != "Network Error" && it != "Enriching..."
                } ?: syncItem.productName ?: "Unknown Product"

                val effectiveBrand = existingItem?.brand?.takeIf { it.isNotBlank() } ?: syncItem.brand
                val effectiveImageUrl = existingItem?.imageUrl?.takeIf { it.isNotBlank() } ?: syncItem.imageUrl
                val effectiveApiImageUrl = existingItem?.apiImageUrl?.takeIf { it.isNotBlank() } ?: syncItem.imageUrl
                val effectiveLocalImageUrl = existingItem?.localImageUrl
                val effectiveLocalImageUri = existingItem?.localImageUri
                val effectiveQuantity = existingItem?.packageQuantity?.takeIf { it.isNotBlank() } ?: syncItem.quantity

                PantryItem(
                    id = targetId,
                    name = effectiveName,
                    barcode = syncItem.barcode.ifBlank { existingItem?.barcode },
                    brand = effectiveBrand,
                    packageQuantity = effectiveQuantity,
                    imageUrl = effectiveImageUrl,
                    apiImageUrl = effectiveApiImageUrl,
                    localImageUrl = effectiveLocalImageUrl,
                    localImageUri = effectiveLocalImageUri,
                    shelfNumber = shelf,
                    zoneIndex = zone,
                    trackingType = placementType,
                    sealedCount = initialSealed,
                    unitsPerPack = placementUnits,
                    activeCount = placementUnits,
                    activeFill = if (isPastItem) FillLevel.FULL else fillLevel,
                    isAssigned = true, // Assigned!
                    createdAt = if (isNewPlacement) System.currentTimeMillis() else existingItem?.createdAt ?: System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
            }

            if (isNewPlacement || existingItem == null || isPastItem) {
                pantryRepository.addItem(itemToSave)
            } else {
                pantryRepository.updateItem(itemToSave)
            }

            // The product is back in the pantry, so clear ALL of its past records (one per former placement),
            // not just the one at the location it was added to. Otherwise the others stay on the list forever.
            val savedBarcode = itemToSave.barcode?.takeIf { it.isNotBlank() }
            if (savedBarcode != null) {
                pantryRepository.removeAllPastItemsForBarcode(savedBarcode)
            } else if (isPastItem && existingItem != null) {
                // No barcode to match on: clear the specific past record it was re-added from.
                pantryRepository.removePastItem(existingItem.id)
            }

            // Remove the unassigned placeholder the scan created, unless it became the saved item.
            if (existingItem != null && syncItem.itemId.isNotBlank() &&
                syncItem.itemId != itemToSave.id && syncItem.itemId != existingItem.id
            ) {
                pantryRepository.deleteItem(PantryItem(id = syncItem.itemId, name = "", shelfNumber = 1, zoneIndex = 1))
            }

            syncQueueRepository.markAsProcessed(syncItem.id)

            _uiState.update { it.copy(isSaving = false, activeOverlay = null) }
        }
    }

    private fun updateOverlayIfShowing(updatedItem: PantryItem?) {
        _uiState.update { state ->
            val current = state.activeOverlay
            if (current is OverlayContext.ItemDetail) {
                if (updatedItem == null || current.item.id == updatedItem.id) {
                    state.copy(activeOverlay = updatedItem?.let { OverlayContext.ItemDetail(it) })
                } else {
                    state
                }
            } else {
                state
            }
        }
    }

    fun consumeItem(item: PantryItem, amount: Int = 1) {
        viewModelScope.launch {
            val freshItem = _uiState.value.pantryItems.find { it.id == item.id } ?: item
            if (freshItem.unitsPerPack > 1) {
                val totalUnits = (freshItem.sealedCount * freshItem.unitsPerPack) + freshItem.activeCount
                val remainingUnits = totalUnits - amount
                if (remainingUnits <= 0) {
                    pantryRepository.moveToPastItems(freshItem)
                    updateOverlayIfShowing(null)
                } else {
                    val newActiveCount = if (remainingUnits % freshItem.unitsPerPack != 0) remainingUnits % freshItem.unitsPerPack else freshItem.unitsPerPack
                    val newSealedCount = (remainingUnits - newActiveCount) / freshItem.unitsPerPack
                    val updated = freshItem.copy(
                        sealedCount = newSealedCount,
                        activeCount = newActiveCount,
                        updatedAt = System.currentTimeMillis()
                    )
                    pantryRepository.updateItem(updated)
                    updateOverlayIfShowing(updated)
                }
            } else if (freshItem.trackingType == TrackingType.BULK_LEVEL) {
                if (freshItem.activeFill == FillLevel.EMPTY) {
                    if (freshItem.sealedCount > 0) {
                        val updated = freshItem.copy(
                            sealedCount = freshItem.sealedCount - 1,
                            activeFill = FillLevel.FULL,
                            updatedAt = System.currentTimeMillis()
                        )
                        pantryRepository.updateItem(updated)
                        updateOverlayIfShowing(updated)
                    } else {
                        pantryRepository.moveToPastItems(freshItem)
                        updateOverlayIfShowing(null)
                    }
                } else {
                    val prevFill = freshItem.activeFill.prev()
                    if (prevFill == FillLevel.EMPTY) {
                        if (freshItem.sealedCount > 0) {
                            val updated = freshItem.copy(
                                sealedCount = freshItem.sealedCount - 1,
                                activeFill = FillLevel.FULL,
                                updatedAt = System.currentTimeMillis()
                            )
                            pantryRepository.updateItem(updated)
                            updateOverlayIfShowing(updated)
                        } else {
                            pantryRepository.moveToPastItems(freshItem)
                            updateOverlayIfShowing(null)
                        }
                    } else {
                        val updated = freshItem.copy(
                            activeFill = prevFill,
                            updatedAt = System.currentTimeMillis()
                        )
                        pantryRepository.updateItem(updated)
                        updateOverlayIfShowing(updated)
                    }
                }
            } else if (freshItem.trackingType == TrackingType.DISCRETE_COUNT) {
                val newCount = freshItem.sealedCount - amount
                if (newCount <= 0) {
                    pantryRepository.moveToPastItems(freshItem)
                    updateOverlayIfShowing(null)
                } else {
                    val updated = freshItem.copy(sealedCount = newCount, updatedAt = System.currentTimeMillis())
                    pantryRepository.updateItem(updated)
                    updateOverlayIfShowing(updated)
                }
            }
        }
    }

    fun restockItem(item: PantryItem) {
        viewModelScope.launch {
            val freshItem = _uiState.value.pantryItems.find { it.id == item.id } ?: item
            val updated = if (freshItem.unitsPerPack > 1) {
                if (freshItem.activeCount == 0) {
                    freshItem.copy(activeCount = freshItem.unitsPerPack, updatedAt = System.currentTimeMillis())
                } else {
                    freshItem.copy(sealedCount = freshItem.sealedCount + 1, updatedAt = System.currentTimeMillis())
                }
            } else if (freshItem.trackingType == TrackingType.BULK_LEVEL) {
                if (freshItem.activeFill == FillLevel.EMPTY) {
                    freshItem.copy(activeFill = FillLevel.FULL, updatedAt = System.currentTimeMillis())
                } else {
                    freshItem.copy(sealedCount = freshItem.sealedCount + 1, updatedAt = System.currentTimeMillis())
                }
            } else {
                freshItem.copy(sealedCount = freshItem.sealedCount + 1, updatedAt = System.currentTimeMillis())
            }
            pantryRepository.updateItem(updated)
            updateOverlayIfShowing(updated)
        }
    }

    fun updateFillLevel(item: PantryItem, fillLevel: FillLevel) {
        viewModelScope.launch {
            val freshItem = _uiState.value.pantryItems.find { it.id == item.id } ?: item
            if (fillLevel == FillLevel.EMPTY) {
                if (freshItem.sealedCount > 0) {
                    val updated = freshItem.copy(
                        sealedCount = freshItem.sealedCount - 1,
                        activeFill = FillLevel.FULL,
                        updatedAt = System.currentTimeMillis()
                    )
                    pantryRepository.updateItem(updated)
                    updateOverlayIfShowing(updated)
                } else {
                    pantryRepository.moveToPastItems(freshItem)
                    updateOverlayIfShowing(null)
                }
            } else {
                val updated = freshItem.copy(activeFill = fillLevel, updatedAt = System.currentTimeMillis())
                pantryRepository.updateItem(updated)
                updateOverlayIfShowing(updated)
            }
        }
    }

    fun deleteItem(item: PantryItem) {
        viewModelScope.launch {
            val freshItem = _uiState.value.pantryItems.find { it.id == item.id } ?: item
            pantryRepository.moveToPastItems(freshItem)
            _uiState.update { it.copy(activeOverlay = null) }
        }
    }

    fun editItem(item: PantryItem) {
        val freshItem = _uiState.value.pantryItems.find { it.id == item.id } ?: item
        _uiState.update { it.copy(activeOverlay = OverlayContext.ItemEdit(freshItem)) }
    }

    fun saveEditedItem(updatedItem: PantryItem) {
        viewModelScope.launch {
            android.util.Log.d("DashboardVM", "saveEditedItem: saving ${updatedItem.name} (${updatedItem.id}) with trackingType=${updatedItem.trackingType}")
            pantryRepository.updateItem(updatedItem)
            _uiState.update { it.copy(activeOverlay = null) }
        }
    }

    fun clearPendingItem(item: SyncQueueItem) {
        viewModelScope.launch {
            syncQueueRepository.clearPendingItem(item)
            _uiState.update { state ->
                state.copy(pendingItems = state.pendingItems.filter { it.id != item.id })
            }
        }
    }

    fun clearAllPendingItems() {
        viewModelScope.launch {
            syncQueueRepository.clearAllPendingItems()
            _uiState.update { it.copy(pendingItems = emptyList()) }
        }
    }

    fun dismissOverlay() {
        _uiState.update { it.copy(activeOverlay = null) }
    }

    fun probeOpenFoodFacts() {
        if (_uiState.value.isProbing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isProbing = true) }
            val updatedCount = openFoodFactsProber.probeAndSync()
            val msg = if (updatedCount > 0) {
                "Probed Open Food Facts: $updatedCount item(s) updated."
            } else {
                "Probed Open Food Facts: All items are up to date."
            }
            _uiState.update { it.copy(isProbing = false, probeMessage = msg) }
        }
    }

    fun clearProbeMessage() {
        _uiState.update { it.copy(probeMessage = null) }
    }
}
