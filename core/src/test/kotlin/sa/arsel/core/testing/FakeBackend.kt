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
    class Call(val path: String, val body: JSONObject, val secret: String?, val anonymousId: String?, val ifNoneMatch: String?)

    class Answer(val code: Int, val body: String, val retryAfterSeconds: Int? = null)

    val calls = CopyOnWriteArrayList<Call>()
    val secrets = ConcurrentHashMap<String, String>()

    /** What `GET /in-app/bundle` answers. May block, to keep a request on the wire. */
    @Volatile var bundle: () -> String = { bundleOf() }

    @Volatile var registrationIsDown = false

    @Volatile var eventsAreDown = false

    /** No registration goes through, with a push token or without. */
    @Volatile var registrationIsRefused = false

    /** The organization has push switched off: only a registration without a push token goes through. */
    @Volatile var pushIsOff = false

    /** A server from before the inbox. */
    @Volatile var tokenIsRequired = false

    /** What the inbox routes answer a device they know. May block, to keep a request on the wire. */
    @Volatile var inbox: (Call) -> Answer = { Answer(200, inboxOf()) }

    @Volatile var actions: (Call) -> Answer = { Answer(200, "{}") }

    /** Runs on each request, before it is answered. */
    @Volatile var onCall: (Call) -> Unit = {}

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

    fun tokenRegistrations() = registrations().filter { it.body.has("deviceToken") }

    override fun close() = server.close()

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine().split(' ')[1]
        var length = 0
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = input.readLine().orEmpty()
            if (header.isEmpty()) break
            val value = header.substringAfter(':').trim()
            if (header.startsWith("Content-Length:", ignoreCase = true)) length = value.toInt()
            headers[header.substringBefore(':').lowercase()] = value
        }
        val sent = StringBuilder()
        while (sent.length < length) sent.append(input.read().toChar())
        val call =
            Call(
                path,
                JSONObject(sent.toString().ifEmpty { "{}" }),
                headers["x-arsel-device-auth"],
                headers["x-arsel-anonymous-id"],
                headers["if-none-match"],
            )
        calls += call
        onCall(call)
        val fromInbox = if (call.path.contains("/app-inbox/")) answerInbox(call) else null
        val refused = refuses(call)?.let { it to "{}" }
        val (code, body) =
            (refused ?: fromInbox?.let { it.code to it.body } ?: answer(call)).let { if (losesAnswer(call)) 500 to "{}" else it }
        val bytes = body.toByteArray()
        val wait = (retryAfterSeconds(call) ?: fromInbox?.retryAfterSeconds)?.let { "Retry-After: $it\r\n" }.orEmpty()
        socket.getOutputStream().write(
            "HTTP/1.1 $code X\r\n${wait}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes,
        )
    }

    private fun answerInbox(call: Call): Answer {
        val id = call.body.optString("installationId").ifEmpty { call.path.substringAfter("installationId=").substringBefore('&') }
        return when {
            devicesAreRefused || call.secret == null || call.secret != secrets[id] ->
                Answer(404, """{"code":"device_not_found","message":"Device not found"}""")
            call.path.endsWith("/actions") -> actions(call)
            else -> inbox(call)
        }
    }

    private fun answer(call: Call): Pair<Int, String> {
        val id = call.body.optString("installationId").ifEmpty { call.path.substringAfter("installationId=", "") }
        val known = !devicesAreRefused && call.secret != null && call.secret == secrets[id]
        return when {
            call.path.contains("/in-app/bundle") && known -> 200 to bundle()
            call.path == "/v1/events/send" && eventsAreDown -> 500 to "{}"
            call.path == "/v1/events/send" -> 202 to "{}"
            call.path.endsWith("/push/subscriptions") && registrationIsDown -> 500 to "{}"
            call.path.endsWith("/push/subscriptions") &&
                // An older server looks at push first, so it answers this without a token too.
                (registrationIsRefused || pushIsOff && (tokenIsRequired || call.body.has("deviceToken"))) -> NOT_FOUND
            call.path.endsWith("/push/subscriptions") && tokenIsRequired && !call.body.has("deviceToken") -> 400 to "{}"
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

        /** [cards]: each a JSON object as the server sends it, see [cardOf]. */
        fun inboxOf(
            vararg cards: String,
            more: String = "",
            ttlSeconds: Int = 300,
            version: String = "v1",
        ) = """{"contractVersion":1,"version":"$version","ttlSeconds":$ttlSeconds,"messages":[${cards.joinToString(",")}]$more}"""

        fun cardOf(
            id: String,
            more: String = "",
            content: String = "",
        ) = """{"id":"$id","type":"basic","content":{"title":"title $id","body":"text"$content},""" +
            """"deliveredAt":"2026-12-01T10:00:00.000Z"$more}"""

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
