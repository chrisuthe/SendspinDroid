package com.sendspindroid.sendspin.transport

import com.sendspindroid.shared.log.Log
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Base class for WebSocket-based SendSpin transports using Ktor.
 *
 * Encapsulates the shared connection lifecycle, channel management, send/receive loops,
 * and close logic. Subclasses provide only the transport-specific setup:
 * - [WebSocketTransport]: direct `ws://host:port/path` for local network
 *
 * ## Thread Safety
 * This class is thread-safe. All state changes are atomic, and Ktor handles
 * WebSocket coroutines internally.
 *
 * @param tag Log tag for this transport instance
 * @param httpClient Ktor HttpClient configured for WebSocket connections
 */
@OptIn(ExperimentalAtomicApi::class)
abstract class BaseWebSocketTransport(
    protected val tag: String,
    protected val httpClient: HttpClient
) : SendSpinTransport {

    companion object {
        /** A goodbye is best-effort; a wedged socket must not stall the close. */
        private const val FLUSH_TIMEOUT_MS = 500L

        /**
         * Create a default Ktor HttpClient configured for WebSocket connections.
         *
         * Delegates to the platform-specific [createWebSocketHttpClient] so the
         * ping interval is applied on the actual engine (OkHttp on Android),
         * not via Ktor's `install(WebSockets) { pingIntervalMillis = ... }` —
         * the OkHttp engine silently ignores the latter.
         */
        fun createDefaultClient(
            pingIntervalSeconds: Long = 30,
            connectTimeoutMs: Long = 5000
        ): HttpClient = createWebSocketHttpClient(pingIntervalSeconds, connectTimeoutMs)
    }

    private val _state = AtomicReference(TransportState.Disconnected)
    override val state: TransportState get() = _state.load()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectionJob: Job? = null
    private var listener: SendSpinTransport.Listener? = null

    // Channel for outgoing messages (text or binary)
    private var outgoingChannel: Channel<OutgoingMessage>? = null

    // Held so closeAfterFlush can wait for the queue to drain. The sender is a
    // child of connectionJob, so cancelling that kills it mid-queue.
    private var senderJob: Job? = null

    private sealed class OutgoingMessage {
        data class Text(val text: String) : OutgoingMessage()
        class Binary(val bytes: ByteArray, val beforeWrite: (() -> Unit)? = null) : OutgoingMessage()
    }

    // ------------------------------------------------------------------
    // Abstract hooks for subclasses
    // ------------------------------------------------------------------

    /**
     * Return the WebSocket URL to connect to (e.g., "ws://192.168.1.100:8927/sendspin"
     * or "wss://proxy.example.com/sendspin").
     */
    protected abstract fun buildWebSocketUrl(): String

    /**
     * Optional hook to customise the HTTP upgrade request (e.g., add auth headers).
     * Default implementation does nothing.
     */
    protected open fun configureRequest(builder: HttpRequestBuilder) {
        // No-op by default
    }

    /**
     * Check if an error is likely temporary (network glitch) vs. permanent (config error
     * or a leaked programming bug). Subclasses may override to add transport-specific
     * checks (e.g., auth errors).
     *
     * Defaults to NOT recoverable for unknown errors. Historically this defaulted to
     * true, which meant a `RuntimeException` leaking through (NPE, parser bug, etc.)
     * would trigger infinite reconnect loops against a server that was already fine.
     * Erring on "give up" for unknowns lets the UI surface the failure and keeps a
     * misbehaving client from pinging forever.
     */
    protected open fun isRecoverableError(t: Throwable): Boolean {
        val cause = t.cause ?: t
        val message = t.message?.lowercase() ?: ""
        val causeName = cause::class.simpleName?.lowercase() ?: ""

        return when {
            // Network errors that might resolve themselves
            causeName.contains("socketexception") -> true
            causeName.contains("eofexception") -> true
            causeName.contains("sockettimeoutexception") -> true
            causeName.contains("timeoutexception") -> true
            message.contains("reset") -> true
            message.contains("abort") -> true
            message.contains("broken pipe") -> true
            message.contains("connection closed") -> true
            message.contains("timeout") -> true

            // Configuration errors that won't fix themselves
            causeName.contains("unknownhostexception") -> false
            causeName.contains("sslhandshakeexception") -> false
            causeName.contains("connectexception") -> false
            causeName.contains("noroutetohostexception") -> false
            message.contains("refused") -> false
            message.contains("unknown host") -> false
            message.contains("no route") -> false

            else -> {
                Log.d(tag, "isRecoverableError: unrecognized throwable $causeName msg='$message' -> treating as unrecoverable")
                false
            }
        }
    }

    // ------------------------------------------------------------------
    // SendSpinTransport implementation
    // ------------------------------------------------------------------

    override fun setListener(listener: SendSpinTransport.Listener?) {
        this.listener = listener
    }

    override fun connect() {
        if (!_state.compareAndSet(TransportState.Disconnected, TransportState.Connecting) &&
            !_state.compareAndSet(TransportState.Failed, TransportState.Connecting) &&
            !_state.compareAndSet(TransportState.Closed, TransportState.Connecting)) {
            Log.w(tag, "Cannot connect: already ${state}")
            return
        }

        val wsUrl = buildWebSocketUrl()
        Log.d(tag, "Connecting to: $wsUrl")

        val sendChannel = Channel<OutgoingMessage>(Channel.BUFFERED)
        outgoingChannel = sendChannel

        connectionJob = scope.launch {
            try {
                httpClient.webSocket(
                    urlString = wsUrl,
                    request = { configureRequest(this) }
                ) {
                    Log.d(tag, "WebSocket connected")
                    _state.store(TransportState.Connected)
                    listener?.onConnected()

                    // Launch sender coroutine
                    val sender = launch {
                        try {
                            for (msg in sendChannel) {
                                when (msg) {
                                    is OutgoingMessage.Text -> send(Frame.Text(msg.text))
                                    is OutgoingMessage.Binary -> {
                                        msg.beforeWrite?.invoke()
                                        send(Frame.Binary(true, msg.bytes))
                                    }
                                }
                            }
                        } catch (_: ClosedSendChannelException) {
                            // Channel closed, normal shutdown
                        } catch (_: CancellationException) {
                            // Coroutine cancelled
                        }
                    }
                    senderJob = sender

                    // Receive loop
                    try {
                        for (frame in incoming) {
                            when (frame) {
                                is Frame.Text -> {
                                    // Keep the raw bytes: the Noise prologue is
                                    // built from the exact bytes of server/init
                                    // as received, and readText() alone throws
                                    // them away. Decoding from the same array
                                    // rather than calling readText() means the
                                    // String and the bytes cannot disagree.
                                    val raw = frame.data
                                    val txt = raw.decodeToString()
                                    listener?.onMessage(txt, raw)
                                }
                                is Frame.Binary -> listener?.onMessage(frame.readBytes())
                                is Frame.Close -> {
                                    val reason = closeReason.await()
                                    val code = reason?.code?.toInt() ?: 1000
                                    val msg = reason?.message ?: ""
                                    Log.d(tag, "WebSocket closing: $code $msg")
                                    listener?.onClosing(code, msg)
                                }
                                else -> { /* Ping/Pong handled by Ktor */ }
                            }
                        }
                    } catch (_: CancellationException) {
                        // Normal cancellation during close
                    }

                    sender.cancel()

                    // Session ended normally
                    val reason = closeReason.await()
                    val code = reason?.code?.toInt() ?: 1000
                    val msg = reason?.message ?: ""
                    Log.d(tag, "WebSocket closed: $code $msg")
                    reportClosed(code, msg)
                }
            } catch (e: CancellationException) {
                // Intentional close via destroy()/close()
                Log.d(tag, "WebSocket cancelled")
            } catch (e: Exception) {
                Log.e(tag, "WebSocket failure: ${e.message}")
                if (endConnection(TransportState.Failed)) {
                    listener?.onFailure(e, isRecoverableError(e))
                }
            } finally {
                sendChannel.close()
                outgoingChannel = null
            }
        }
    }

    override fun send(text: String): Boolean {
        if (!isConnected) {
            Log.w(tag, "Cannot send text: not connected (state=$state)")
            return false
        }
        val channel = outgoingChannel ?: return false
        return channel.trySend(OutgoingMessage.Text(text)).isSuccess
    }

    override fun send(bytes: ByteArray): Boolean {
        if (!isConnected) {
            Log.w(tag, "Cannot send bytes: not connected (state=$state)")
            return false
        }
        val channel = outgoingChannel ?: return false
        return channel.trySend(OutgoingMessage.Binary(bytes)).isSuccess
    }

    override fun send(bytes: ByteArray, beforeWrite: () -> Unit): Boolean {
        if (!isConnected) {
            Log.w(tag, "Cannot send bytes: not connected (state=$state)")
            return false
        }
        val channel = outgoingChannel ?: return false
        return channel.trySend(OutgoingMessage.Binary(bytes, beforeWrite)).isSuccess
    }

    override fun close(code: Int, reason: String) {
        Log.d(tag, "Closing WebSocket: code=$code reason=$reason")
        outgoingChannel?.close()
        connectionJob?.cancel()
        connectionJob = null
        reportClosed(code, reason)
    }

    /**
     * Leave the live state for [terminal]. True for the first caller only, so
     * a local close racing a remote close or a failure is reported once.
     */
    private fun endConnection(terminal: TransportState): Boolean =
        _state.compareAndSet(TransportState.Connected, terminal) ||
            _state.compareAndSet(TransportState.Connecting, terminal)

    private fun reportClosed(code: Int, reason: String) {
        if (endConnection(TransportState.Closed)) listener?.onClosed(code, reason)
    }

    /**
     * Closing the channel stops new sends but leaves what is already buffered
     * deliverable, so the sender's `for (msg in channel)` loop drains and then
     * completes on its own. Waiting for that completion before cancelling is
     * the whole difference from [close], which cancels the sender's parent and
     * takes the queue down with it.
     *
     * Bounded: a wedged socket must not hold the close open indefinitely, and a
     * goodbye is best-effort by nature.
     */
    override fun closeAfterFlush(code: Int, reason: String, onFlushed: () -> Unit) {
        Log.d(tag, "Closing WebSocket after flush: code=$code reason=$reason")
        val sender = senderJob
        outgoingChannel?.close()
        if (sender == null) {
            close(code, reason)
            onFlushed()
            return
        }
        scope.launch {
            val drained = withTimeoutOrNull(FLUSH_TIMEOUT_MS) { sender.join() } != null
            if (!drained) Log.w(tag, "Outgoing queue did not drain in ${FLUSH_TIMEOUT_MS}ms")
            close(code, reason)
            onFlushed()
        }
    }

    override fun destroy() {
        close(1000, "Transport destroyed")
        _state.store(TransportState.Closed)
        httpClient.close()
    }
}
