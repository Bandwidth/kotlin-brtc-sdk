package com.bandwidth.rtc.signaling

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 5L
internal const val DEFAULT_OKHTTP_PING_INTERVAL_SECONDS = 60L

internal class OkHttpWebSocket(
    private val client: OkHttpClient = createClient()
) : WebSocketInterface {

    companion object {
        // Shared base client avoids allocating a fresh thread pool and connection pool per connect.
        // OkHttp reclaims idle threads naturally, so callers can disconnect() and connect() again
        // without shutting down the dispatcher or hitting RejectedExecutionException.
        internal val sharedBaseClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        internal fun createClient(
            pingIntervalSeconds: Long = DEFAULT_OKHTTP_PING_INTERVAL_SECONDS
        ): OkHttpClient = sharedBaseClient.newBuilder()
            .pingInterval(pingIntervalSeconds, TimeUnit.SECONDS)
            .build()
    }

    private var webSocket: WebSocket? = null

    // Not cleared by close(), so cancel() can still drop a socket whose close handshake hangs
    @Volatile
    private var connection: WebSocket? = null

    override fun connect(url: String, listener: WebSocketEventListener) {
        val request = Request.Builder().url(url).build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                listener.onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                listener.onMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosing(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onFailure(t, response?.code)
            }
        })
        webSocket = socket
        connection = socket
    }

    override fun send(message: String): Boolean {
        return webSocket?.send(message) ?: false
    }

    override fun close(code: Int, reason: String?) {
        webSocket?.close(code, reason)
        webSocket = null
    }

    override fun cancel() {
        connection?.cancel()
        webSocket = null
    }
}
