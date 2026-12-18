package app.hermes.hands

import android.app.Application
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsInstallUploadServerTest {
    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun rawRequest(
        server: HandsHttpServer,
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
        declaredLength: Int = body.size,
    ): Pair<Int, JSONObject> {
        Socket("127.0.0.1", server.localPort).use { socket ->
            socket.soTimeout = 5_000
            val headerBlock = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${server.localPort}\r\n")
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                append("Content-Length: $declaredLength\r\n")
                append("\r\n")
            }
            socket.getOutputStream().apply {
                write(headerBlock.toByteArray(Charsets.US_ASCII))
                if (body.isNotEmpty()) write(body)
                flush()
            }
            val raw = ByteArrayOutputStream().also { out ->
                val buf = ByteArray(4096)
                val input = socket.getInputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }.toString(Charsets.UTF_8.name())
            val statusCode = raw.substringBefore("\r\n").split(' ')[1].toInt()
            val bodyJson = JSONObject(raw.substringAfter("\r\n\r\n"))
            return statusCode to bodyJson
        }
    }

    @Test fun streamingUploadRouteStreamsBinaryOver384KbWhileCommandsStayCapped() {
        var receivedBytes = ByteArray(0)
        var receivedFilename = ""
        val server = HandsHttpServer(
            authenticate = { if (it == "good-token") ClientTokens.Client("c1", "Host") else null },
            status = { JSONObject().put("ok", true) },
            command = { _, _ -> JSONObject().put("ok", true) },
            port = 0,
            uploadInstall = { _, headers, input, length ->
                receivedFilename = headers["x-hands-filename"].orEmpty()
                val out = ByteArrayOutputStream()
                var remaining = length
                val buf = ByteArray(8192)
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
                receivedBytes = out.toByteArray()
                JSONObject().put("ok", true).put(
                    "result",
                    JSONObject()
                        .put("upload_id", "11111111-1111-1111-1111-111111111111")
                        .put("bytes", receivedBytes.size)
                        .put("sha256", sha256(receivedBytes)),
                )
            },
        )
        server.start()
        try {
            // 500 KiB exceeds the 384 KiB /v1/commands cap but succeeds on /v1/install/upload.
            val payload = ByteArray(500 * 1024) { (it % 251).toByte() }
            val (code, json) = rawRequest(
                server,
                "POST",
                "/v1/install/upload",
                mapOf(
                    "Authorization" to "Bearer good-token",
                    "Content-Type" to "application/octet-stream",
                    "X-Hands-Filename" to "big-app.apk",
                    "X-Hands-Sha256" to sha256(payload),
                ),
                payload,
            )
            assertEquals(200, code)
            assertTrue(json.getBoolean("ok"))
            assertEquals("big-app.apk", receivedFilename)
            assertEquals(payload.size, receivedBytes.size)
            assertEquals(sha256(payload), json.getJSONObject("result").getString("sha256"))

            // Missing auth must still return 401.
            val (unauthCode, _) = rawRequest(
                server,
                "POST",
                "/v1/install/upload",
                mapOf("Content-Type" to "application/octet-stream"),
                ByteArray(16),
            )
            assertEquals(401, unauthCode)

            // Browser Origin must still be rejected with 403.
            val (originCode, _) = rawRequest(
                server,
                "POST",
                "/v1/install/upload",
                mapOf(
                    "Authorization" to "Bearer good-token",
                    "Content-Type" to "application/octet-stream",
                    "Origin" to "https://evil.example",
                ),
                ByteArray(16),
            )
            assertEquals(403, originCode)

            // /v1/commands remains strictly capped at 393,216 bytes.
            val (cmdCode, _) = rawRequest(
                server,
                "POST",
                "/v1/commands",
                mapOf(
                    "Authorization" to "Bearer good-token",
                    "Content-Type" to "application/json",
                ),
                ByteArray(0),
                declaredLength = 400_000,
            )
            assertEquals(400, cmdCode)
        } finally {
            server.close()
        }
    }
}
