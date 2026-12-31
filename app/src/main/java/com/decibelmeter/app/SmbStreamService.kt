package com.decibelmeter.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import android.util.Log

/**
 * 把共享里的一个文件以**本机 HTTP 流**的形式交给别的播放器（VLC、MX Player、系统播放器等）。
 *
 * 为什么必须是前台服务：外部播放器拿到的是 `http://127.0.0.1:端口/…` 这个地址，流由本进程的
 * [SmbHttpProxy] 现场从 SMB 读出来。我们一 finish()，Activity 里的代理随之关闭，播放器下一
 * 次 seek 就会拿到连接被拒——所以这个代理必须活在一个不依赖界面的组件里，并且带通知
 * （用户随时能看到、能停）。
 *
 * 结果通过 [ResultReceiver] 回传而不是 Binder：只需要「拿到 URL 就发 Intent」这一件事，
 * 为此写一套 AIDL/回调绑定不划算；而且 URL 是异步准备好的（要先登录 SMB、起监听端口）。
 *
 * 收摊条件有三条：用户点通知里的停止、空闲超过 [IDLE_TIMEOUT_MS]、或者进程被杀。
 * 空闲判断看 [SmbHttpProxy.lastAccess]——播放器退出后不会再有请求进来。
 */
class SmbStreamService : Service() {

    companion object {
        const val EXTRA_HOST = "stream_host"
        const val EXTRA_PATH = "stream_path"
        const val EXTRA_NAME = "stream_name"
        const val EXTRA_RECEIVER = "stream_receiver"
        const val RESULT_URL = 1
        const val RESULT_ERROR = 2
        const val ACTION_STOP = "com.decibelmeter.app.STOP_STREAM"

        private const val CHANNEL_ID = "smb_stream"
        private const val NOTIFICATION_ID = 0x5354
        private const val IDLE_TIMEOUT_MS = 5 * 60 * 1000L
        private const val WATCH_INTERVAL_MS = 30 * 1000L
        private const val TAG = "SmbStream"

        /**
         * 起流服务并等 URL。[onReady] 在主线程回调：成功给 url，失败给 error（两者互斥）。
         *
         * API 26 起后台服务必须走 startForegroundService，服务自己会立刻 startForeground。
         */
        fun start(context: Context, host: String, path: String, name: String,
                  onReady: (String?, String?) -> Unit) {
            val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    val url = if (resultCode == RESULT_URL) resultData?.getString("url") else null
                    val error = if (resultCode == RESULT_ERROR) {
                        resultData?.getString("error")
                    } else {
                        null
                    }
                    onReady(url, error)
                }
            }
            val intent = Intent(context, SmbStreamService::class.java)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_PATH, path)
                    .putExtra(EXTRA_NAME, name)
                    .putExtra(EXTRA_RECEIVER, receiver)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var proxy: SmbHttpProxy? = null
    private var link: SmbLink? = null
    private var displayName = ""

    /** 当前这条流服务的是哪个文件（`主机|路径`）；换文件时要靠它判断能不能复用。 */
    private var targetKey: String? = null

    /** 有一条线程正在登录 + 起端口；此间的请求只排队，不能再起一条。 */
    private var starting = false

    /**
     * [starting] 期间又来了新的、与当前目标不同的请求：等手上这条落地后换目标。
     *
     * 只留一个：用户连续点两个文件时，只有最后一次点的才是他想要的，被顶掉的那些当场报错，
     * 不能让它悬在那里等一个永远不会来的回调。
     */
    private var pendingTarget: Triple<String, String, String>? = null
    private val pendingReceivers = ArrayList<ResultReceiver>()

    /** 每次开始建流 +1；回来的结果只对得上最新一次，过期的直接丢掉。 */
    private var generation = 0

    private val waiting = ArrayList<ResultReceiver>()

    private val idleWatch = object : Runnable {
        override fun run() {
            val current = proxy
            if (current != null &&
                    System.currentTimeMillis() - current.lastAccess > IDLE_TIMEOUT_MS) {
                Log.i(TAG, "空闲超时，收掉流服务")
                stopSelf()
                return
            }
            handler.postDelayed(this, WATCH_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val path = intent.getStringExtra(EXTRA_PATH) ?: ""
        val name = intent.getStringExtra(EXTRA_NAME) ?: "stream"
        @Suppress("DEPRECATION")
        val receiver = intent.getParcelableExtra<ResultReceiver>(EXTRA_RECEIVER)
        val key = "$host|$path"

        // 已经在跑同一个文件：直接把现成地址回给调用方，别重复登录
        val running = proxy
        if (running != null && running.alive && targetKey == key) {
            startForeground(NOTIFICATION_ID, buildNotification(PLAYING))
            receiver?.send(RESULT_URL, Bundle().apply { putString("url", running.url) })
            return START_NOT_STICKY
        }

        if (starting) {
            // 上一条还在登录/起端口。放任它再起一条的话，先建好的那对 proxy/link
            // 会被后来者直接覆盖掉，既没 stop 也没 release——一个代理 socket 加一个 hub 引用。
            if (targetKey == key) {
                // 同一个文件：一起等这一条的结果
                receiver?.let { waiting.add(it) }
            } else {
                // 不同文件：只有最后一次点的才是用户想要的，之前排着的当场报错，
                // 不能让它悬在那里等一个永远不会来的回调
                supersedePending()
                pendingTarget = Triple(host, path, name)
                receiver?.let { pendingReceivers.add(it) }
            }
            return START_NOT_STICKY
        }

        // 换文件：旧的必须先收干净再建新的，否则用户拿到的是上一个片子的地址
        if (running != null) {
            dropStream()
        }
        targetKey = key
        displayName = name
        receiver?.let { waiting.add(it) }
        startStream(host, path, name)
        return START_NOT_STICKY
    }

    /** 把还在排队等「上一个目标」的调用方全部报错放掉。 */
    private fun supersedePending() {
        if (pendingReceivers.isEmpty()) {
            return
        }
        val error = getString(R.string.smb_stream_superseded)
        for (r in pendingReceivers) {
            r.send(RESULT_ERROR, Bundle().apply { putString("error", error) })
        }
        pendingReceivers.clear()
        pendingTarget = null
    }

    /** 登录 + 起端口。只在主线程上调用，前提是 [starting] 尚未置位。 */
    private fun startStream(host: String, path: String, name: String) {
        starting = true
        generation++
        val mine = generation
        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.smb_stream_preparing)))
        Thread {
            var url: String? = null
            var error: String? = null
            try {
                val acquired = SmbHub.acquire(this, host, host)
                val started = SmbHttpProxy.start(acquired, path, name)
                handler.post {
                    if (mine != generation) {
                        // 期间用户又换了目标：这条已经不该再挂到界面上，就地丢掉
                        started.stop()
                        SmbHub.release(acquired.host)
                        return@post
                    }
                    link = acquired
                    proxy = started
                    deliver(started.url, null)
                }
                return@Thread
            } catch (e: Exception) {
                error = SmbErrors.describe(this, e)
            }
            val failure = error
            handler.post {
                if (mine == generation) {
                    deliver(null, failure)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** 把结果发给这一轮排队等的所有调用方，然后收尾（失败就停服务）。 */
    private fun deliver(url: String?, error: String?) {
        starting = false
        val receivers = ArrayList(waiting)
        waiting.clear()
        val next = pendingTarget
        if (url != null) {
            if (next != null) {
                // 这条已经建好了，但用户中途要的是另一个文件：整条丢掉再建新的。
                // 等的是上一个文件的那批调用方必须当场收个结果，不然它们的「正在准备串流…」
                // 会一直挂着，既不出选择器也不报错，receiver 也就一直泄到 onDestroy。
                val superseded = getString(R.string.smb_stream_superseded)
                for (r in receivers) {
                    r.send(RESULT_ERROR, Bundle().apply { putString("error", superseded) })
                }
                pendingTarget = null
                val queued = ArrayList(pendingReceivers)
                pendingReceivers.clear()
                waiting.addAll(queued)
                dropStream()
                targetKey = "${next.first}|${next.second}"
                displayName = next.third
                startStream(next.first, next.second, next.third)
                return
            }
            startForeground(NOTIFICATION_ID, buildNotification(PLAYING))
            for (r in receivers) {
                r.send(RESULT_URL, Bundle().apply { putString("url", url) })
            }
            handler.postDelayed(idleWatch, WATCH_INTERVAL_MS)
        } else {
            for (r in receivers) {
                r.send(RESULT_ERROR, Bundle().apply { putString("error", error) })
            }
            supersedePending()
            targetKey = null
            stopSelf()
        }
    }

    /** 关掉当前这条流：代理与它占用的那条 hub 引用。 */
    private fun dropStream() {
        handler.removeCallbacks(idleWatch)
        proxy?.stop()
        proxy = null
        link?.let { SmbHub.release(it.host) }
        link = null
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        dropStream()
        // 服务没了，还在等地址的调用方必须收到一个结果，否则浏览页会一直停在「准备中」
        val error = getString(R.string.smb_stream_stopped)
        for (r in waiting + pendingReceivers) {
            r.send(RESULT_ERROR, Bundle().apply { putString("error", error) })
        }
        waiting.clear()
        pendingReceivers.clear()
        pendingTarget = null
        targetKey = null
        starting = false
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // 低优先级：这是一条「还能不能播」的说明，不该在状态栏上抢眼
            val channel = NotificationChannel(CHANNEL_ID,
                    getString(R.string.smb_stream_channel), NotificationManager.IMPORTANCE_LOW)
            manager.createNotificationChannel(channel)
        }
        val stop = PendingIntent.getService(this, 0,
                Intent(this, SmbStreamService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
                .setContentTitle(displayName)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_headset)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null,
                        getString(R.string.smb_stream_stop), stop).build())
                .build()
    }

    private val PLAYING: String
        get() = getString(R.string.smb_stream_playing, displayName)
}
