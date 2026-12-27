package io.spiralhouse.cycletime.cli.bridge

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

/** No connection was made, so the server has certainly not seen the request. */
class NotSent(cause: IOException) : IOException("Could not connect to the CycleTime server", cause)

/** The request left this process and no complete answer came back. */
class ResultUnknown(cause: IOException?) : IOException("The CycleTime server did not finish answering", cause)

data class HttpReply(val status: Int, val headers: Map<String, String>, val body: String)

/**
 * One request on one connection to 127.0.0.1.
 *
 * Written out by hand because the bridge must know whether a failed request can have reached
 * the server, which pooling clients do not say: they may reuse a dead connection or retry on
 * their own. It also never goes near a proxy.
 */
object LoopbackHttp {
    private const val CONNECT_TIMEOUT_MILLIS = 2_000

    fun post(
        port: Int,
        path: String,
        headers: Map<String, String>,
        body: String,
        timeoutMillis: Int
    ): HttpReply = request("POST", port, path, headers, body.toByteArray(), timeoutMillis)

    fun request(
        method: String,
        port: Int,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
        timeoutMillis: Int
    ): HttpReply {
        Socket(Proxy.NO_PROXY).use { socket ->
            try {
                socket.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MILLIS)
            } catch (e: IOException) {
                throw NotSent(e)
            }
            try {
                socket.soTimeout = timeoutMillis
                val head = StringBuilder("$method $path HTTP/1.1\r\n")
                    .append("Host: 127.0.0.1:$port\r\n")
                    .append("Connection: close\r\n")
                    .append("Content-Length: ${body.size}\r\n")
                headers.forEach { (name, value) ->
                    require('\r' !in value && '\n' !in value) { "Bad header value for $name" }
                    head.append("$name: $value\r\n")
                }
                head.append("\r\n")
                val out = socket.getOutputStream()
                out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
                out.write(body)
                out.flush()
                return read(socket)
            } catch (e: ResultUnknown) {
                throw e
            } catch (e: IOException) {
                throw ResultUnknown(e)
            }
        }
    }

    private fun read(socket: Socket): HttpReply {
        val input = socket.getInputStream().buffered()
        fun line(): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                if (next < 0) throw ResultUnknown(null)
                if (next == '\n'.code) return bytes.toString(Charsets.ISO_8859_1).removeSuffix("\r")
                bytes.write(next)
            }
        }

        val status = line().split(' ').getOrNull(1)?.toIntOrNull() ?: throw ResultUnknown(null)
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            headers[header.substringBefore(':').trim().lowercase()] = header.substringAfter(':').trim()
        }

        fun exactly(count: Int): ByteArray {
            val bytes = input.readNBytes(count)
            if (bytes.size != count) throw ResultUnknown(null)
            return bytes
        }

        val length = headers["content-length"]?.toIntOrNull()
        val content = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> {
                val all = ByteArrayOutputStream()
                while (true) {
                    val size = line().substringBefore(';').trim().toIntOrNull(16) ?: throw ResultUnknown(null)
                    if (size == 0) break
                    all.write(exactly(size))
                    line()
                }
                all.toByteArray()
            }
            status == 204 || status == 304 -> ByteArray(0)
            length != null -> exactly(length)
            else -> input.readAllBytes()
        }
        return HttpReply(status, headers, content.toString(Charsets.UTF_8))
    }
}
