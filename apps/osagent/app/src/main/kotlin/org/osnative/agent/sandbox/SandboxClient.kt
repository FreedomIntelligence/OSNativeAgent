package org.osnative.agent.sandbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SandboxClient(private val context: Context) {
    fun compute(operation: String, input: String, timeoutMs: Long = 10_000): JSONObject {
        val service = AtomicReference<Messenger?>()
        val result = AtomicReference<JSONObject?>()
        val connected = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) { service.set(Messenger(binder)); connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName?) { connected.countDown(); completed.countDown() }
        }
        require(context.bindService(Intent(context, IsolatedSandboxService::class.java), connection, Context.BIND_AUTO_CREATE)) {
            "isolated sandbox service is unavailable"
        }
        try {
            require(connected.await(3, TimeUnit.SECONDS) && service.get() != null) { "isolated sandbox connection timed out" }
            val reply = Messenger(object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(message: Message) {
                    result.set(if (message.data.getBoolean("ok")) {
                        JSONObject().put("result", message.data.getString("result")).put("backend", "ANDROID_ISOLATED_PROCESS")
                    } else {
                        JSONObject().put("error", message.data.getString("error"))
                    })
                    completed.countDown()
                }
            })
            service.get()!!.send(Message.obtain(null, IsolatedSandboxService.MSG_RUN).apply {
                data = android.os.Bundle().apply { putString("operation", operation); putString("input", input) }
                replyTo = reply
            })
            require(completed.await(timeoutMs.coerceIn(1_000, 30_000), TimeUnit.MILLISECONDS)) { "isolated sandbox timed out" }
            return result.get() ?: throw IllegalStateException("isolated sandbox returned no result")
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }
}
