package org.isabet.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.isabet.core.plan.PastDrop
import org.isabet.core.plan.PastDrops
import org.isabet.core.plan.PastList
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** What became of one result. */
enum class UploadStatus {
    /** The server stored it. */
    SAVED,

    /** Not sent; kept on the device and tried again at the next start. */
    QUEUED,

    /** It will not be tried again: the server refused its content, or it could be neither sent nor kept. */
    REJECTED,

    /** No valid settings file: nothing was sent or kept. */
    DISABLED,
}

/** Where to send and with which key. Not a data class: toString must not show the key. */
class CloudConfig private constructor(val baseUrl: String, internal val apiKey: String) {
    override fun toString() = "CloudConfig($baseUrl)"

    companion object {
        /** `{"base_url": "https://.../v1", "api_key": "..."}`; null when anything is missing or not https. */
        fun parse(text: String): CloudConfig? = try {
            val o = Json.parseToJsonElement(text).jsonObject
            fun field(name: String) = (o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            val url = field("base_url").trimEnd('/')
            val key = field("api_key")
            val uri = URI(url)
            val urlOk = uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null
            if (urlOk && key.isNotEmpty() && key.all { it in '!'..'~' }) CloudConfig(url, key) else null
        } catch (_: Exception) { // never report the text: it may hold the key
            null
        }
    }
}

/**
 * Sends session results to the results API and keeps the unsent ones in [dir].
 * No Android here, so it is tested on the JVM; the app runs it on a background
 * thread (ResultUploader). Not thread-safe: call it from one thread.
 *
 * [log] gets status codes and exception class names only: never the key, a body
 * or the device id.
 */
class ResultSender(
    private val dir: File,
    private val log: (String) -> Unit = {},
    private val timeoutMs: Int = TIMEOUT_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val open: (URL) -> HttpURLConnection = ::openHttps,
) {
    private val configFile = dir.resolve("config.json")
    private val deviceIdFile = dir.resolve("device_id")
    private val outbox = dir.resolve("outbox")
    private val historyFile = dir.resolve("history.json")
    @Volatile private var listing: HttpURLConnection? = null

    /**
     * Takes the settings file pushed over adb, if there is one: a valid one replaces
     * the private copy. The pushed file is deleted either way, since it may hold a
     * key; it stays only if it cannot be read or saved.
     */
    fun importConfig(external: File) {
        if (!external.isFile) return
        try {
            val text = external.readText()
            if (CloudConfig.parse(text) != null) {
                AtomicFile.write(configFile, text)
                log("settings imported")
            } else {
                log("settings file is not valid")
            }
            if (!external.delete()) log("settings file could not be deleted")
        } catch (e: IOException) {
            log("settings import failed: ${e.javaClass.simpleName}")
        }
    }

    /** The random id of this installation: made once, lower-case UUIDv4. */
    fun deviceId(): String {
        val old = if (deviceIdFile.isFile) deviceIdFile.readText().trim() else ""
        if (UUID_V4.matches(old)) return old
        return UUID.randomUUID().toString().also { AtomicFile.write(deviceIdFile, it) }
    }

    /** Sends one result ([bodyFor] gets the device id). One attempt; see [UploadStatus]. */
    fun send(bodyFor: (deviceId: String) -> JsonObject): UploadStatus {
        val config = config() ?: return UploadStatus.DISABLED
        val body = bodyFor(deviceId()).toString()
        // Kept before sending, so the result survives the app being closed meanwhile.
        val file = try {
            keep(body)
        } catch (e: IOException) {
            log("result could not be kept: ${e.javaClass.simpleName}")
            null
        }
        val status = post(config, body)
        if (status != UploadStatus.QUEUED) file?.delete()
        return if (status == UploadStatus.QUEUED && file == null) UploadStatus.REJECTED else status
    }

    /**
     * Tries the kept results once, oldest first. Stops at the first one that has to
     * stay (401, 429, 503, no network): the others would get the same answer. [stop] is
     * asked before each: true leaves the rest for later.
     */
    fun retryQueued(stop: () -> Boolean = { false }) {
        val config = config() ?: return
        for (file in queued()) {
            if (stop()) return
            if (post(config, file.readText()) == UploadStatus.QUEUED) return
            file.delete()
        }
    }

    /** The list of [pastDrops] as it last came, without asking the server; empty: none yet, or not readable. */
    fun keptPastDrops(): List<PastDrop> = try {
        if (historyFile.isFile) PastDrops.parse(historyFile.readText()) else emptyList()
    } catch (e: Exception) {
        log("kept list not readable: ${e.javaClass.simpleName}")
        emptyList()
    }

    /** This device's results from the server, kept for the next time; without an answer the ones kept. One attempt. */
    fun pastDrops(): PastList {
        val body = config()?.let(::list)
        if (body != null) {
            try {
                val drops = PastDrops.parse(body)
                AtomicFile.write(historyFile, body)
                return PastList(drops, fresh = true)
            } catch (e: Exception) { // not a list, or the disk is full: what was kept is still there
                log("list not usable: ${e.javaClass.simpleName}")
            }
        }
        return PastList(keptPastDrops(), fresh = false)
    }

    /** Ends a [pastDrops] that is waiting for the server, from any thread: a session begins. */
    fun stopListing() {
        listing?.disconnect()
    }

    /** The body of GET /results, or null. */
    private fun list(config: CloudConfig): String? {
        var c: HttpURLConnection? = null
        return try {
            c = open(URI("${config.baseUrl}/results?device_id=${deviceId()}&limit=$LIST_LIMIT").toURL())
            listing = c
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false // the key goes to this server only
            c.useCaches = false
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            val code = c.responseCode
            log("GET results: $code")
            if (code != 200) return null
            c.inputStream.use { s ->
                val out = ByteArrayOutputStream()
                val part = ByteArray(8192)
                while (true) {
                    val n = s.read(part)
                    if (n < 0) break
                    out.write(part, 0, n)
                    if (out.size() > LIST_MAX_BYTES) return null
                }
                out.toString("UTF-8")
            }
        } catch (e: Exception) { // the class name only: a message can hold the address with the device id
            log("GET results: ${e.javaClass.simpleName}")
            null
        } finally {
            listing = null
            c?.disconnect()
        }
    }

    private fun config(): CloudConfig? = if (configFile.isFile) CloudConfig.parse(configFile.readText()) else null

    private fun queued(): List<File> = outbox.listFiles { f -> f.extension == "json" }?.sortedBy { it.name }.orEmpty()

    /** Adds a result to the outbox; beyond [MAX_QUEUED] the oldest go. */
    private fun keep(body: String): File {
        // Names sort by age, also when the clock stands still or was set back.
        val last = queued().lastOrNull()?.nameWithoutExtension?.toLongOrNull() ?: 0
        val file = outbox.resolve("%015d.json".format(java.util.Locale.ROOT, maxOf(now(), last + 1)))
        AtomicFile.write(file, body)
        queued().dropLast(MAX_QUEUED).forEach { it.delete() }
        return file
    }

    private fun post(config: CloudConfig, body: String): UploadStatus {
        var c: HttpURLConnection? = null
        return try {
            val bytes = body.toByteArray()
            c = open(URI("${config.baseUrl}/results").toURL())
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false // the key goes to this server only
            c.useCaches = false
            c.requestMethod = "POST"
            c.doOutput = true
            c.setFixedLengthStreamingMode(bytes.size) // also stops the platform's own silent resend
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            log("POST results: $code")
            when (code) {
                201 -> UploadStatus.SAVED
                400, 413 -> UploadStatus.REJECTED // the same body would be refused again
                else -> UploadStatus.QUEUED
            }
        } catch (e: Exception) { // no network, timeout, untrusted certificate ...
            log("POST results: ${e.javaClass.simpleName}")
            UploadStatus.QUEUED
        } finally {
            c?.disconnect()
        }
    }

    companion object {
        const val TIMEOUT_MS = 5000
        const val MAX_QUEUED = 20
        const val LIST_LIMIT = 100
        private const val LIST_MAX_BYTES = 256 * 1024
        private val UUID_V4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

        /** The platform's own certificate and host name checks, unchanged; refuses anything but https. */
        fun openHttps(url: URL): HttpURLConnection =
            url.openConnection() as? HttpsURLConnection ?: throw IOException("not an https URL")
    }
}
