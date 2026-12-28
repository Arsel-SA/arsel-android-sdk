package sa.arsel.core.testing

import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The device routes over real HTTP, answering as the backend does: a secret only with the
 * registration that creates an installation, a bare 404 for a device it refuses, and a 404 that
 * names the path for a route it does not have.
 */
internal class FakeBackend : AutoCloseable {
    class Call(val path: String, val body: JSONObject, val secret: String?, val anonymousId: String?, val ifNoneMatch: String?)

    class Answer(val code: Int, val body: String, val retryAfterSeconds: Int? = null)

    val calls = CopyOnWriteArrayList<Call>()
    val secrets = ConcurrentHashMap<String, String>()

    /** The installations that opted out of push. */
    val optedOut: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What `GET /in-app/bundle` answers. May block, to keep a request on the wire. */
    @Volatile var bundle: () -> String = { bundleOf() }

    @Volatile var registrationIsDown = false

    /** The organization has push switched off: only a registration without a push token goes through. */
    @Volatile var pushIsOff = false

    /** A server from before the inbox. */
    @Volatile var tokenIsRequired = false

    /** No registration goes through: push is off, on a server from before the inbox. */
    fun refuseRegistrations() {
        pushIsOff = true
        tokenIsRequired = true
    }

    /** What the inbox routes answer a device they know. May block, to keep a request on the wire. */
    @Volatile var inbox: (Call) -> Answer = { Answer(200, inboxOf()) }

    @Volatile var actions: (Call) -> Answer = { Answer(200, "{}") }

    /** Refuses every device and forgets it, so the next registration brings a secret it refuses too. */
    @Volatile var devicesAreRefused = false

    /** Runs while a request is on the wire. */
    @Volatile var onCall: (Call) -> Unit = {}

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
    fun attempts(name: String) = calls.count { it.path.endsWith("/$name") }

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
        val answer = answer(call)
        val bytes = answer.body.toByteArray()
        val retryAfter = answer.retryAfterSeconds?.let { "Retry-After: $it\r\n" }.orEmpty()
        socket.getOutputStream().write(
            "HTTP/1.1 ${answer.code} X\r\n${retryAfter}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes,
        )
    }

    private fun answer(call: Call): Answer {
        if (call.path.contains("/app-inbox/")) return answerInbox(call)
        val (code, body) = answerDevice(call)
        return Answer(code, body)
    }

    private fun answerInbox(call: Call): Answer {
        val id = call.body.optString("installationId").ifEmpty { call.path.substringAfter("installationId=").substringBefore('&') }
        return when {
            devicesAreRefused || call.secret == null || call.secret != secrets[id] -> {
                if (devicesAreRefused) secrets.remove(id)
                Answer(404, """{"code":"device_not_found","message":"Device not found"}""")
            }
            call.path.endsWith("/actions") -> actions(call)
            else -> inbox(call)
        }
    }

    private fun answerDevice(call: Call): Pair<Int, String> {
        val id = call.body.optString("installationId")
        val isRegistration = call.path.endsWith("/push/subscriptions")
        val hasToken = call.body.has("deviceToken")
        return when {
            call.path.contains("/in-app/bundle") -> 200 to bundle()
            call.path == "/v1/events/send" -> 202 to "{}"
            isRegistration && registrationIsDown -> 500 to "{}"
            // An older server looks at push first, so it answers this without a token too.
            isRegistration && pushIsOff && (hasToken || tokenIsRequired) ->
                404 to """{"statusCode":404,"message":"Not Found"}"""
            isRegistration && tokenIsRequired && !hasToken -> 400 to "{}"
            isRegistration -> {
                val minted = if (secrets.containsKey(id)) "" else ""","deviceSecret":"secret-of-$id""""
                secrets.putIfAbsent(id, "secret-of-$id")
                200 to """{"subscriptionId":"s","status":"${if (id in optedOut) "REVOKED" else "ACTIVE"}"$minted}"""
            }
            call.path.contains("/push/") || call.path.contains("/in-app/") ->
                if (!devicesAreRefused && call.secret != null && call.secret == secrets[id]) {
                    if (call.path.endsWith("/unsubscribe")) optedOut += id
                    200 to "{}"
                } else {
                    if (devicesAreRefused) secrets.remove(id)
                    404 to """{"statusCode":404,"message":"Not Found"}"""
                }
            else -> 404 to """{"statusCode":404,"message":"Cannot POST ${call.path}"}"""
        }
    }

    companion object {
        private const val BACKLOG = 50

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
