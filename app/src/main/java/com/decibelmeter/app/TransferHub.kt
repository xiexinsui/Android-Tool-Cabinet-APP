package com.decibelmeter.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 进程级传输队列。
 *
 * 为什么从 Activity 里搬出来：原来任务表挂在浏览页上，`onDestroy` 会取消所有任务并归还连接——
 * 下 1.7 GB 的电影期间不能退出页面。现在任务活在进程级单例里，配合 [SmbTransferService]
 * 的前台通知，页面退出之后照样传；页面再进来时从 [views] 里读到同一份进度。
 *
 * 连接的寿命也在这里管：每个有活跃任务的机器被「钉」一次（[SmbHub] 引用计数 +1），
 * 全部任务结束才放开。这样 Activity 退出只会减少它自己那一份，不会把正在用的连接关掉。
 *
 * 线程模型：任务表与状态只在主线程改（进度回调也 post 回主线程），后台线程只跑实际的 IO
 * 并且只读 [Job.cancel]。
 */
object TransferHub {

    /** 可续传的下载任务：失败后从「已经写了多少字节」继续。 */
    class DownloadSpec(
            val client: SmbClient,
            val path: String,
            val sink: DownloadSink,
    ) {
        /**
         * @param offset 续传起点。**只能来自任务自己记录的 doneBytes**：
         *   MediaStore 的 pending 项查不到 SIZE（未提交的条目对查询不可见），
         *   所以 sink.resumableBytes() 在公共下载目录这条路上永远是 0——真机上试出来的。
         *   每次 write 都会在返回后才上报进度，所以 doneBytes 与磁盘上的字节数是准的。
         */
        fun run(offset: Long, progress: SmbClient.Progress): Any? {
            sink.openAt(offset).use { out -> client.download(path, offset, out, progress) }
            sink.applyModified(client.lastModified(path))
            // 续传一旦错位就是坏文件：commit 之前核对一次总字节数，对不上宁可报错
            val expected = client.size(path)
            val actual = sink.size()
            if (expected > 0 && actual >= 0 && actual != expected) {
                throw java.io.IOException("续传后大小不符：期望 $expected 字节，实际 $actual 字节")
            }
            sink.commit()
            return sink
        }
    }

    class Job(
            val id: Long,
            val host: String,
            val label: String,
            val body: (SmbClient.Progress) -> Any?,
            /** 非空表示这是一条可续传的下载 */
            val download: DownloadSpec?,
            val done: (Any?) -> Unit,
            private val appContext: Context,
    ) {
        val cancel = AtomicBoolean(false)
        @Volatile var doneBytes = 0L
        @Volatile var total = -1L
        @Volatile var state = TransferState.QUEUED
        @Volatile var message: String? = null
        @Volatile var startedAt = 0L
        @Volatile var finishedAt = 0L
        @Volatile var lastPush = 0L
        @Volatile var lastPersist = 0L

        fun describe(error: Exception): String = SmbErrors.describe(appContext, error)

        /** 续传记录的键；不是下载任务时为 null。 */
        val resumeKey: String?
            get() = download?.let { "$host|${it.path}|${it.sink.token}" }

        /**
         * 把「下到哪儿了」写进存档。[force] 为 false 时按秒节流——进度回调一秒会来几十次。
         * 只在真正写完一段之后调用，存档里的字节数只会落后于磁盘，不会超前。
         */
        fun persistResume(force: Boolean) {
            val spec = download ?: return
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastPersist < PERSIST_MS) {
                return
            }
            lastPersist = now
            UnfinishedStore.put(appContext, UnfinishedDownload(
                    host = host,
                    path = spec.path,
                    token = spec.sink.token,
                    label = label,
                    doneBytes = doneBytes,
                    total = total,
                    at = System.currentTimeMillis()))
        }

        fun forgetResume() {
            val key = resumeKey ?: return
            UnfinishedStore.remove(appContext, key)
        }

        fun view(): TransferJobView {
            val end = if (finishedAt > 0) finishedAt else SystemClock.elapsedRealtime()
            val span = if (startedAt > 0) (end - startedAt).coerceAtLeast(1) else 0L
            val rate = if (span > 0 && doneBytes > 0) doneBytes * 1000 / span else 0L
            return TransferJobView(
                    id = id,
                    label = label,
                    done = doneBytes,
                    total = total,
                    state = state,
                    message = message,
                    rate = rate,
                    retryable = download != null &&
                            (state == TransferState.FAILED || state == TransferState.CANCELED),
            )
        }
    }

    private const val PROGRESS_PUSH_MS = 100L
    private const val PERSIST_MS = 1_500L
    private const val MAX_JOBS = 12

    /** 等 [linker] 把连接取回来的上限：acquire 自己带连接超时的，这里只是兜底不给它无限等。 */
    private const val LINK_WAIT_S = 60L
    private const val LINK_TIMEOUT = "连接这台机器超时"

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2)

    /**
     * 取连接专用的串行队列。
     *
     * [SmbHub.acquire] 在需要新建连接时会走名称解析与登录，在主线程调用就是
     * NetworkOnMainThreadException（它自己的注释也这么写）。以前 pin 是在 submit 里当场
     * acquire 的，失败还被 runCatching 咽掉，所以这个异常只表现为「任务莫名其妙失败」。
     */
    private val linker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "smb-link").apply { isDaemon = true }
    }

    private val jobs = LinkedHashMap<Long, Job>()
    private var nextId = 1L

    /** 钉住这台机器的任务数（只在主线程改）。 */
    private val hostPins = HashMap<String, Int>()

    /**
     * 在这台机器上**已经派出去**的 [SmbHub] acquire 次数（只在主线程改）。
     *
     * 和 [hostPins] 分开记是因为两者可以不相等：[hostPins] 按任务数记，而这里按
     * [hostLink] 里真正建出来的 future 数记——同一台机器的多个任务共用一条 future，
     * 也就只算一次 acquire。还连接时只能还这个数，还多了就把浏览页那份扣掉了。
     * acquire 失败的那次由 [dropPin] 还回去。
     */
    private val hostHeld = HashMap<String, Int>()

    /** 每台机器一条 acquire future（只在主线程改）：同机器的多个任务共用一次登录。 */
    private val hostLink = HashMap<String, Future<SmbLink>>()

    private val _views = MutableStateFlow<List<TransferJobView>>(emptyList())
    val views: StateFlow<List<TransferJobView>> = _views

    /** 队列变化时回调：前台服务用它刷新通知。 */
    @Volatile
    var onChange: (() -> Unit)? = null

    val activeCount: Int
        get() = jobs.values.count {
            it.state == TransferState.QUEUED || it.state == TransferState.RUNNING
        }

    /** 正在跑的任务的存档键：「已下载」页据此把进行中的条目从「未完成」里剔掉。主线程调用。 */
    fun runningKeys(): Set<String> = jobs.values
            .filter { it.state == TransferState.QUEUED || it.state == TransferState.RUNNING }
            .mapNotNull { it.resumeKey }
            .toSet()

    /** 普通后台动作（上传、删除、改名、新建、复制、移动…）。 */
    fun enqueue(context: Context, host: String, label: String,
                done: (Any?) -> Unit = { }, body: (SmbClient.Progress) -> Any?) {
        submit(context, Job(nextId++, host, label, body, null, done,
                context.applicationContext))
    }

    /** 可续传的下载。失败/取消后 [retry] 会从已写入的字节继续。 */
    fun enqueueDownload(context: Context, host: String, label: String, spec: DownloadSpec,
                        doneBytes: Long = 0L, done: (Any?) -> Unit = { }) {
        val job = Job(nextId++, host, label, { null }, spec, done,
                context.applicationContext)
        // 从存档里恢复的任务要接着上次的字节数往下写
        job.doneBytes = doneBytes.coerceAtLeast(0L)
        submit(context, job)
    }

    /**
     * 接着一条存档记录继续下。
     *
     * [client] 必须由调用方在**工作线程**上取好：这台机器可能早就没连接了，新建一条会走网络，
     * 而这个方法要在主线程调用（任务表只在主线程改）。真机上就是在这里主线程登录，直接吃了
     * 一个 NetworkOnMainThreadException。
     */
    fun resume(context: Context, record: UnfinishedDownload, sink: DownloadSink,
               client: SmbClient) {
        // 连点两下「继续」会让两条任务同时往一个文件里写
        if (jobs.values.any { it.resumeKey == record.key &&
                        (it.state == TransferState.QUEUED || it.state == TransferState.RUNNING) }) {
            return
        }
        enqueueDownload(context, record.host, record.label,
                DownloadSpec(client, record.path, sink), record.doneBytes)
    }

    fun cancel(id: Long) {
        jobs[id]?.cancel?.set(true)
    }

    /** 重试一条失败/取消的下载：从已落盘处继续。 */
    fun retry(context: Context, id: Long) {
        val job = jobs[id] ?: return
        if (job.download == null || job.state == TransferState.RUNNING ||
                job.state == TransferState.QUEUED) {
            return
        }
        job.cancel.set(false)
        job.state = TransferState.QUEUED
        job.message = null
        job.startedAt = 0
        job.finishedAt = 0
        val link = pin(job.host, context.applicationContext)
        SmbTransferService.ensure(context)
        publish()
        start(job, link)
    }

    /** 清掉已完成/失败/取消的记录；失败下载的半截文件也一并删掉。 */
    fun clearFinished() {
        val finished = jobs.values.filter {
            it.state == TransferState.DONE || it.state == TransferState.FAILED ||
                    it.state == TransferState.CANCELED
        }
        for (job in finished) {
            if (job.state != TransferState.DONE) {
                job.download?.sink?.discard()
                // 用户明确丢掉这条任务：存档也要一起清，否则下次启动还会冒出来
                job.forgetResume()
            }
            jobs.remove(job.id)
        }
        publish()
    }

    private fun submit(context: Context, job: Job) {
        val link = pin(job.host, context.applicationContext)
        SmbTransferService.ensure(context)
        jobs[job.id] = job
        trim()
        publish()
        start(job, link)
    }

    private fun start(job: Job, link: Future<SmbLink>) {
        pool.execute {
            // 先等到这台机器的连接真的钉住，再决定要不要动手：acquire 在需要新建连接时要走
            // 名称解析与登录，这一步必须在[linker]里做而不能在 submit 的调用线程上做。
            // 拿不到连接就让任务带着真实原因失败，而不是让它对着一条不存在的连接跑。
            var failure: String? = null
            try {
                link.get(LINK_WAIT_S, TimeUnit.SECONDS)
            } catch (e: Exception) {
                if (e is TimeoutException) {
                    // 超时不等于 acquire 失败：那条 future 还在 linker 上跑，可能稍后才连上，
                    // 引用也就算还派出去了。所以这里只让本条任务失败，不动 pin 的账——
                    // 连接真建起来了就留给后面共用它的任务，没建起来则由 unpin 归零时一并还掉。
                    main.post { finish(job, TransferState.FAILED, LINK_TIMEOUT, null) }
                    return@execute
                }
                val cause = if (e is ExecutionException) e.cause ?: e else e
                failure = if (cause is Exception) {
                    job.describe(cause)
                } else {
                    // 真有个 Error 之类的 Throwable 也要能说出个所以然，
                    // 不能让它变成一个空消息的失败
                    job.describe(java.io.IOException(cause.toString(), cause))
                }
            }
            if (failure != null) {
                main.post { dropPin(job.host, link) }
            }

            // 排队期间被取消：一个字节都不该碰。任务体是删除/改名/新建这类一次性 RPC，
            // 它们不看 Progress，所以下面这一关不拦就等于「用户明明点了取消，共享上的文件还是没了」
            if (failure == null && job.cancel.get()) {
                main.post { finish(job, TransferState.CANCELED, null, null) }
                return@execute
            }

            if (failure == null) {
                main.post {
                    if (job.state == TransferState.QUEUED) {
                        job.state = TransferState.RUNNING
                        job.startedAt = SystemClock.elapsedRealtime()
                        publish()
                    }
                }
            }

            var value: Any? = null
            if (failure == null) {
                // 开工前先落一条存档：真要在第一个字节之前被杀，也能从 0 接着下
                job.persistResume(true)
                val progress = object : SmbClient.Progress {
                    override fun isCancelled(): Boolean = job.cancel.get()

                    override fun onProgress(done: Long, total: Long) {
                        job.doneBytes = done
                        job.total = total
                        job.persistResume(false)
                        // 每 64 KB 回一次会让整页快照一秒重建几十遍；按 100 ms 推，最后一个字节必推
                        val now = SystemClock.elapsedRealtime()
                        if (now - job.lastPush < PROGRESS_PUSH_MS &&
                                (total <= 0 || done < total)) {
                            return
                        }
                        job.lastPush = now
                        main.post { publish() }
                    }
                }
                try {
                    // 下载走 DownloadSpec（起点取自任务自己记录的 doneBytes，重试时天然续传）；
                    // 其它动作就是一段普通闭包
                    value = job.download?.run(job.doneBytes, progress) ?: job.body(progress)
                } catch (e: Exception) {
                    failure = job.describe(e)
                }
            }
            val outcome = value
            val error = failure
            val cancelled = job.cancel.get()
            main.post {
                finish(job, when {
                    cancelled -> TransferState.CANCELED
                    error != null -> TransferState.FAILED
                    else -> TransferState.DONE
                }, error, outcome)
            }
        }
    }

    /**
     * 任务的唯一出口：定状态、落存档、还连接引用。只在主线程调用。
     *
     * 进度只在真正完成时才顶到 100%。**取消/失败时不能顶**：doneBytes 同时是续传起点，
     * 顶成 total 会让重试从文件末尾开始读，瞬间「完成」而文件其实只有一半
     * （真机上就是这么丢掉 700 MB 的）。
     */
    private fun finish(job: Job, state: TransferState, error: String?, outcome: Any?) {
        job.state = state
        if (state == TransferState.DONE && job.total > 0) {
            job.doneBytes = job.total
        }
        job.message = error
        job.finishedAt = SystemClock.elapsedRealtime()
        if (state == TransferState.DONE) {
            job.forgetResume()
        } else {
            // 失败/取消也记一次：这次活着的重试走 retry，下次启动走存档
            job.persistResume(true)
        }
        publish()
        unpin(job.host)
        if (state == TransferState.DONE) {
            job.done(outcome)
        }
    }

    /**
     * 钉住这台机器的连接：任务要活过发起它的页面（队列没跑完用户就退出页面是很常见的）。
     *
     * 主线程只记账并取回一条 future，真正的 acquire 在 [linker] 上做。**只有 future 建出来了
     * 才记账**：acquire 失败也记 1 的话，任务终态的 [unpin] 会去 release 一次从没拿到过的
     * 引用，把浏览页自己那份扣穿、连带关掉正在用的连接。
     */
    private fun pin(host: String, app: Context): Future<SmbLink> {
        hostPins[host] = (hostPins[host] ?: 0) + 1
        val cached = hostLink[host]
        // 上一条已经失败过的 future 不能复用：复用会让这条任务直接带着上一次的失败原因收场，
        // 而它本该自己重新登录一次。
        if (cached != null && !(cached.isDone && !cached.isCancelled &&
                        runCatching { cached.get() }.isSuccess)) {
            hostLink.remove(host)
        }
        if (hostLink.containsKey(host)) {
            return hostLink.getValue(host)
        }
        val future = linker.submit(Callable { SmbHub.acquire(app, host, host) })
        hostLink[host] = future
        // 引用数按**真正会去 acquire 的次数**记，不是按任务数：同一台机器的多个任务共用上面
        // 这一条 future，也就只算一次。按任务数记会让 unpin 多还几次，把浏览页自己那份扣穿。
        hostHeld[host] = (hostHeld[host] ?: 0) + 1
        return future
    }

    /**
     * acquire 失败：这次没拿到引用，所以把 [pin] 记的那一笔还回去，并让下次提交重新登录。
     *
     * 只在 [failed] 仍然是当前那条 future 时才清 [hostLink]——同机器的其它任务可能已经
     * 换上了新的 future，按主机名一律抹掉会把它们的账一起清掉。
     */
    private fun dropPin(host: String, failed: Future<SmbLink>) {
        if (hostLink[host] === failed) {
            hostLink.remove(host)
        }
        val left = (hostHeld[host] ?: 1) - 1
        if (left > 0) {
            hostHeld[host] = left
        } else {
            hostHeld.remove(host)
        }
    }

    /** 引用减一；归零时把这台机器上真正拿到过的那几个 hub 引用还掉。 */
    private fun unpin(host: String) {
        val refs = (hostPins[host] ?: 1) - 1
        if (refs > 0) {
            hostPins[host] = refs
            return
        }
        hostPins.remove(host)
        hostLink.remove(host)
        val held = hostHeld.remove(host) ?: 0
        repeat(held) { SmbHub.release(host) }
    }

    /** 完成的任务最多留 [MAX_JOBS] 条，超出的从最老的开始丢。 */
    private fun trim() {
        if (jobs.size <= MAX_JOBS) {
            return
        }
        val removable = jobs.values.filter {
            it.state == TransferState.DONE || it.state == TransferState.FAILED ||
                    it.state == TransferState.CANCELED
        }
        for (job in removable) {
            if (jobs.size <= MAX_JOBS) {
                break
            }
            jobs.remove(job.id)
        }
    }

    private fun publish() {
        _views.value = jobs.values.reversed().map { it.view() }
        onChange?.invoke()
    }
}
