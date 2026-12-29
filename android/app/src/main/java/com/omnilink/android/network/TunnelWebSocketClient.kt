package com.omnilink.android.network

import android.os.Build
import com.omnilink.android.crypto.CryptoEngine
import kotlin.math.min
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class TunnelWebSocketClient(
    private val relayUrl: String,
    private val roomId: String,
    private val hostPubHex: String,
    private val authTokenHex: String,
    private val onOutputReceived: (termId: Int, text: String) -> Unit,
    private val onStatusChanged: (String) -> Unit,
    private val onTerminalClosed: (termId: Int) -> Unit = {},
    private val onTerminalResized: (termId: Int, cols: Int, rows: Int) -> Unit = { _, _, _ -> },
    private val onStats: (json: String) -> Unit = {}
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    @Volatile
    private var crypto = CryptoEngine()
    private var isPaired = false
    private var isManualDisconnect = false
    private val clientScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

    private var reconnectJob: kotlinx.coroutines.Job? = null

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        reconnectJob = clientScope.launch {
            delay(2000)
            if (!isManualDisconnect) connect()
        }
    }

    @Synchronized
    fun connect() {
        isManualDisconnect = false
        isPaired = false
        crypto = CryptoEngine()
        pendingUtf8Map.clear()
        reconnectJob?.cancel()
        // Drop any previous socket so its late callbacks can't spawn a second reconnect loop.
        webSocket?.cancel()
        webSocket = null
        onStatusChanged("Connecting to relay...")
        val base = relayUrl.trimEnd('/')
        val endpoint = if (base.endsWith("/v1/tunnel")) base else "$base/v1/tunnel"
        val url = "$endpoint?room=$roomId&role=client"
        val request = Request.Builder().url(url).build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            private fun isStale(ws: WebSocket) = ws !== webSocket

            override fun onOpen(ws: WebSocket, response: Response) {
                if (isStale(ws)) return
                android.util.Log.i("OmniLink", "WebSocket onOpen")
                isPaired = false
                crypto = CryptoEngine()
                onStatusChanged("Relay connected. Waiting for PC pairing...")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (isStale(ws)) return
                android.util.Log.i("OmniLink", "WebSocket onMessage text: $text")
                if (text == "OMNILINK_PEER_CONNECTED") {
                    onStatusChanged("Host PC connected. Performing E2EE handshake & Proof...")
                    isPaired = false
                    crypto = CryptoEngine()
                    sendHandshakeInit(ws)
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (isStale(ws)) return
                android.util.Log.i("OmniLink", "WebSocket onMessage bytes: size=${bytes.size}")
                handleIncomingBytes(bytes.toByteArray())
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                android.util.Log.i("OmniLink", "WebSocket onClosed: $code $reason")
                if (isStale(ws)) return
                isPaired = false
                if (!isManualDisconnect) {
                    onStatusChanged("Disconnected. Reconnecting...")
                    scheduleReconnect()
                } else {
                    onStatusChanged("Disconnected")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                android.util.Log.e("OmniLink", "WebSocket onFailure: ${t.message}", t)
                if (isStale(ws)) return
                isPaired = false
                if (!isManualDisconnect) {
                    onStatusChanged("Connection lost. Reconnecting...")
                    scheduleReconnect()
                } else {
                    onStatusChanged("Connection error: ${t.message}")
                }
            }
        })
    }

    private fun sendHandshakeInit(ws: WebSocket) {
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".toByteArray(Charsets.UTF_8)
        val authTokenBytes = hexStringToByteArray(authTokenHex)

        // Compute HMAC-SHA256 proof of possession of the QR secret
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(authTokenBytes, "HmacSHA256"))
        mac.update(crypto.publicKeyBytes)
        mac.update(deviceName)
        val authProof = mac.doFinal()

        // Payload format: [pub (32)][proof (32)][id_len (2)][id (N)]
        val payload = ByteBuffer.allocate(32 + 32 + 2 + deviceName.size)
        payload.put(crypto.publicKeyBytes)
        payload.put(authProof)
        payload.putShort(deviceName.size.toShort())
        payload.put(deviceName)

        val frame = encodeFrame(0x01, payload.array())
        ws.send(frame.toByteString())
    }

    private val pendingUtf8Map = ConcurrentHashMap<Int, ByteArray>()

    @Synchronized
    private fun decodeUtf8Chunk(termId: Int, raw: ByteArray, offset: Int, length: Int): String {
        val existing = pendingUtf8Map[termId]
        val combined = if (existing != null && existing.isNotEmpty()) {
            val total = existing.size + length
            val arr = ByteArray(total)
            System.arraycopy(existing, 0, arr, 0, existing.size)
            System.arraycopy(raw, offset, arr, existing.size, length)
            pendingUtf8Map.remove(termId)
            arr
        } else {
            val arr = ByteArray(length)
            System.arraycopy(raw, offset, arr, 0, length)
            arr
        }

        var trailingIncomplete = 0
        val end = combined.size
        for (i in 1..min(4, end)) {
            val b = combined[end - i].toInt() and 0xFF
            if ((b and 0x80) == 0) {
                break
            } else if ((b and 0xC0) == 0xC0) {
                val expectedLen = when {
                    (b and 0xE0) == 0xC0 -> 2
                    (b and 0xF0) == 0xE0 -> 3
                    (b and 0xF8) == 0xF0 -> 4
                    else -> 1
                }
                if (i < expectedLen) {
                    trailingIncomplete = i
                }
                break
            }
        }

        return if (trailingIncomplete > 0) {
            val validLen = end - trailingIncomplete
            val leftover = ByteArray(trailingIncomplete)
            System.arraycopy(combined, validLen, leftover, 0, trailingIncomplete)
            pendingUtf8Map[termId] = leftover
            String(combined, 0, validLen, Charsets.UTF_8)
        } else {
            String(combined, Charsets.UTF_8)
        }
    }

    private fun handleIncomingBytes(raw: ByteArray) {
        // Handshake Response is [type: 0x02][len: 4][hostPub: 32][status: 1]
        if (raw.size >= 5 && raw[0] == 0x02.toByte()) {
            val status = raw[raw.size - 1].toInt()
            if (status != 0) {
                onStatusChanged("🛑 Authentication Failed! PC rejected connection.")
                disconnect()
                return
            }

            if (raw.size < 5 + 32 + 1) {
                onStatusChanged("🛑 Malformed handshake from PC. Reconnecting...")
                webSocket?.cancel()
                return
            }
            val hostEphemeral = ByteArray(32)
            System.arraycopy(raw, 5, hostEphemeral, 0, 32)
            try {
                // The static key comes from the QR, never from the network: that's what stops
                // the relay (or anyone in the middle) from posing as the PC.
                crypto.completeHandshake(
                    hexStringToByteArray(hostPubHex),
                    hostEphemeral,
                    hexStringToByteArray(authTokenHex)
                )
            } catch (e: Exception) {
                android.util.Log.e("OmniLink", "Handshake rejected: ${e.message}")
                onStatusChanged("🛑 Handshake failed. Reconnecting...")
                webSocket?.cancel()
                return
            }
            isPaired = true
            android.util.Log.i("OmniLink", "Handshake completed! isPaired=true")
            onStatusChanged("🔒 Connected & Encrypted (E2EE Active)")
            return
        }

        if (!isPaired) {
            android.util.Log.w("OmniLink", "Ignoring frame while !isPaired, size=${raw.size}")
            return
        }

        // Decrypt payload
        try {
            val plaintext = crypto.decrypt(raw)
            android.util.Log.i("OmniLink", "Decrypted frame, size=${plaintext.size}")
            if (plaintext.size >= 5) {
                val frameType = plaintext[0].toInt()
                val len = ByteBuffer.wrap(plaintext, 1, 4).int
                val payload = ByteArray(len)
                System.arraycopy(plaintext, 5, payload, 0, len)

                android.util.Log.i("OmniLink", "FrameType=0x${Integer.toHexString(frameType)}, payloadLen=$len")
                when (frameType) {
                    0x04 -> { // TerminalOutput
                        if (payload.size >= 4) {
                            val termId = ByteBuffer.wrap(payload, 0, 4).int
                            val text = decodeUtf8Chunk(termId, payload, 4, payload.size - 4)
                            onOutputReceived(termId, text)
                        } else {
                            val text = decodeUtf8Chunk(0, payload, 0, payload.size)
                            android.util.Log.i("OmniLink", "TerminalOutput legacy, len=${text.length}")
                            onOutputReceived(0, text)
                        }
                    }
                    0x05 -> { // Resize: the PC changed a terminal's size and replays it next
                        if (payload.size >= 8) {
                            val b = ByteBuffer.wrap(payload)
                            onTerminalResized(b.int, b.short.toInt() and 0xFFFF, b.short.toInt() and 0xFFFF)
                        }
                    }
                    0x0D -> onStats(String(payload, Charsets.UTF_8))
                    0x06 -> { // Ping
                        val pong = encodeFrame(0x07, payload)
                        sendEncrypted(pong)
                    }
                    0x0A -> { // CloseTerminal: the shell on the PC exited
                        if (payload.size >= 4) {
                            onTerminalClosed(ByteBuffer.wrap(payload, 0, 4).int)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("OmniLink", "Decryption error: ${e.message}", e)
            // The host can't accept a new handshake mid-session, and a frame that fails
            // authentication means the stream can't be trusted anyway: drop the socket and
            // let the reconnect loop pair from scratch.
            onStatusChanged("Secure channel error. Reconnecting...")
            isPaired = false
            webSocket?.cancel()
        }
    }

    fun sendInput(input: String, termId: Int = 0) {
        if (!isPaired) {
            android.util.Log.w("OmniLink", "sendInput called but !isPaired")
            return
        }
        val textBytes = input.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(4 + textBytes.size)
        buf.putInt(termId)
        buf.put(textBytes)
        val frame = encodeFrame(0x03, buf.array()) // TerminalInput
        android.util.Log.i("OmniLink", "sendInput termId=$termId, chars=${textBytes.size}")
        sendEncrypted(frame)
    }

    fun spawnTerminal(termId: Int, shell: String = "") {
        if (!isPaired) return
        val sBytes = shell.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(4 + 2 + sBytes.size)
        buf.putInt(termId)
        buf.putShort(sBytes.size.toShort())
        buf.put(sBytes)
        val frame = encodeFrame(0x09, buf.array()) // SpawnTerminal
        sendEncrypted(frame)
    }

    fun closeTerminal(termId: Int) {
        if (!isPaired) return
        val buf = ByteBuffer.allocate(4)
        buf.putInt(termId)
        val frame = encodeFrame(0x0A, buf.array()) // CloseTerminal
        sendEncrypted(frame)
    }

    /** Empties the line being edited on the PC; the PC knows which keys the program needs. */
    fun clearInput(termId: Int) {
        if (!isPaired) return
        sendEncrypted(encodeFrame(0x0B, ByteBuffer.allocate(4).putInt(termId).array()))
    }

    fun subscribeStats(on: Boolean) {
        if (!isPaired) return
        sendEncrypted(encodeFrame(0x0C, byteArrayOf(if (on) 1 else 0)))
    }

    fun sendResize(cols: Int, rows: Int, termId: Int = 0) {
        if (!isPaired) return
        val buf = ByteBuffer.allocate(4 + 2 + 2)
        buf.putInt(termId)
        buf.putShort(cols.toShort())
        buf.putShort(rows.toShort())
        val frame = encodeFrame(0x05, buf.array()) // Resize
        sendEncrypted(frame)
    }

    private fun sendEncrypted(frame: ByteArray) {
        val ws = webSocket ?: return
        try {
            val encrypted = crypto.encrypt(frame)
            ws.send(encrypted.toByteString())
        } catch (e: Exception) {
            // Error handling
        }
    }

    private fun encodeFrame(type: Int, payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(1 + 4 + payload.size)
        out.put(type.toByte())
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    /** Called when the phone switches networks: the old socket is bound to the dead route. */
    fun onNetworkChanged() {
        if (isManualDisconnect) return
        android.util.Log.i("OmniLink", "Network changed, reconnecting immediately")
        connect()
    }

    fun disconnect() {
        isManualDisconnect = true
        reconnectJob?.cancel()
        val frame = encodeFrame(0x08, "User closed session".toByteArray(Charsets.UTF_8))
        try {
            sendEncrypted(frame)
        } catch (_: Exception) {}
        webSocket?.close(1000, "Disconnect requested")
        webSocket = null
        isPaired = false
        pendingUtf8Map.clear()
        onStatusChanged("Disconnected")
    }

    private fun hexStringToByteArray(s: String): ByteArray {
        val len = s.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((Character.digit(s[i], 16) shl 4) + Character.digit(s[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }
}
