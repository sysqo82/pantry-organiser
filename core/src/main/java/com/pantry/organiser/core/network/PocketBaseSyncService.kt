package com.pantry.organiser.core.network

import android.util.Log
import com.pantry.organiser.core.model.BatchPayload
import com.pantry.organiser.core.model.PantryItem
import com.pantry.organiser.core.model.PastItem
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException

class PocketBaseSyncService(
    private val client: HttpClient,
    private val baseUrl: String,
    private val authRepository: AuthRepository? = null
) : SyncService {
    private val remoteLogger = RemoteLogger(client)
    
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    override suspend fun dispatchBatch(payload: BatchPayload) {
        val url = "$baseUrl/api/collections/batch_payloads/records"
        try {
            Log.d("PocketBaseSync", "Dispatching batch to: $url (Items: ${payload.safeItems.size})")
            val response = client.post(url) {
                authRepository?.getToken()?.let { token ->
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                contentType(ContentType.Application.Json)
                setBody(payload)
                timeout {
                    requestTimeoutMillis = 30000 // 30s for dispatch
                }
            }
            Log.d("PocketBaseSync", "Batch dispatched successfully. Status: ${response.status}")
            if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                authRepository?.onRequestRejected()
            }
            if (!response.status.isSuccess()) {
                val errorBody = try { response.bodyAsText() } catch (e: Exception) { "No error body" }
                Log.e("PocketBaseSync", "Server error (${response.status}): $errorBody")
                throw Exception("Server returned ${response.status}: $errorBody")
            }
        } catch (e: Exception) {
            Log.e("PocketBaseSync", "Failed to dispatch batch to $url: ${e.message}")
            throw e
        }
    }

    private suspend fun subscribeMultiplexed(clientId: String) {
        val collections = listOf("batch_payloads", "pantry_items", "past_items")
        try {
            val response = client.post("$baseUrl/api/realtime") {
                authRepository?.getToken()?.let { token ->
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                contentType(ContentType.Application.Json)
                setBody(RealtimeSubscribeRequest(clientId, collections))
            }
            if (response.status.isSuccess()) {
                remoteLogger.d("PocketBaseSync", "Successfully subscribed multiplexed to $collections")
            } else {
                remoteLogger.e("PocketBaseSync", "Failed to subscribe multiplexed: ${response.status}")
            }
        } catch (e: Exception) {
            remoteLogger.e("PocketBaseSync", "Exception during multiplexed subscription: ${e.message}")
        }
    }

    override suspend fun fetchBatches(pantryId: String): List<BatchPayload> {
        val url = "$baseUrl/api/collections/batch_payloads/records"
        return try {
            var response = client.get(url) {
                authRepository?.getToken()?.let { token ->
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                parameter("filter", "pantryId=\"$pantryId\"")
                parameter("sort", "-created")
                parameter("perPage", 50)
            }
            if (!response.status.isSuccess()) {
                Log.w("PocketBaseSync", "Fetch batches with filter failed (${response.status}), retrying without filter parameter...")
                response = client.get(url) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                    parameter("sort", "-created")
                    parameter("perPage", 50)
                }
            }
            if (!response.status.isSuccess()) {
                Log.w("PocketBaseSync", "Fetch batches with parameters failed (${response.status}), retrying plain GET...")
                response = client.get(url) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                }
            }
            if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                authRepository?.onRequestRejected()
            }
            if (!response.status.isSuccess()) {
                val errorBody = try { response.bodyAsText() } catch (_: Exception) { "" }
                Log.e("PocketBaseSync", "Failed to fetch batches (${response.status}): $errorBody")
                return emptyList()
            }
            val pbList: PocketBaseListResponse<BatchPayload> = response.body()
            pbList.items.filter { it.pantryId == pantryId || it.pantryId.isBlank() || pantryId == "default-pantry" }
        } catch (e: Exception) {
            Log.e("PocketBaseSync", "Failed to fetch batches: ${e.message}", e)
            emptyList()
        }
    }

    override fun observeBatches(pantryId: String): Flow<BatchPayload> = flow {
        var retryDelay = 5000L
        val maxDelay = 60000L

        while (currentCoroutineContext().isActive) {
            try {
                val url = "$baseUrl/api/realtime"
                remoteLogger.d("PocketBaseSync", "Connecting to realtime: $url for $pantryId")
                client.prepareGet(url) {
                    timeout {
                        requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                        connectTimeoutMillis = 15000
                        socketTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                    }
                }.execute { response ->
                    if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                        authRepository?.onRequestRejected()
                    }
                    if (!response.status.isSuccess()) {
                        val errorBody = try { response.bodyAsText() } catch (_: Exception) { "" }
                        remoteLogger.e("PocketBaseSync", "Realtime stream error for $pantryId. Status: ${response.status}, Body: $errorBody")
                        throw Exception("HTTP ${response.status}: $errorBody")
                    }
                    retryDelay = 5000L
                    remoteLogger.i("PocketBaseSync", "Realtime stream opened for $pantryId. Status: ${response.status}")
                    val channel = response.bodyAsChannel()
                    while (!channel.isClosedForRead && currentCoroutineContext().isActive) {
                        val line = try {
                            channel.readUTF8Line()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            if (isStreamReset(e)) {
                                remoteLogger.i("PocketBaseSync", "Realtime stream reset by server or proxy for $pantryId; reconnecting...")
                            } else {
                                remoteLogger.w("PocketBaseSync", "Error reading line from realtime for $pantryId: ${e.message}", e)
                            }
                            null
                        } ?: break

                        if (line.startsWith("data:")) {
                            val data = line.removePrefix("data:").trim()
                            if (data.isNotEmpty()) {
                                try {
                                    val element = json.parseToJsonElement(data)
                                    if (element is JsonObject && element.containsKey("clientId")) {
                                        val clientId = element["clientId"]?.jsonPrimitive?.content
                                        if (clientId != null) {
                                            remoteLogger.d("PocketBaseSync", "Realtime client connection established", mapOf("client_id" to clientId))
                                            coroutineScope {
                                                launch { subscribeMultiplexed(clientId) }
                                            }
                                        }
                                    } else {
                                        val event = json.decodeFromJsonElement<RealtimeEvent>(element)
                                        if (!event.isFrom("batch_payloads")) continue
                                        if (event.action == "create" || event.action == "update") {
                                            remoteLogger.d("PocketBaseSync", "RAW BATCH PAYLOAD JSON: ${event.record}")
                                            val payload = json.decodeFromJsonElement<BatchPayload>(event.record)
                                            if (payload.pantryId == pantryId) {
                                                remoteLogger.d("PocketBaseSync", "Parsed payload: safeItemIds=${payload.safeItemIds.size}, safeItems=${payload.safeItems.size}")
                                                emit(payload)
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    remoteLogger.w("PocketBaseSync", "Failed to parse realtime data from $pantryId: $data. Error: ${e.message}", e)
                                }
                            }
                        }
                    }
                }
                remoteLogger.i("PocketBaseSync", "Realtime stream closed for $pantryId. Reconnecting in ${retryDelay / 1000}s...")
                delay(retryDelay)
            } catch (e: Exception) {
                if (e is CancellationException || !currentCoroutineContext().isActive) throw e
                val isStreamReset = isStreamReset(e)
                val isNetworkDown = e is UnknownHostException ||
                                    e is ConnectException ||
                                    e is SocketException ||
                                    e.cause is UnknownHostException
                if (isNetworkDown || isStreamReset) {
                    remoteLogger.i("PocketBaseSync", "Realtime stream reset or host unreachable (${e.message}). Retrying in ${retryDelay / 1000}s...")
                } else {
                    remoteLogger.e("PocketBaseSync", "Connection error for $pantryId: ${e.message}. Retrying in ${retryDelay / 1000}s...", e)
                }
                if (!currentCoroutineContext().isActive) break
                delay(retryDelay)
                retryDelay = (retryDelay * 2).coerceAtMost(maxDelay)
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive) throw t
                remoteLogger.e("PocketBaseSync", "Unexpected fatal error in realtime observer for $pantryId", t)
                if (!currentCoroutineContext().isActive) break
                delay(10000)
            }
        }
    }

    override suspend fun fetchPantryItems(pantryId: String): List<PantryItem> {
        val url = "$baseUrl/api/collections/pantry_items/records"
        return try {
            val response = client.get(url) {
                authRepository?.getToken()?.let { token ->
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                parameter("perPage", 500)
            }
            if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                authRepository?.onRequestRejected()
            }
            if (!response.status.isSuccess()) {
                val errorBody = try { response.bodyAsText() } catch (_: Exception) { "" }
                Log.e("PocketBaseSync", "Failed to fetch pantry_items (${response.status}): $errorBody")
                throw Exception("HTTP ${response.status}: $errorBody")
            }
            val pbList: PocketBaseListResponse<PocketBasePantryItem> = response.body()
            pbList.items.map { it.toLocal() }
        } catch (e: Exception) {
            Log.e("PocketBaseSync", "Failed to fetch pantry_items: ${e.message}", e)
            throw e
        }
    }

    override suspend fun fetchPantryItemById(itemId: String): PantryItem? {
        val url = "$baseUrl/api/collections/pantry_items/records/$itemId"
        return try {
            val response = client.get(url) {
                authRepository?.getToken()?.let { token ->
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            }
            if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                authRepository?.onRequestRejected()
            }
            if (response.status.isSuccess()) {
                val pbItem: PocketBasePantryItem = response.body()
                pbItem.toLocal()
            } else {
                null
            }
        } catch (e: Exception) {
            remoteLogger.e("PocketBaseSync", "Failed to fetch pantry item by ID ($itemId): ${e.message}", e)
            null
        }
    }

    private val writeMutex = Mutex()

    override suspend fun createPantryItem(item: PantryItem): PantryItem? = writeMutex.withLock {
        createPantryItemInternal(item)
    }

    private suspend fun createPantryItemInternal(item: PantryItem): PantryItem? {
        val url = "$baseUrl/api/collections/pantry_items/records"
        val pbItem = item.toPocketBase()
        val jsonBody = json.encodeToString(PocketBasePantryItem.serializer(), pbItem)
        var lastException: Exception? = null

        for (attempt in 1..3) {
            try {
                Log.d("PocketBaseSync", "Creating pantry_item (Attempt $attempt/3) with body: $jsonBody")
                val httpResponse = client.post(url) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                    contentType(ContentType.Application.Json)
                    setBody(jsonBody)
                }
                val responseText = httpResponse.bodyAsText()
                Log.d("PocketBaseSync", "Create response status ${httpResponse.status}: $responseText")

                if (httpResponse.status.isSuccess()) {
                    val response: PocketBasePantryItem = json.decodeFromString(responseText)
                    val createdLocal = response.toLocal()
                    delay(250) // 250ms spacing between writes to prevent PocketBase SQLite write lock collisions
                    return createdLocal
                } else {
                    if (httpResponse.status == HttpStatusCode.Unauthorized || httpResponse.status == HttpStatusCode.Forbidden) {
                        authRepository?.onRequestRejected()
                    }
                    Log.e("PocketBaseSync", "Create attempt $attempt failed (${httpResponse.status}): $responseText")
                }
            } catch (e: Exception) {
                lastException = e
                val errorBody = if (e is ResponseException) {
                    try { e.response.bodyAsText() } catch (_: Exception) { "" }
                } else e.message ?: ""
                Log.e("PocketBaseSync", "Attempt $attempt exception for create ${item.name}: $errorBody", e)
                if (attempt < 3) {
                    delay(300L * attempt) // 300ms, 600ms backoff
                }
            }
        }
        Log.e("PocketBaseSync", "Failed all 3 attempts to create pantry_item: ${item.name}", lastException)
        return null
    }

    override suspend fun updatePantryItem(item: PantryItem): PantryItem? = writeMutex.withLock {
        if (item.id.isEmpty() || item.id.startsWith("local_")) {
            return@withLock createPantryItemInternal(item)
        }
        val url = "$baseUrl/api/collections/pantry_items/records/${item.id}"
        val pbItem = item.toPocketBase()
        val jsonBody = json.encodeToString(PocketBasePantryItem.serializer(), pbItem)
        var lastException: Exception? = null

        for (attempt in 1..3) {
            try {
                Log.d("PocketBaseSync", "Updating pantry_item ${item.id} (Attempt $attempt/3) with body: $jsonBody")
                val httpResponse = client.patch(url) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                    contentType(ContentType.Application.Json)
                    setBody(jsonBody)
                }
                val responseText = httpResponse.bodyAsText()
                if (httpResponse.status.isSuccess()) {
                    Log.d("PocketBaseSync", "Successfully updated pantry_item ${item.id} on server. Response: $responseText")
                    val response: PocketBasePantryItem = json.decodeFromString(responseText)
                    val updatedLocal = response.toLocal()
                    delay(250) // 250ms spacing between writes
                    return updatedLocal
                } else {
                    if (httpResponse.status == HttpStatusCode.Unauthorized || httpResponse.status == HttpStatusCode.Forbidden) {
                        authRepository?.onRequestRejected()
                    }
                    Log.e("PocketBaseSync", "Update attempt $attempt failed (${httpResponse.status}): $responseText")
                }
            } catch (e: Exception) {
                lastException = e
                val errorBody = if (e is ResponseException) {
                    try { e.response.bodyAsText() } catch (_: Exception) { "" }
                } else e.message ?: ""
                Log.e("PocketBaseSync", "Attempt $attempt exception for update ${item.id}: $errorBody", e)
                if (attempt < 3) {
                    delay(300L * attempt)
                }
            }
        }
        Log.e("PocketBaseSync", "Failed all 3 attempts to update pantry_item ${item.id}", lastException)
        return null
    }

    override suspend fun uploadPantryItemImage(
        itemId: String,
        imageBytes: ByteArray,
        filename: String
    ): PantryItem? = writeMutex.withLock {
        if (itemId.isEmpty() || itemId.startsWith("local_")) return@withLock null
        val url = "$baseUrl/api/collections/pantry_items/records/$itemId"

        var lastException: Exception? = null

        for (attempt in 1..3) {
            try {
                Log.d("PocketBaseSync", "Uploading image for pantry_item $itemId (Attempt $attempt/3)")
                val httpResponse = client.submitFormWithBinaryData(
                    url = url,
                    formData = formData {
                        append("image", imageBytes, Headers.build {
                            append(HttpHeaders.ContentType, "image/jpeg")
                            append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
                        })
                    }
                ) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                    method = HttpMethod.Patch
                }

                val responseText = httpResponse.bodyAsText()
                Log.d("PocketBaseSync", "Upload image response status ${httpResponse.status}: $responseText")

                if (httpResponse.status.isSuccess()) {
                    val response: PocketBasePantryItem = json.decodeFromString(responseText)
                    val updatedLocal = response.toLocal()
                    val hostedCustomUrl = if (!response.image.isNullOrBlank()) {
                        "$baseUrl/api/files/pantry_items/$itemId/${response.image}"
                    } else updatedLocal.localImageUrl

                    val finalItem = updatedLocal.copy(localImageUrl = hostedCustomUrl)

                    val patchBody = json.encodeToString(
                        PocketBasePantryItem.serializer(),
                        finalItem.toPocketBase().copy(localImageUrl = hostedCustomUrl)
                    )

                    Log.d("PocketBaseSync", "Patching local_image_url to PocketBase: $patchBody")
                    val patchResponse = client.patch(url) {
                        authRepository?.getToken()?.let { token ->
                            header(HttpHeaders.Authorization, "Bearer $token")
                        }
                        contentType(ContentType.Application.Json)
                        setBody(patchBody)
                    }
                    if (patchResponse.status.isSuccess()) {
                        val patchedResponse: PocketBasePantryItem = patchResponse.body()
                        return@withLock patchedResponse.toLocal().copy(localImageUrl = hostedCustomUrl)
                    } else if (patchResponse.status == HttpStatusCode.Unauthorized || patchResponse.status == HttpStatusCode.Forbidden) {
                        authRepository?.onRequestRejected()
                    }
                    delay(250)
                    return@withLock finalItem
                } else if (httpResponse.status == HttpStatusCode.Unauthorized || httpResponse.status == HttpStatusCode.Forbidden) {
                    authRepository?.onRequestRejected()
                }
            } catch (e: Exception) {
                lastException = e
                Log.e("PocketBaseSync", "Attempt $attempt exception for image upload $itemId: ${e.message}", e)
                if (attempt < 3) delay(300L * attempt)
            }
        }
        Log.e("PocketBaseSync", "Failed all 3 attempts to upload image for pantry_item $itemId", lastException)
        return@withLock null
    }

    override suspend fun deletePantryItem(itemId: String): Boolean = writeMutex.withLock {
        if (itemId.isEmpty() || itemId.startsWith("local_")) return true
        val url = "$baseUrl/api/collections/pantry_items/records/$itemId"
        for (attempt in 1..3) {
            try {
                val response = client.delete(url) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                }
                if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                    authRepository?.onRequestRejected()
                }
                val success = response.status.isSuccess()
                if (success) {
                    delay(250)
                    return true
                }
            } catch (e: Exception) {
                if (attempt < 3) delay(300L * attempt)
            }
        }
        return false
    }

    override suspend fun fetchPastItems(pantryId: String): List<PastItem> {
        val url = "$baseUrl/api/collections/past_items/records"
        return try {
            val response = client.get(url) {
                authRepository?.getToken()?.let { token ->
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                parameter("perPage", 500)
            }
            if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                authRepository?.onRequestRejected()
            }
            if (!response.status.isSuccess()) {
                val errorBody = try { response.bodyAsText() } catch (_: Exception) { "" }
                Log.e("PocketBaseSync", "Failed to fetch past_items (${response.status}): $errorBody")
                return emptyList()
            }
            val pbList: PocketBaseListResponse<PocketBasePantryItem> = response.body()
            pbList.items.map { it.toPastLocal() }
        } catch (e: Exception) {
            Log.e("PocketBaseSync", "Failed to fetch past_items: ${e.message}", e)
            emptyList()
        }
    }

    override suspend fun createPastItem(item: PastItem): PastItem? = writeMutex.withLock {
        val url = "$baseUrl/api/collections/past_items/records"
        val pbItem = item.toPocketBase()
        val jsonBody = json.encodeToString(PocketBasePantryItem.serializer(), pbItem)
        var lastException: Exception? = null

        for (attempt in 1..3) {
            try {
                Log.d("PocketBaseSync", "Creating past_item (Attempt $attempt/3) with body: $jsonBody")
                val httpResponse = client.post(url) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                    contentType(ContentType.Application.Json)
                    setBody(jsonBody)
                }
                val responseText = httpResponse.bodyAsText()
                if (httpResponse.status.isSuccess()) {
                    val response: PocketBasePantryItem = json.decodeFromString(responseText)
                    val createdLocal = response.toPastLocal()
                    delay(250)
                    return createdLocal
                } else if (httpResponse.status == HttpStatusCode.Unauthorized || httpResponse.status == HttpStatusCode.Forbidden) {
                    authRepository?.onRequestRejected()
                }
            } catch (e: Exception) {
                lastException = e
                if (attempt < 3) delay(300L * attempt)
            }
        }
        Log.e("PocketBaseSync", "Failed all 3 attempts to create past_item: ${item.name}", lastException)
        return null
    }

    override suspend fun deletePastItem(itemId: String): Boolean = writeMutex.withLock {
        if (itemId.isEmpty() || itemId.startsWith("local_")) return true
        val url = "$baseUrl/api/collections/past_items/records/$itemId"
        for (attempt in 1..3) {
            try {
                val response = client.delete(url) {
                    authRepository?.getToken()?.let { token ->
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                }
                if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                    authRepository?.onRequestRejected()
                }
                val success = response.status.isSuccess()
                if (success) {
                    delay(250)
                    return true
                }
            } catch (e: Exception) {
                if (attempt < 3) delay(300L * attempt)
            }
        }
        return false
    }

    override fun observePantryItems(pantryId: String): Flow<PantryItem> = flow {
        var retryDelay = 5000L
        val maxDelay = 60000L

        while (currentCoroutineContext().isActive) {
            try {
                val url = "$baseUrl/api/realtime"
                remoteLogger.d("PocketBaseSync", "Connecting to realtime pantry_items: $url")
                client.prepareGet(url) {
                    timeout {
                        requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                        connectTimeoutMillis = 15000
                        socketTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                    }
                }.execute { response ->
                    if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                        authRepository?.onRequestRejected()
                    }
                    if (!response.status.isSuccess()) {
                        val errorBody = try { response.bodyAsText() } catch (_: Exception) { "" }
                        remoteLogger.e("PocketBaseSync", "Realtime pantry_items stream error. Status: ${response.status}, Body: $errorBody")
                        throw Exception("HTTP ${response.status}: $errorBody")
                    }
                    retryDelay = 5000L
                    remoteLogger.i("PocketBaseSync", "Realtime pantry_items stream opened. Status: ${response.status}")
                    val channel = response.bodyAsChannel()
                    while (!channel.isClosedForRead && currentCoroutineContext().isActive) {
                        val line = try {
                            channel.readUTF8Line()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            if (isStreamReset(e)) {
                                remoteLogger.i("PocketBaseSync", "Realtime pantry_items stream reset by server or proxy; reconnecting...")
                            } else {
                                remoteLogger.w("PocketBaseSync", "Error reading line from realtime pantry_items: ${e.message}", e)
                            }
                            null
                        } ?: break

                        if (line.startsWith("data:")) {
                            val data = line.removePrefix("data:").trim()
                            if (data.isNotEmpty()) {
                                try {
                                    val element = json.parseToJsonElement(data)
                                    if (element is JsonObject && element.containsKey("clientId")) {
                                        val clientId = element["clientId"]?.jsonPrimitive?.content
                                        if (clientId != null) {
                                            remoteLogger.d("PocketBaseSync", "Realtime client connection established", mapOf("client_id" to clientId))
                                            coroutineScope {
                                                launch { subscribeMultiplexed(clientId) }
                                            }
                                        }
                                    } else {
                                        val event = json.decodeFromJsonElement<RealtimeEvent>(element)
                                        if (!event.isFrom("pantry_items")) continue
                                        if (event.action == "create" || event.action == "update") {
                                            val pbItem = json.decodeFromJsonElement<PocketBasePantryItem>(event.record)
                                            remoteLogger.d("PocketBaseSync", "Received realtime pantry_item update: ${pbItem.id} (action: ${event.action})")
                                            emit(pbItem.toLocal())
                                        } else if (event.action == "delete") {
                                            val pbItem = json.decodeFromJsonElement<PocketBasePantryItem>(event.record)
                                            val deletedItem = pbItem.toLocal().copy(sealedCount = -1)
                                            remoteLogger.d("PocketBaseSync", "Received realtime pantry_item delete: ${pbItem.id}")
                                            emit(deletedItem)
                                        }
                                    }
                                } catch (e: Exception) {
                                    remoteLogger.w("PocketBaseSync", "Failed to parse realtime pantry_items data: $data", e)
                                }
                            }
                        }
                    }
                }
                remoteLogger.i("PocketBaseSync", "Realtime pantry_items stream closed. Reconnecting in ${retryDelay / 1000}s...")
                delay(retryDelay)
            } catch (e: Exception) {
                if (e is CancellationException || !currentCoroutineContext().isActive) throw e
                val isStreamReset = isStreamReset(e)
                val isNetworkDown = e is UnknownHostException ||
                                    e is ConnectException ||
                                    e is SocketException ||
                                    e.cause is UnknownHostException
                if (isNetworkDown || isStreamReset) {
                    remoteLogger.i("PocketBaseSync", "Realtime pantry_items stream reset or host unreachable (${e.message}). Retrying in ${retryDelay / 1000}s...")
                } else {
                    remoteLogger.e("PocketBaseSync", "Connection or stream error in observePantryItems: ${e.message}. Retrying in ${retryDelay / 1000}s...", e)
                }
                if (!currentCoroutineContext().isActive) break
                delay(retryDelay)
                retryDelay = (retryDelay * 2).coerceAtMost(maxDelay)
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive) throw t
                remoteLogger.e("PocketBaseSync", "Fatal error in observePantryItems", t)
                if (!currentCoroutineContext().isActive) break
                delay(10000)
            }
        }
    }

    override fun observePastItems(pantryId: String): Flow<PastItem> = flow {
        var retryDelay = 5000L
        val maxDelay = 60000L

        while (currentCoroutineContext().isActive) {
            try {
                val url = "$baseUrl/api/realtime"
                remoteLogger.d("PocketBaseSync", "Connecting to realtime past_items: $url")
                client.prepareGet(url) {
                    timeout {
                        requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                        connectTimeoutMillis = 15000
                        socketTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                    }
                }.execute { response ->
                    if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                        authRepository?.onRequestRejected()
                    }
                    if (!response.status.isSuccess()) {
                        val errorBody = try { response.bodyAsText() } catch (_: Exception) { "" }
                        remoteLogger.e("PocketBaseSync", "Realtime past_items stream error. Status: ${response.status}, Body: $errorBody")
                        throw Exception("HTTP ${response.status}: $errorBody")
                    }
                    retryDelay = 5000L
                    remoteLogger.i("PocketBaseSync", "Realtime past_items stream opened. Status: ${response.status}")
                    val channel = response.bodyAsChannel()
                    while (!channel.isClosedForRead && currentCoroutineContext().isActive) {
                        val line = try {
                            channel.readUTF8Line()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            if (isStreamReset(e)) {
                                remoteLogger.i("PocketBaseSync", "Realtime past_items stream reset by server or proxy; reconnecting...")
                            } else {
                                remoteLogger.w("PocketBaseSync", "Error reading line from realtime past_items: ${e.message}", e)
                            }
                            null
                        } ?: break

                        if (line.startsWith("data:")) {
                            val data = line.removePrefix("data:").trim()
                            if (data.isNotEmpty()) {
                                try {
                                    val element = json.parseToJsonElement(data)
                                    if (element is JsonObject && element.containsKey("clientId")) {
                                        val clientId = element["clientId"]?.jsonPrimitive?.content
                                        if (clientId != null) {
                                            remoteLogger.d("PocketBaseSync", "Realtime client connection established", mapOf("client_id" to clientId))
                                            coroutineScope {
                                                launch { subscribeMultiplexed(clientId) }
                                            }
                                        }
                                    } else {
                                        val event = json.decodeFromJsonElement<RealtimeEvent>(element)
                                        if (!event.isFrom("past_items")) continue
                                        if (event.action == "create" || event.action == "update" || event.action == "delete") {
                                            val pbItem = json.decodeFromJsonElement<PocketBasePantryItem>(event.record)
                                            remoteLogger.d("PocketBaseSync", "Received realtime past_item update: ${pbItem.id}")
                                            emit(pbItem.toPastLocal())
                                        }
                                    }
                                } catch (e: Exception) {
                                    remoteLogger.w("PocketBaseSync", "Failed to parse realtime past_items data: $data", e)
                                }
                            }
                        }
                    }
                }
                remoteLogger.i("PocketBaseSync", "Realtime past_items stream closed. Reconnecting in ${retryDelay / 1000}s...")
                delay(retryDelay)
            } catch (e: Exception) {
                if (e is CancellationException || !currentCoroutineContext().isActive) throw e
                val isStreamReset = isStreamReset(e)
                val isNetworkDown = e is UnknownHostException ||
                                    e is ConnectException ||
                                    e is SocketException ||
                                    e.cause is UnknownHostException
                if (isNetworkDown || isStreamReset) {
                    remoteLogger.i("PocketBaseSync", "Realtime past_items stream reset or host unreachable (${e.message}). Retrying in ${retryDelay / 1000}s...")
                } else {
                    remoteLogger.e("PocketBaseSync", "Connection or stream error in observePastItems: ${e.message}. Retrying in ${retryDelay / 1000}s...", e)
                }
                if (!currentCoroutineContext().isActive) break
                delay(retryDelay)
                retryDelay = (retryDelay * 2).coerceAtMost(maxDelay)
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive) throw t
                remoteLogger.e("PocketBaseSync", "Fatal error in observePastItems", t)
                if (!currentCoroutineContext().isActive) break
                delay(10000)
            }
        }
    }

    /**
     * Each realtime connection is subscribed to every collection (see [subscribeMultiplexed]), so an observer
     * receives the other collections' events too. Only accept events whose record belongs to [collection];
     * records without a `collectionName` are accepted for backward compatibility.
     */
    private fun RealtimeEvent.isFrom(collection: String): Boolean {
        val name = (record as? JsonObject)?.get("collectionName")?.jsonPrimitive?.contentOrNull
        return name == null || name == collection
    }

    private fun isStreamReset(e: Throwable): Boolean {
        val msg = e.message
        if (msg != null && (msg.contains("stream was reset", ignoreCase = true) || msg.contains("StreamResetException", ignoreCase = true))) {
            return true
        }
        val causeMsg = e.cause?.message
        if (causeMsg != null && (causeMsg.contains("stream was reset", ignoreCase = true) || causeMsg.contains("StreamResetException", ignoreCase = true))) {
            return true
        }
        val causeClass = e.cause?.let { it::class.java.simpleName }
        return e::class.java.simpleName == "StreamResetException" || causeClass == "StreamResetException"
    }
}
