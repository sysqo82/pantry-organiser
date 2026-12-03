package com.pantry.organiser.dashboard.data

import androidx.room.*
import com.pantry.organiser.core.model.PastItem
import kotlinx.coroutines.flow.Flow

@Dao
interface PastItemDao {
    // Ordering is shared by every past-item lookup (newest first, id as tie-break) so the intake card
    // and the location picker always resolve the same past placement for a barcode.
    @Query("SELECT * FROM past_items ORDER BY updated_at DESC, id ASC")
    fun getAllPastItems(): Flow<List<PastItem>>

    @Query("SELECT * FROM past_items ORDER BY updated_at DESC, id ASC")
    suspend fun getAllPastItemsOnce(): List<PastItem>

    @Query("SELECT * FROM past_items WHERE barcode = :barcode ORDER BY updated_at DESC, id ASC LIMIT 1")
    suspend fun getPastItemByBarcode(barcode: String): PastItem?

    @Query("SELECT * FROM past_items WHERE barcode = :barcode AND shelf_number = :shelfNumber AND zone_index = :zoneIndex")
    suspend fun getPastItemsByBarcodeAtLocation(barcode: String, shelfNumber: Int, zoneIndex: Int): List<PastItem>
    @Query("SELECT * FROM past_items WHERE id = :id LIMIT 1")
    suspend fun getPastItemById(id: String): PastItem?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPastItem(item: PastItem)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPastItems(items: List<PastItem>)

    @Delete
    suspend fun deletePastItem(item: PastItem)

    @Query("DELETE FROM past_items WHERE id = :id OR (:id = '' AND barcode = :barcode)")
    suspend fun deleteByIdOrBarcode(id: String, barcode: String? = null)

    @Query("DELETE FROM past_items WHERE barcode = :barcode")
    suspend fun deletePastItemsByBarcode(barcode: String)

    @Query("DELETE FROM past_items WHERE barcode = :barcode AND shelf_number = :shelfNumber AND zone_index = :zoneIndex")
    suspend fun deletePastItemsByBarcodeAtLocation(barcode: String, shelfNumber: Int, zoneIndex: Int)
}
