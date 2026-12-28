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
    class Call(val path: String, val body: JSONObject, val secret: String?)

    val calls = CopyOnWriteArrayList<Call>()
    val secrets = ConcurrentHashMap<String, String>()

    /** What `GET /in-app/bundle` answers. May block, to keep a request on the wire. */
    @Volatile var bundle: () -> String = { bundleOf() }

    @Volatile var registrationIsDown = false

    /** What it answers while the organization has push switched off. */
    @Volatile var registrationIsRefused = false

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
        onCall(call)
        val (code, body) = answer(call)
        val bytes = body.toByteArray()
        socket.getOutputStream().write(
            "HTTP/1.1 $code X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes,
        )
    }

    private fun answer(call: Call): Pair<Int, String> {
        val id = call.body.optString("installationId")
        return when {
            call.path.contains("/in-app/bundle") -> 200 to bundle()
            call.path == "/v1/events/send" -> 202 to "{}"
            call.path.endsWith("/push/subscriptions") && registrationIsDown -> 500 to "{}"
            call.path.endsWith("/push/subscriptions") && registrationIsRefused ->
                404 to """{"statusCode":404,"message":"Not Found"}"""
            call.path.endsWith("/push/subscriptions") -> {
                val minted = if (secrets.containsKey(id)) "" else ""","deviceSecret":"secret-of-$id""""
                secrets.putIfAbsent(id, "secret-of-$id")
                200 to """{"subscriptionId":"s","status":"ACTIVE"$minted}"""
            }
            call.path.contains("/push/") || call.path.contains("/in-app/") ->
                if (!devicesAreRefused && call.secret != null && call.secret == secrets[id]) {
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
