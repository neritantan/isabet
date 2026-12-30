package org.isabet.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.plan.Eye
import org.isabet.core.plan.PastDrop
import org.isabet.core.plan.PastList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** ResultSender against a fake server on this machine; the real API is never called. */
class ResultSenderTest {
    @TempDir lateinit var tmp: File

    private data class Request(val method: String, val path: String, val auth: String?, val type: String?, val body: String)

    private val requests = CopyOnWriteArrayList<Request>()
    private val log = CopyOnWriteArrayList<String>()
    @Volatile private var answer: (HttpExchange) -> Int = { 201 }
    @Volatile private var list = """{"items": []}"""
    private val threads = Executors.newCachedThreadPool()
    private val server = start(HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0))
    private val external get() = tmp.resolve("external/cloud.json")
    private val dir get() = tmp.resolve("private")
    private val outbox get() = dir.resolve("outbox").listFiles().orEmpty().sortedBy { it.name }

    private fun <T : HttpServer> start(s: T): T = s.apply {
        executor = threads
        createContext("/") { x ->
            val h = x.requestHeaders
            requests += Request(x.requestMethod, x.requestURI.toString(), h.getFirst("Authorization"), h.getFirst("Content-Type"),
                x.requestBody.readBytes().decodeToString())
            val code = answer(x)
            val text = if (x.requestMethod == "GET" && code == 200) list.toByteArray() else null
            x.sendResponseHeaders(code, text?.size?.toLong() ?: -1)
            text?.let { x.responseBody.write(it) }
            x.close()
        }
        start()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        threads.shutdownNow()
    }

    /** The settings must say https; the fake server speaks http, so only the test's opener swaps it. */
    private fun plain(url: URL) = URI(url.toString().replaceFirst("https:", "http:")).toURL().openConnection() as HttpURLConnection

    private fun sender(timeoutMs: Int = 2000, open: (URL) -> HttpURLConnection = ::plain) =
        ResultSender(dir, { log += it }, timeoutMs, open = open)

    private fun configured(port: Int = server.address.port): ResultSender {
        push("""{"base_url": "https://127.0.0.1:$port/v1/", "api_key": "$KEY"}""")
        return sender().also { it.importConfig(external) }
    }

    private fun push(text: String) {
        external.parentFile.mkdirs()
        external.writeText(text)
    }

    private fun ResultSender.sendNo(n: Int) = send { id -> JsonObject(mapOf("device_id" to JsonPrimitive(id), "n" to JsonPrimitive(n))) }

    private fun sentNumbers() = requests.map { Json.parseToJsonElement(it.body).jsonObject.getValue("n").jsonPrimitive.content.toInt() }

    @Test
    fun `201 - saved, one POST with the key, nothing kept`() {
        val s = configured()
        assertEquals(UploadStatus.SAVED, s.sendNo(1))
        val r = requests.single()
        assertEquals(listOf("POST", "/v1/results", "Bearer $KEY", "application/json"), listOf(r.method, r.path, r.auth, r.type))
        assertEquals(s.deviceId(), Json.parseToJsonElement(r.body).jsonObject.getValue("device_id").jsonPrimitive.content)
        assertTrue(outbox.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 413])
    fun `refused content is never tried again`(code: Int) {
        answer = { code }
        val s = configured()
        assertEquals(UploadStatus.REJECTED, s.sendNo(1))
        s.retryQueued()
        assertEquals(1, requests.size)
        assertTrue(outbox.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(ints = [401, 429, 503, 500, 302])
    fun `other answers - kept, not sent again at once, sent at the next start`(code: Int) {
        answer = { x ->
            when (code) {
                401 -> x.responseHeaders.add("WWW-Authenticate", "Bearer")
                429 -> x.responseHeaders.add("Retry-After", "1")
                302 -> x.responseHeaders.add("Location", "/elsewhere")
            }
            code
        }
        val s = configured()
        assertEquals(UploadStatus.QUEUED, s.sendNo(1))
        assertEquals(1, requests.size)
        assertEquals(1, outbox.size)
        answer = { 201 }
        sender().retryQueued() // a new start
        assertEquals(listOf(1, 1), sentNumbers())
        assertEquals(requests[0], requests[1])
        assertTrue(outbox.isEmpty())
    }

    @Test
    fun `timeout - kept`() {
        answer = { Thread.sleep(3000); 201 }
        configured()
        val t0 = System.nanoTime()
        assertEquals(UploadStatus.QUEUED, sender(timeoutMs = 200).sendNo(1))
        assertTrue((System.nanoTime() - t0) / 1e6 < 2000)
        assertEquals(1, requests.size)
        assertEquals(1, outbox.size)
    }

    @Test
    fun `no server - kept`() {
        val s = configured()
        server.stop(0)
        assertEquals(UploadStatus.QUEUED, s.sendNo(1))
        assertEquals(1, outbox.size)
    }

    @Test
    fun `both timeouts are 5 s by default`() {
        configured()
        var c: HttpURLConnection? = null
        ResultSender(dir, open = { plain(it).also { x -> c = x } }).sendNo(1)
        assertEquals(5000 to 5000, c!!.connectTimeout to c.readTimeout)
    }

    @Test
    fun `without a key - disabled, nothing sent or kept`() {
        val s = sender()
        s.importConfig(external) // no file there
        assertEquals(UploadStatus.DISABLED, s.sendNo(1))
        push("""{"base_url": "https://127.0.0.1/v1", "api_key": ""}""")
        s.importConfig(external)
        assertEquals(UploadStatus.DISABLED, s.sendNo(1))
        s.retryQueued()
        assertTrue(requests.isEmpty() && outbox.isEmpty())
    }

    @Test
    fun `at most 20 results are kept, the oldest go first`() {
        answer = { 503 }
        val s = configured()
        repeat(23) { assertEquals(UploadStatus.QUEUED, s.sendNo(it)) }
        assertEquals(20, outbox.size)
        answer = { 201 }
        requests.clear()
        s.retryQueued()
        assertEquals((3..22).toList(), sentNumbers())
        assertTrue(outbox.isEmpty())
    }

    @Test
    fun `a clock set back does not change the order`() {
        answer = { 503 }
        configured()
        var t = 5000L
        val s = ResultSender(dir, now = { t }, open = ::plain)
        s.sendNo(1)
        t = 1000
        s.sendNo(2)
        answer = { 201 }
        requests.clear()
        s.retryQueued()
        assertEquals(listOf(1, 2), sentNumbers())
    }

    @ParameterizedTest
    @ValueSource(ints = [401, 429, 503])
    fun `the retry at start stops at the first result that must stay`(code: Int) {
        answer = { 503 }
        val s = configured()
        repeat(3) { s.sendNo(it) }
        requests.clear()
        answer = { if (requests.size == 1) 400 else code } // the first one is refused for good
        s.retryQueued()
        assertEquals(listOf(0, 1), sentNumbers())
        assertEquals(2, outbox.size)
    }

    @Test
    fun `asked to stop, the retry sends nothing more and keeps the rest`() {
        answer = { 503 }
        val s = configured()
        for (n in 1..3) s.sendNo(n)
        requests.clear()
        answer = { 201 }
        s.retryQueued { true }
        assertTrue(requests.isEmpty())
        s.retryQueued { requests.size == 1 }
        assertEquals(listOf(1), sentNumbers())
        assertEquals(2, outbox.size)
        s.retryQueued()
        assertEquals(listOf(1, 2, 3), sentNumbers())
    }

    @Test
    fun `the pushed settings are taken over and deleted`() {
        configured()
        assertFalse(external.exists())
        assertEquals(UploadStatus.SAVED, sender().sendNo(1)) // from the private copy
    }

    @Test
    fun `a broken settings file is deleted and leaves the old settings`() {
        configured()
        push("""{"base_url": "https://127.0.0.1/v1", "api_key": "$KEY" """)
        sender().importConfig(external)
        assertFalse(external.exists())
        assertEquals(UploadStatus.SAVED, sender().sendNo(1))
    }

    @Test
    fun `only https settings with a usable key are valid`() {
        fun parse(url: String, key: String = KEY) = CloudConfig.parse("""{"base_url": "$url", "api_key": "$key"}""")
        assertNotNull(parse("https://api.example.com/v1"))
        for (u in listOf("http://api.example.com/v1", "api.example.com", "", "https://", "https://u:p@api.example.com/v1", "https://a.example.com/v1?x=1")) {
            assertNull(parse(u), u)
        }
        assertNull(parse("https://api.example.com/v1", "a\\nb"))
        assertNull(CloudConfig.parse("[]"))
    }

    @Test
    fun `the device id is a lower-case UUIDv4 and stays the same`() {
        val id = sender().deviceId()
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(id), id)
        assertEquals(id, sender().deviceId())
        dir.resolve("device_id").writeText("damaged")
        assertTrue(sender().deviceId() != "damaged")
    }

    private fun item(at: String, eye: String = "right", more: String = """, "drop_count": 1, "eye_closed_s": 9.6""") =
        """{"id": "x", "received_at": "$at", "started_at": "$at", "eye": "$eye"$more, "calibration_verified": true}"""

    @Test
    fun `the past list comes from the server and is kept for a time without one`() {
        val s = configured()
        answer = { 200 }
        list = """{"items": [${item("2027-01-06T18:00:00Z")}, ${item("2027-01-06T06:00:00Z", "left")}]}"""
        val l = s.pastDrops()
        assertTrue(l.fresh)
        assertEquals(listOf(Eye.RIGHT, Eye.LEFT), l.drops.map { it.eye })
        val r = requests.single()
        assertEquals(listOf("GET", "/v1/results?device_id=${s.deviceId()}&limit=100", "Bearer $KEY", ""), listOf(r.method, r.path, r.auth, r.body))

        // no answer, a refusal, or something that is no list: the kept one, and it stays kept
        val bad = listOf<Pair<Int, String>>(503 to list, 401 to list, 429 to list, 302 to list, 200 to "", 200 to "<html>", 200 to "[]", 200 to """{"items": 3}""")
        for ((code, text) in bad) {
            answer = { code }
            list = text
            assertEquals(PastList(l.drops, fresh = false), s.pastDrops(), "$code $text")
        }
        server.stop(0)
        assertEquals(PastList(l.drops, fresh = false), sender().pastDrops())
        assertEquals(l.drops, sender().keptPastDrops())
    }

    @Test
    fun `an empty list is an answer too, and no list at all is an empty one`() {
        assertEquals(PastList(emptyList(), fresh = false), sender().pastDrops()) // no key: nothing is asked
        assertTrue(requests.isEmpty())
        val s = configured()
        answer = { 503 }
        assertEquals(PastList(emptyList(), fresh = false), s.pastDrops())
        answer = { 200 }
        assertEquals(PastList(emptyList(), fresh = true), s.pastDrops())
        dir.resolve("history.json").writeText("{half a li")
        assertEquals(emptyList<PastDrop>(), s.keptPastDrops())
    }

    @Test
    fun `slow internet - the kept list after the timeout, or at once when a session begins`() {
        configured()
        answer = { Thread.sleep(3000); 200 }
        val t0 = System.nanoTime()
        assertFalse(sender(timeoutMs = 200).pastDrops().fresh)
        assertTrue(System.nanoTime() - t0 < 2_000_000_000)

        val s = sender(timeoutMs = 10_000)
        val got = threads.submit<PastList> { s.pastDrops() }
        while (requests.size < 2) Thread.sleep(5)
        s.stopListing()
        assertFalse(got.get(2, java.util.concurrent.TimeUnit.SECONDS).fresh)
    }

    @Test
    fun `a list that is far too long is not taken`() {
        val s = configured()
        answer = { 200 }
        list = """{"items": [${item("2027-01-06T18:00:00Z")}], "x": "${"y".repeat(300_000)}"}"""
        assertEquals(PastList(emptyList(), fresh = false), s.pastDrops())
    }

    @Test
    fun `the log and the config never show the key or the device id`() {
        val s = configured()
        for (code in listOf(201, 400, 401, 503)) {
            answer = { code }
            s.sendNo(code)
            s.pastDrops()
        }
        sender { throw java.io.IOException("$it") }.pastDrops() // a message with the address in it
        push("not json $KEY")
        s.importConfig(external)
        assertTrue(log.isNotEmpty())
        val shown = log.joinToString("\n") + CloudConfig.parse("""{"base_url": "https://a.example.com", "api_key": "$KEY"}""")
        assertFalse(KEY in shown)
        assertFalse(s.deviceId() in shown)
    }

    @Test
    fun `a certificate the system does not trust is refused before anything is sent`() {
        val store = tmp.resolve("self.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "t", "-keyalg", "EC", "-storetype", "PKCS12", "-keystore", store.path,
            "-storepass", "changeit", "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1",
        ).redirectErrorStream(true).redirectOutput(tmp.resolve("keytool.log")).start().waitFor()
        assertEquals(0, made)
        val pass = "changeit".toCharArray()
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, pass) } }, pass)
        val ssl = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val https = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        https.httpsConfigurator = HttpsConfigurator(ssl)
        start(https)
        try {
            configured(https.address.port)
            val s = ResultSender(dir, { log += it }) // the opener the app uses
            assertEquals(UploadStatus.QUEUED, s.sendNo(1))
            assertTrue(requests.isEmpty())
            assertTrue(log.any { "SSL" in it }, log.toString())
        } finally {
            https.stop(0)
        }
    }

    private companion object {
        const val KEY = "fake-key-for-tests"
    }
}
