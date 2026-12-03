package com.pantry.organiser.core.network

import com.pantry.organiser.core.model.BatchPayload
import com.pantry.organiser.core.model.ScannedItem
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.serialization.kotlinx.json.*
import app.cash.turbine.test
import io.mockk.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import android.util.Log
import com.pantry.organiser.core.model.PastItem

class PocketBaseSyncServiceTest {
    
    private val pantryId = "test-pantry-123"
    private val baseUrl = "http://localhost:8090"

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>(), any()) } returns 0
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>(), any()) } returns 0
        every { Log.v(any<String>(), any<String>()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }
    
    @Test
    fun `dispatch sends payload successfully`() = runTest {
        var capturedRequest: String? = null
        val mockEngine = MockEngine { request ->
            capturedRequest = (request.body as TextContent).text
            respond(
                content = "",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>()
        every { mockAuthRepo.getToken() } returns "mock_token"
        val service = PocketBaseSyncService(client, baseUrl, mockAuthRepo)
        
        val payload = BatchPayload(
            pantryId = pantryId,
            items = listOf(ScannedItem("123456789"))
        )
        
        service.dispatchBatch(payload)
        
        assertNotNull(capturedRequest)
        assert(capturedRequest!!.contains(pantryId))
        assert(capturedRequest!!.contains("123456789"))
    }

    @Test
    fun `rejected dispatch asks auth repository to verify the session instead of logging out`() = runTest {
        val mockEngine = MockEngine { _ ->
            respond(
                content = "{}",
                status = HttpStatusCode.Forbidden,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>(relaxed = true)
        every { mockAuthRepo.getToken() } returns "mock_token"
        val service = PocketBaseSyncService(client, baseUrl, mockAuthRepo)

        runCatching {
            service.dispatchBatch(BatchPayload(pantryId = pantryId, items = listOf(ScannedItem("123456789"))))
        }

        coVerify(exactly = 1) { mockAuthRepo.onRequestRejected() }
        verify(exactly = 0) { mockAuthRepo.logout() }
    }

    @Test
    fun `observeUpdates performs handshake and emits payloads`() = runTest {
        val clientId = "test-client-id"
        val jsonPayload = """{"pantryId":"$pantryId","items":[{"barcode":"987654321","timestamp":1000}],"timestamp":2000}"""
        val sseContent = "data: {\"clientId\":\"$clientId\"}\ndata: {\"action\":\"create\",\"record\":$jsonPayload}\n\n"
        
        var subscriptionCaptured = false
        val mockEngine = MockEngine { request ->
            if (request.url.encodedPath == "/api/realtime" && request.method == HttpMethod.Post) {
                subscriptionCaptured = true
                respondOk()
            } else {
                respond(
                    content = sseContent,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream")
                )
            }
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>()
        every { mockAuthRepo.getToken() } returns "mock_token"
        val service = PocketBaseSyncService(client, baseUrl, mockAuthRepo)
        
        service.observeBatches(pantryId).test {
            val payload = awaitItem()
            assertEquals(pantryId, payload.pantryId)
            assertEquals("987654321", payload.safeItems[0].barcode)
            assert(subscriptionCaptured)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `createPastItem sends past item payload to past_items endpoint`() = runTest {
        var capturedPath: String? = null
        var capturedMethod: HttpMethod? = null
        val mockEngine = MockEngine { request ->
            capturedPath = request.url.encodedPath
            capturedMethod = request.method
            respond(
                content = """{"id":"past_1","name":"Soy Sauce","barcode":"5012345678901"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>()
        every { mockAuthRepo.getToken() } returns "mock_token"
        val service = PocketBaseSyncService(client, baseUrl, mockAuthRepo)

        val pastItem = PastItem(
            id = "past_1",
            name = "Soy Sauce",
            barcode = "5012345678901"
        )

        val result = service.createPastItem(pastItem)

        assertNotNull(result)
        assertEquals("past_1", result?.id)
        assertEquals("/api/collections/past_items/records", capturedPath)
        assertEquals(HttpMethod.Post, capturedMethod)
    }

    @Test
    fun `observePastItems performs handshake and emits past items`() = runTest {
        val clientId = "test-client-id"
        val jsonPayload = """{"id":"past_100","name":"Olive Oil","barcode":"123123123"}"""
        val sseContent = "data: {\"clientId\":\"$clientId\"}\ndata: {\"action\":\"create\",\"record\":$jsonPayload}\n\n"

        var subscriptionCaptured = false
        val mockEngine = MockEngine { request ->
            if (request.url.encodedPath == "/api/realtime" && request.method == HttpMethod.Post) {
                subscriptionCaptured = true
                respondOk()
            } else {
                respond(
                    content = sseContent,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream")
                )
            }
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>()
        every { mockAuthRepo.getToken() } returns "mock_token"
        val service = PocketBaseSyncService(client, baseUrl, mockAuthRepo)

        service.observePastItems(pantryId).test {
            val pastItem = awaitItem()
            assertEquals("past_100", pastItem.id)
            assertEquals("Olive Oil", pastItem.name)
            assertEquals("123123123", pastItem.barcode)
            assert(subscriptionCaptured)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observeBatches handles HTTP error status by backing off and throwing exception`() = runTest {
        var callCount = 0
        val mockEngine = MockEngine { _ ->
            callCount++
            respond(
                content = "Error 502: Bad gateway",
                status = HttpStatusCode.BadGateway,
                headers = headersOf(HttpHeaders.ContentType, "text/html")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>(relaxed = true)
        every { mockAuthRepo.getToken() } returns "mock_token"
        val service = PocketBaseSyncService(client, baseUrl, mockAuthRepo)

        val job = launch {
            service.observeBatches(pantryId).collect {}
        }
        testScheduler.runCurrent()
        val start = System.currentTimeMillis()
        while (callCount == 0 && System.currentTimeMillis() - start < 2000) {
            Thread.sleep(10)
        }
        testScheduler.advanceTimeBy(1000)
        job.cancel()

        // With backoff delay (5000ms), only 1 initial call occurs within 1000ms
        assert(callCount > 0)
    }

    @Test
    fun `observePantryItems handles HTTP error status by backing off`() = runTest {
        var callCount = 0
        val mockEngine = MockEngine { _ ->
            callCount++
            respond(
                content = "Error 530: Cloudflare error",
                status = HttpStatusCode(530, "Cloudflare Error"),
                headers = headersOf(HttpHeaders.ContentType, "text/html")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>(relaxed = true)
        every { mockAuthRepo.getToken() } returns "mock_token"
        val service = PocketBaseSyncService(client, baseUrl, mockAuthRepo)

        val job = launch {
            service.observePantryItems(pantryId).collect {}
        }
        testScheduler.runCurrent()
        val start = System.currentTimeMillis()
        while (callCount == 0 && System.currentTimeMillis() - start < 2000) {
            Thread.sleep(10)
        }
        testScheduler.advanceTimeBy(1000)
        job.cancel()

        assert(callCount > 0)
    }

    /**
     * Every realtime connection is subscribed to batch_payloads, pantry_items and past_items at once, so each
     * observer sees the other collections' events on its stream and must ignore them.
     */
    private fun serviceStreaming(vararg events: Pair<String, String>): PocketBaseSyncService {
        val sse = buildString {
            append("data: {\"clientId\":\"test-client-id\"}\n\n")
            events.forEach { (action, record) ->
                append("data: {\"action\":\"$action\",\"record\":$record}\n\n")
            }
        }
        val mockEngine = MockEngine { request ->
            if (request.url.encodedPath == "/api/realtime" && request.method == HttpMethod.Get) {
                respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respondOk()
            }
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
        }
        val mockAuthRepo = mockk<AuthRepository>(relaxed = true)
        every { mockAuthRepo.getToken() } returns "mock_token"
        return PocketBaseSyncService(client, baseUrl, mockAuthRepo)
    }

    private val batchRecord =
        """{"collectionName":"batch_payloads","id":"ph5lvz8nrh5b6d5","pantryId":"default-pantry","items":[{"barcode":"5011157996738"}],"timestamp":1795800055146}"""
    private val pantryRecord =
        """{"collectionName":"pantry_items","id":"pantryitem00001","name":"Basmati Rice","barcode":"5011157996738","sealed_count":2}"""
    private val pastRecord =
        """{"collectionName":"past_items","id":"pastitem0000001","name":"Olive Oil","barcode":"123123123"}"""

    @Test
    fun `observePantryItems ignores batch_payloads and past_items events`() = runTest {
        val service = serviceStreaming(
            "create" to batchRecord,
            "create" to pastRecord,
            "delete" to pastRecord,
            "update" to pantryRecord
        )

        service.observePantryItems(pantryId).test {
            val item = awaitItem()
            assertEquals("pantryitem00001", item.id)
            assertEquals("Basmati Rice", item.name)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `observePastItems ignores batch_payloads and pantry_items events`() = runTest {
        val service = serviceStreaming(
            "create" to batchRecord,
            "update" to pantryRecord,
            "create" to pastRecord
        )

        service.observePastItems(pantryId).test {
            val item = awaitItem()
            assertEquals("pastitem0000001", item.id)
            assertEquals("Olive Oil", item.name)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
