package sa.arsel.core.testing

import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The routes the SDK calls, over real HTTP.
 */
internal class FakeBackend : AutoCloseable {
    class Call(val path: String, val body: JSONObject, val secret: String?)

    val calls = CopyOnWriteArrayList<Call>()
    val secrets = ConcurrentHashMap<String, String>()

    /** What `GET /in-app/bundle` answers. May block, to keep a request on the wire. */
    @Volatile var bundle: () -> String = { bundleOf() }

    @Volatile var registrationIsDown = false

    @Volatile var eventsAreDown = false

    /** What it answers while the organization has push switched off. */
    @Volatile var registrationIsRefused = false

    /** Refuses every secret, also the ones it gives. */
    @Volatile var devicesAreRefused = false

    /** Answers with this code instead, before doing anything. */
    @Volatile var refuses: (Call) -> Int? = { null }

    /** The `Retry-After` it sends. */
    @Volatile var retryAfterSeconds: (Call) -> Int? = { null }

    /** Does what it was asked, but the answer never arrives. */
    @Volatile var losesAnswer: (Call) -> Boolean = { false }

    /** Installations that opted out. */
    val optedOut: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val server = ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
    }

    /** Requests to the route that ends in [name], answered or refused. */
    fun attempts(name: String) = calls.count { it.path.substringBefore('?').endsWith("/$name") }

    fun registrations() = calls.filter { it.path.endsWith("/push/subscriptions") }

    override fun close() = server.close()

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine().split(' ')[1]
        var length = 0
        var secret: String? = null
        while (true) {
            val header = input.readLine().orEmpty()
            if (header.isEmpty()) break
            val value = header.substringAfter(':').trim()
            if (header.startsWith("Content-Length:", ignoreCase = true)) length = value.toInt()
            if (header.startsWith("X-Arsel-Device-Auth:", ignoreCase = true)) secret = value
        }
        val sent = StringBuilder()
        while (sent.length < length) sent.append(input.read().toChar())
        val call = Call(path, JSONObject(sent.toString().ifEmpty { "{}" }), secret)
        calls += call
        val refused = refuses(call)?.let { it to "{}" }
        val (code, body) = (refused ?: answer(call)).let { if (losesAnswer(call)) 500 to "{}" else it }
        val bytes = body.toByteArray()
        val wait = retryAfterSeconds(call)?.let { "Retry-After: $it\r\n" }.orEmpty()
        socket.getOutputStream().write(
            "HTTP/1.1 $code X\r\n${wait}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes,
        )
    }

    private fun answer(call: Call): Pair<Int, String> {
        val id = call.body.optString("installationId").ifEmpty { call.path.substringAfter("installationId=", "") }
        val known = !devicesAreRefused && call.secret != null && call.secret == secrets[id]
        return when {
            call.path.contains("/in-app/bundle") && known -> 200 to bundle()
            call.path == "/v1/events/send" && eventsAreDown -> 500 to "{}"
            call.path == "/v1/events/send" -> 202 to "{}"
            call.path.endsWith("/push/subscriptions") && registrationIsDown -> 500 to "{}"
            call.path.endsWith("/push/subscriptions") && registrationIsRefused -> NOT_FOUND
            call.path.endsWith("/push/subscriptions") -> {
                val minted = if (secrets.containsKey(id)) "" else ""","deviceSecret":"secret-of-$id""""
                if (secrets.putIfAbsent(id, "secret-of-$id") == null && optedOut.isNotEmpty()) optedOut += id
                200 to """{"subscriptionId":"s","status":"${if (id in optedOut) "REVOKED" else "ACTIVE"}"$minted}"""
            }
            call.path.endsWith("/push/engagements") || call.path.contains("/subscriptions/") || call.path.contains("/in-app/") -> {
                if (devicesAreRefused) secrets.remove(id)
                if (known && call.path.endsWith("/unsubscribe")) optedOut += id
                if (known) 200 to "{}" else NOT_FOUND
            }
            else -> 404 to """{"statusCode":404,"message":"Cannot POST ${call.path}"}"""
        }
    }

    companion object {
        private const val BACKLOG = 50
        private val NOT_FOUND = 404 to """{"statusCode":404,"message":"Not Found"}"""

        fun bundleOf(
            vararg ids: String,
            text: String = "text",
        ): String {
            val messages =
                ids.joinToString(",") {
                    """{"campaignId":"$it","messageId":"$it","layout":"MODAL","trigger":{"type":"APP_OPEN"},""" +
                        """"content":{"headline":"$it","body":"$text"}}"""
                }
            return """{"bundleVersion":"v","ttlSeconds":900,"messages":[$messages]}"""
        }
    }
}
