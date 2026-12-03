package com.pantry.organiser.dashboard.data

import com.pantry.organiser.core.model.PantryItem
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface PantryDao {
    @Query("SELECT * FROM pantry_items ORDER BY shelf_number DESC, zone_index ASC, name ASC")
    fun getAllItems(): Flow<List<PantryItem>>

    @Query("SELECT * FROM pantry_items ORDER BY shelf_number DESC, zone_index ASC, name ASC")
    suspend fun getAllItemsOnce(): List<PantryItem>

    @Query("SELECT * FROM pantry_items WHERE barcode = :barcode LIMIT 1")
    suspend fun getItemByBarcode(barcode: String): PantryItem?

    @Query("SELECT * FROM pantry_items WHERE id = :id LIMIT 1")
    suspend fun getItemById(id: String): PantryItem?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItem(item: PantryItem)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItems(items: List<PantryItem>)

    @Update
    suspend fun updateItem(item: PantryItem)

    @Delete
    suspend fun deleteItem(item: PantryItem)

    /**
     * Removes unsynced local copies of a product at one location only, so other placements of the
     * same product on different shelves/zones are left alone.
     */
    @Query("DELETE FROM pantry_items WHERE id LIKE 'local_%' AND barcode = :barcode AND shelf_number = :shelfNumber AND zone_index = :zoneIndex")
    suspend fun deleteLocalItemsByBarcodeAtLocation(barcode: String, shelfNumber: Int, zoneIndex: Int)

    @Query("DELETE FROM pantry_items WHERE id = :id OR (:id = '' AND barcode = :barcode)")
    suspend fun deleteByIdOrBarcode(id: String, barcode: String? = null)

    @Query("DELETE FROM pantry_items WHERE id NOT IN (:validIds) AND id NOT LIKE 'local_%'")
    suspend fun deleteItemsNotIn(validIds: List<String>)

    @Query("DELETE FROM pantry_items WHERE id NOT LIKE 'local_%'")
    suspend fun deleteAllServerItems()
}
