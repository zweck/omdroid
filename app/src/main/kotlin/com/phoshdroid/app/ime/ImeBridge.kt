package com.phoshdroid.app.ime

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.termux.x11.LorieView
import com.termux.x11.MainActivity
import com.termux.x11.input.ImeEditSink
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Ordered, memory-only IME edits to the current desktop; physical keys keep their native path. */
class ImeBridge(private val runtime: File) : ImeEditSink {
    private data class Pending(val epoch: Long, val created: Long, val frame: ByteArray)

    private val queue = ArrayBlockingQueue<Pending>(64)
    private val epoch = AtomicLong()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var client: LocalSocket? = null
    private var server: LocalServerSocket? = null
    private var worker: Thread? = null
    private val endpoint = File(runtime, "omdroid-ime-endpoint")
    private val focus = File(runtime, "omdroid-ime-focus")

    fun start() {
        check(!running)
        runtime.mkdirs()
        val name = "omdroid.ime.${Process.myUid()}.${UUID.randomUUID()}"
        val listener = LocalServerSocket(name)
        server = listener
        running = true
        endpoint.writeText(name)
        LorieView.imeEditSink = this
        worker = Thread({ serve(listener) }, "DesktopIme").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        connected = false
        if (LorieView.imeEditSink === this) LorieView.imeEditSink = null
        reset()
        runCatching { client?.close() }
        runCatching { server?.close() }
        worker?.interrupt()
        endpoint.delete()
        focus.delete()
    }

    override fun replace(before: Int, after: Int, text: String): Boolean {
        if (before !in 0..4096 || after !in 0..4096 || text.length > 8192) return false
        if (before == 0 && after == 0 && text.isEmpty()) return true
        return submit(JSONObject().put("op", "edit").put("before", before).put("after", after).put("text", text))
    }

    override fun key(androidKeyCode: Int, pressed: Boolean): Boolean =
        submit(JSONObject().put("op", "key").put("code", androidKeyCode).put("pressed", pressed))

    override fun reset() {
        epoch.incrementAndGet()
        if (queue.isNotEmpty()) android.util.Log.w("Phoshdroid", "ime: pending edits cancelled on reset")
        queue.clear()
    }

    private fun submit(command: JSONObject): Boolean {
        if (!running || !connected) {
            android.util.Log.w("Phoshdroid", "ime: edit rejected without a guest connection")
            return false
        }
        val target = runCatching { if (focus.length() in 1..256) focus.readText().trim() else "" }.getOrDefault("")
        if (target.isEmpty()) {
            android.util.Log.w("Phoshdroid", "ime: edit rejected without guest focus")
            return false
        }
        val frame = command.put("v", 1).put("focus", target).toString().toByteArray(Charsets.UTF_8)
        if (frame.size > MAX_FRAME) return false
        return queue.offer(Pending(epoch.get(), SystemClock.uptimeMillis(), frame)).also {
            if (!it) android.util.Log.w("Phoshdroid", "ime: full input queue; edit rejected")
        }
    }

    private fun rejectPending() {
        reset()
        main.post { MainActivity.getInstance()?.lorieView?.discardImeComposition() }
    }

    private fun serve(listener: LocalServerSocket) {
        while (running) {
            try {
                listener.accept().use { socket ->
                    // Abstract sockets cross the PRoot pathname boundary. Kernel credentials,
                    // not possession of the random name, restrict the endpoint to our app.
                    if (socket.peerCredentials.uid != Process.myUid()) return@use
                    client = socket
                    socket.soTimeout = 15000
                    val input = DataInputStream(socket.inputStream)
                    val output = DataOutputStream(socket.outputStream)
                    if (input.readInt() != MAGIC) return@use
                    reset()
                    connected = true
                    socket.soTimeout = 0
                    val replies = ArrayBlockingQueue<Int>(1)
                    // A blocking reader notices an idle peer's death immediately. The writer
                    // remains interruptible and does not wait for the next keystroke to reconnect.
                    val reader = Thread({
                        try {
                            while (running && client === socket) replies.put(input.readUnsignedByte())
                        } catch (_: Exception) {
                            if (client === socket) {
                                connected = false
                                if (running) {
                                    android.util.Log.w("Phoshdroid", "ime: guest disconnected; composition reset")
                                    rejectPending()
                                }
                            }
                            runCatching { socket.close() }
                        }
                    }, "DesktopImeReplies").apply { isDaemon = true; start() }
                    try {
                        while (running && connected) {
                            val pending = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                            if (pending.epoch != epoch.get()) continue
                            if (SystemClock.uptimeMillis() - pending.created > 2000) {
                                android.util.Log.w("Phoshdroid", "ime: expired queued edit discarded")
                                rejectPending()
                                continue
                            }
                            output.writeInt(pending.frame.size)
                            output.write(pending.frame)
                            output.flush()
                            val reply = replies.poll(15, TimeUnit.SECONDS) ?: throw IOException("IME reply timed out")
                            if (reply != 1) {
                                android.util.Log.w("Phoshdroid", "ime: guest rejected edit; composition reset")
                                rejectPending()
                            }
                        }
                    } finally {
                        runCatching { socket.close() }
                        reader.interrupt()
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
                if (running) {
                    android.util.Log.w("Phoshdroid", "ime: guest transport disconnected; edits were not replayed")
                    rejectPending()
                }
            } finally {
                connected = false
                client = null
                reset()
            }
        }
    }

    companion object {
        const val MAX_FRAME = 65536
        const val MAGIC = 0x4f494d31
    }
}
