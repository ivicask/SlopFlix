package com.edde746.plezy.webremote

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One HTTP request: [path] without its query, [headers] by lower-case name. */
internal class Request(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
    val remote: InetAddress,
)

/** One HTTP response: [body], or [stream] writing a body of unknown length (the connection's end closes it). */
internal class Response(
    val status: Int,
    val contentType: String,
    val body: ByteArray? = null,
    val headers: Map<String, String> = emptyMap(),
    val stream: ((OutputStream) -> Unit)? = null,
) {
    companion object {
        fun text(text: String, status: Int = 200, type: String = "text/plain; charset=utf-8") = Response(status, type, text.toByteArray())
        fun json(json: Any, status: Int = 200) = Response(status, "application/json; charset=utf-8", json.toString().toByteArray())
        fun error(status: Int, message: String) = text(message, status)
    }
}

/**
 * The diagnostic build's web remote listens with this: a minimal HTTP/1.1 server on plain sockets (no dependency), one
 * request per connection, for clients on the local network only ([isLocal]). Not a general server: no TLS, no
 * keep-alive, bodies up to [MAX_BODY].
 */
internal class HttpServer(private val handler: (Request) -> Response) {
    private var socket: ServerSocket? = null
    // All 8 threads serve at once: with a core of 2 the pool only grew once 32 requests queued, so two idle connections
    // (a browser's speculative ones, or a phone waking the page with every poll at once) stalled the page until it
    // timed out. Idle threads still end after 30 s.
    private val workers = ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, LinkedBlockingQueue(32)) { Thread(it, "web-remote-http").apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true) }

    /** Listens on the first free port of [ports]; returns it. */
    fun start(ports: IntRange): Int {
        var failure: IOException? = null
        for (port in ports) {
            try {
                val server = ServerSocket(port, 16)
                socket = server
                Thread({ accept(server) }, "web-remote-accept").apply { isDaemon = true }.start()
                return port
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: IOException("No port to listen on")
    }

    /** Stops listening; requests being served finish. */
    fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                if (server.isClosed) return
                continue
            }
            try {
                workers.execute { serve(client) }
            } catch (e: Exception) {
                // Too many requests at once: this one is dropped.
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        try {
            client.use {
                // A request arrives at once; a connection opened and left silent is let go soon.
                client.soTimeout = 5_000
                val out = client.getOutputStream()
                val response = try {
                    if (!isLocal(client.inetAddress)) {
                        Response.error(403, "Only devices on the local network may connect")
                    } else {
                        val request = read(BufferedInputStream(client.getInputStream()), client.inetAddress)
                        if (request == null) Response.error(400, "Bad request") else handler(request)
                    }
                } catch (e: Exception) {
                    Response.error(500, e.toString())
                }
                write(out, response)
            }
        } catch (e: Exception) {
            // The client went away.
        }
    }

    private fun read(input: BufferedInputStream, remote: InetAddress): Request? {
        val head = ByteArrayOutputStream()
        var matched = 0
        while (matched < 4) {
            val b = input.read()
            if (b < 0 || head.size() > MAX_HEAD) return null
            head.write(b)
            matched = if (b == END[matched].code) matched + 1 else if (b == '\r'.code) 1 else 0
        }
        val lines = head.toString("ISO-8859-1").split("\r\n").filter { it.isNotEmpty() }
        val start = lines.firstOrNull()?.split(' ') ?: return null
        if (start.size < 2) return null
        val headers = lines.drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > MAX_BODY) return null
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) return null
            read += n
        }
        val target = start[1]
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate { pair ->
            URLDecoder.decode(pair.substringBefore('='), "UTF-8") to URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
        }
        return Request(start[0].uppercase(), path, query, headers, body, remote)
    }

    private fun write(out: OutputStream, response: Response) {
        val reason = when (response.status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val head = StringBuilder("HTTP/1.1 ${response.status} $reason\r\n")
        head.append("Content-Type: ${response.contentType}\r\n")
        head.append("Connection: close\r\nX-Content-Type-Options: nosniff\r\n")
        if ("Cache-Control" !in response.headers) head.append("Cache-Control: no-store\r\n")
        response.body?.let { head.append("Content-Length: ${it.size}\r\n") }
        for ((name, value) in response.headers) head.append("$name: $value\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        response.body?.let(out::write)
        response.stream?.invoke(out)
        out.flush()
    }

    companion object {
        private const val END = "\r\n\r\n"
        private const val MAX_HEAD = 16 * 1024
        private const val MAX_BODY = 4 * 1024 * 1024

        /** A loopback, private (RFC 1918), link-local or unique-local (fc00::/7) address: the home network. */
        fun isLocal(address: InetAddress): Boolean = address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
            (address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC)
    }
}
