package com.mozhi.reader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.view.Gravity
import android.widget.TextView

/** Keep a visible task while the former process releases Room and DataStore.
 * A background alarm cannot reliably launch an activity on recent Android versions. */
class RestoreRestartActivity : Activity() {
    private var requested = false
    private var released = false
    private var launched = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(TextView(this).apply {
            gravity = Gravity.CENTER
            setText(R.string.restore_reopening)
        })
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (!requested) {
            requested = true
            @Suppress("DEPRECATION")
            val owner = intent.getParcelableExtra<Messenger>(OWNER)
            if (owner == null) released = true else try {
                owner.binder.linkToDeath({ runOnUiThread {
                    released = true
                    reopenIfReady()
                } }, 0)
                owner.send(Message.obtain().apply {
                    replyTo = Messenger(Handler(Looper.getMainLooper()) {
                        finishAndRemoveTask()
                        true
                    })
                })
            } catch (_: RemoteException) {
                released = true
            }
        }
        reopenIfReady()
    }

    private fun reopenIfReady() {
        if (!released || launched || isFinishing || isDestroyed || !hasWindowFocus()) return
        launched = true
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finishAndRemoveTask()
    }

    companion object {
        private const val OWNER = "restart-owner"
        fun start(context: Context, beforeExit: () -> Boolean = { true }) {
            val owner = Messenger(Handler(Looper.getMainLooper()) { message ->
                if (beforeExit()) Process.killProcess(Process.myPid())
                else runCatching { message.replyTo.send(Message.obtain()) }
                true
            })
            context.startActivity(Intent(context, RestoreRestartActivity::class.java)
                .putExtra(OWNER, owner).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }
    }
}
