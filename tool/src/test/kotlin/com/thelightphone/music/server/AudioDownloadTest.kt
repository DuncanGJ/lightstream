package com.thelightphone.music.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFailsWith

private const val WITH_LENGTH = "HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: 1000000\r\n\r\n"
private const val CHUNKED = "HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nTransfer-Encoding: chunked\r\n\r\n186A0\r\n"

/** Runs on the production engine: MockEngine does not pass a dropped connection on to the reader. */
class AudioDownloadTest {
    private val http = HttpClient(OkHttp)

    /** A server that sends [head] and the first 50 000 bytes of a longer body, waits [lingerMs], then hangs up. */
    private fun cutOffServer(head: String, lingerMs: Long): String {
        val server = ServerSocket(0)
        thread {
            server.accept().use { socket ->
                socket.getInputStream().read(ByteArray(4096))
                socket.getOutputStream().apply {
                    write(head.toByteArray())
                    write(ByteArray(50_000))
                    flush()
                }
                Thread.sleep(lingerMs)
            }
        }
        return "http://127.0.0.1:${server.localPort}/"
    }

    private fun assertCutOffThrows(head: String, lingerMs: Long) = runBlocking<Unit> {
        assertFailsWith<IOException> { http.downloadAudio(cutOffServer(head, lingerMs), File.createTempFile("cut-off", ".mp3")) }
    }

    @Test
    fun `a connection that drops while the reader waits for more throws`() {
        assertCutOffThrows(WITH_LENGTH, lingerMs = 200)
        assertCutOffThrows(CHUNKED, lingerMs = 200)
    }

    @Test
    fun `a connection that drops before the reader looks throws instead of passing for a whole track`() {
        // The drop races the reader, so one try proves little.
        repeat(20) { assertCutOffThrows(WITH_LENGTH, lingerMs = 0) }
    }
}
