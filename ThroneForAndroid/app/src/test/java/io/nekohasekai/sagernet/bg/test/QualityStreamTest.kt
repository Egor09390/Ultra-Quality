package io.nekohasekai.sagernet.bg.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class QualityStreamTest {
    @Test fun sseAndWebsocketUseSameVerifiedSession() = runBlocking(Dispatchers.IO) {
        val commands = ConcurrentHashMap.newKeySet<String>()
        val expected = (1..16).map { seq -> JSONObject().put("seq", seq).put("serverMs", (seq - 1) * 1000) }
        val events = expected.joinToString("") { "data: $it\n\n" }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/v1/capabilities" -> json("""{"version":1,"sse":true,"wss":true,"journal":true}""")
                    "/v1/sessions" -> json("""{"id":"abcdefghijabcdefghijabcdefghij"}""").setResponseCode(201)
                    "/v1/sessions/abcdefghijabcdefghijabcdefghij/events" -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream").setBody(events)
                        .throttleBody(80, 1, TimeUnit.SECONDS)
                    "/v1/sessions/abcdefghijabcdefghijabcdefghij/ws" -> MockResponse()
                        .withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val requestJson = JSONObject(text)
                                val nonce = requestJson.getString("nonce")
                                if (requestJson.getString("kind") == "command") {
                                    commands.add(nonce)
                                    webSocket.send(JSONObject().put("kind", "ack").put("nonce", nonce).toString())
                                    webSocket.send(JSONObject().put("kind", "state").put("state", 1).put("nonce", nonce).toString())
                                }
                            }

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                webSocket.close(code, null)
                            }
                        })
                    "/v1/sessions/abcdefghijabcdefghijabcdefghij/journal" -> json(
                        JSONObject().put("events", JSONArray(expected)).put("complete", true)
                            .put("commands", JSONArray(commands.map {
                                JSONObject().put("nonce", it).put("stateSent", true)
                            })).toString()
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build()
            val result = QualityStream(client, server.url("/"), false, 1234, 65_536, 240.0, 15.0, 10.0,
                controlPing = { 240.0 }).observe()
            assertNotNull(result.result?.score)
            assertEquals(16, result.result?.events?.size)
            assertTrue(result.result!!.commands.all { it.appliedMs != null })
            assertTrue(result.bytes in 1L..65_536L)
        }
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
