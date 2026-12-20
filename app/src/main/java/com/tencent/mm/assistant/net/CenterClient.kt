package com.tencent.mm.assistant.net

import com.tencent.mm.assistant.util.SafeLogger
import com.tencent.mm.assistant.util.SettingsStore
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 与中控通信的 HTTP 客户端。
 *
 * 硬性要求（PRD 模块 2.4）：
 *  * 失败不弹提示，仅静默记录受控日志
 *  * 绝不阻塞无障碍服务线程 —— 网络调用走独立单线程池，JSON 序列化也在 IO 线程完成
 *  * 共享 OkHttp ConnectionPool，跨 peek / open / action 复用 TCP/TLS/HTTP2 连接
 *  * 读请求在途可取消（latest-wins），写操作绝不取消/绝不重试
 */
class CenterClient(
    private val settings: SettingsStore,
    private val logger: SafeLogger,
) {

    /**
     * 读屏/peek 与 open 与 action 分通道调度，
     * 避免 25s 的建档/补录 action 请求队头阻塞所有读屏请求。
     */
    private val ioRead: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kf-center-read").apply { isDaemon = true }
    }

    /** 主动展开面板的 open 请求独立通道，避免慢查询阻塞 2 秒一次的 peek 读屏请求。 */
    private val ioOpen: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kf-center-open").apply { isDaemon = true }
    }

    private val ioAction: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kf-center-action").apply { isDaemon = true }
    }

    /** 跨通道共享连接池，实现 TCP/TLS/HTTP2 连接复用。 */
    private val connectionPool = ConnectionPool(
        CONNECTION_POOL_MAX_IDLE,
        CONNECTION_POOL_KEEP_ALIVE_MINUTES,
        TimeUnit.MINUTES,
    )

    private val baseHttp: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val httpPeek: OkHttpClient = baseHttp.newBuilder()
        .connectTimeout(PEEK_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(PEEK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(PEEK_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(PEEK_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * 主动展开资料页查岚时 / 一键建入岚时 / 补录手机号：
     * 对齐后端 WriteTimeout，read=25s / call=30s，避免慢岚时流程被客户端提前掐断。
     */
    private val httpAction: OkHttpClient = baseHttp.newBuilder()
        .connectTimeout(ACTION_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(ACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(ACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(ACTION_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val closed = AtomicBoolean(false)

    /** 读请求通道：代次用于 latest-wins / 离屏取消，currentCall 用于立即 cancel 在途 Call。 */
    private class ReadLane {
        val generation = AtomicLong(0L)
        val currentCall = AtomicReference<Call?>(null)
    }

    private val peekLane = ReadLane()
    private val openLane = ReadLane()

    /** 所有在途 Call（含 action 写操作），供 shutdown 统一取消。 */
    private val activeCalls: MutableSet<Call> =
        Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())

    /** peek 短 TTL 内存缓存（最多 32 条，2.5 秒）。 */
    private val readCache = PeekResponseCache(READ_CACHE_MAX_ENTRIES, READ_CACHE_TTL_MS)

    // ---------------------------------------------------------------- 上报

    /**
     * 回传一次会话快照。网络异常一律吞掉，不向调用方抛异常，不弹任何提示。
     *
     * @param onResponse 仅在成功拿到可解析 2xx 响应时回调；失败/取消时为 null。
     */
    fun report(report: ReadReport, onResponse: (CenterResponse?) -> Unit) {
        if (closed.get()) {
            safeInvoke { onResponse(null) }
            return
        }
        val url = settings.centerUrl
        if (url.isBlank()) {
            logger.event("center_url_empty")
            safeInvoke { onResponse(null) }
            return
        }
        val isPeek = report.mode.equals("peek", ignoreCase = true)
        val client = if (isPeek) httpPeek else httpAction
        val executor = if (isPeek) ioRead else ioOpen
        val lane = if (isPeek) peekLane else openLane
        // latest-wins：新的 peek / open 发起时自动取消同通道上一个未完成 Call。
        val token = supersedeLane(lane)
        val cacheKey = if (isPeek) peekCacheKey(url, report) else null
        if (cacheKey != null) {
            val cached = readCache.get(cacheKey, System.currentTimeMillis())
            if (cached != null) {
                // 切回同客户：命中短 TTL 缓存，0 RTT 返回。
                deliverCached(executor, cached, onResponse)
                return
            }
        }
        post(
            executor = executor,
            client = client,
            url = url,
            bodyProvider = { report.toJson() },
            maxAttempts = MAX_ATTEMPTS,
            allowRetry = true,
            lane = lane,
            token = token,
            onResult = { body ->
                val parsed = body?.let { CenterResponse.parse(it) }
                if (parsed == null) logger.event("center_bad_response")
                if (parsed != null && cacheKey != null) {
                    readCache.put(cacheKey, parsed, System.currentTimeMillis())
                }
                safeInvoke { onResponse(parsed) }
            },
        )
    }

    // ---------------------------------------------------------------- 反馈

    /** 上报候选反馈（/feedback）。同样静默失败。 */
    fun feedback(feedback: CandidateFeedback, onDone: (Boolean) -> Unit = {}) {
        feedbackWithResponse(feedback) { resp ->
            onDone(resp != null)
        }
    }

    /**
     * 上报反馈并解析返回的 CenterResponse（供一键建入岚时 / 一键补录手机号更新面板与自动复制备注码）。
     * 写操作强制单次请求（不重试、不参与在途读取消），避免 4G 偶发慢响应触发二次重复提交。
     */
    fun feedbackWithResponse(feedback: CandidateFeedback, onResponse: (CenterResponse?) -> Unit) {
        if (closed.get()) {
            safeInvoke { onResponse(null) }
            return
        }
        val url = settings.feedbackUrl
        if (url.isBlank()) {
            logger.event("feedback_url_empty")
            safeInvoke { onResponse(null) }
            return
        }
        post(
            executor = ioAction,
            client = httpAction,
            url = url,
            bodyProvider = { feedback.toJson() },
            maxAttempts = 1,
            allowRetry = false,
            lane = null,
            token = 0L,
            onResult = { body ->
                val parsed = body?.let { CenterResponse.parse(it) }
                if (parsed == null) logger.event("feedback_bad_response")
                if (parsed != null) clearReadCache()
                safeInvoke { onResponse(parsed) }
            },
        )
    }

    // ---------------------------------------------------------------- 取消 / 缓存

    /** 立即取消当前在途的 peek / open 读 Call；绝不取消 mutation 写操作。 */
    fun cancelPendingReads() {
        cancelLane(peekLane)
        cancelLane(openLane)
    }

    /** 清空只读 peek 短 TTL 缓存（写操作成功、离屏、切换账号时调用）。 */
    fun clearReadCache() {
        readCache.clear()
    }

    // ---------------------------------------------------------------- 内部

    private fun supersedeLane(lane: ReadLane): Long {
        val token = lane.generation.incrementAndGet()
        lane.currentCall.getAndSet(null)?.cancel()
        return token
    }

    private fun cancelLane(lane: ReadLane) {
        lane.generation.incrementAndGet()
        lane.currentCall.getAndSet(null)?.cancel()
    }

    private fun isStale(lane: ReadLane?, token: Long): Boolean =
        lane != null && lane.generation.get() != token

    private fun deliverCached(
        executor: ExecutorService,
        response: CenterResponse,
        onResponse: (CenterResponse?) -> Unit,
    ) {
        if (closed.get()) {
            safeInvoke { onResponse(null) }
            return
        }
        try {
            executor.execute {
                safeInvoke { onResponse(response) }
            }
        } catch (_: RejectedExecutionException) {
            safeInvoke { onResponse(null) }
        } catch (_: Throwable) {
            safeInvoke { onResponse(null) }
        }
    }

    /**
     * POST + 最多 maxAttempts 次尝试。所有回调都在 IO 线程；调用方负责切主线程。
     * bodyProvider（toJson）在 IO 线程执行，避免占用无障碍主线程。
     */
    private fun post(
        executor: ExecutorService,
        client: OkHttpClient,
        url: String,
        bodyProvider: () -> String,
        maxAttempts: Int,
        allowRetry: Boolean,
        lane: ReadLane?,
        token: Long,
        onResult: (String?) -> Unit,
    ) {
        if (closed.get()) {
            safeInvoke { onResult(null) }
            return
        }
        val task = Runnable {
            try {
                if (closed.get() || isStale(lane, token)) {
                    safeInvoke { onResult(null) }
                    return@Runnable
                }
                val jsonBody = try {
                    bodyProvider()
                } catch (_: Throwable) {
                    null
                }
                if (jsonBody == null) {
                    logger.event("serialize_failed")
                    safeInvoke { onResult(null) }
                    return@Runnable
                }
                var attempt = 0
                while (attempt < maxAttempts) {
                    if (closed.get() || isStale(lane, token)) {
                        safeInvoke { onResult(null) }
                        return@Runnable
                    }
                    attempt++
                    val result = attemptPost(client, url, jsonBody, lane, token)
                    if (result.canceled || closed.get() || isStale(lane, token)) {
                        logger.http(url = url, code = result.code, attempt = attempt)
                        safeInvoke { onResult(null) }
                        return@Runnable
                    }
                    if (result.body != null) {
                        logger.http(url = url, code = result.code, attempt = attempt)
                        safeInvoke { onResult(result.body) }
                        return@Runnable
                    }
                    logger.http(url = url, code = result.code, attempt = attempt)
                    val canRetry = allowRetry && attempt < maxAttempts && result.retryable
                    if (!canRetry) {
                        safeInvoke { onResult(null) }
                        return@Runnable
                    }
                    try {
                        Thread.sleep(RETRY_BACKOFF_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        safeInvoke { onResult(null) }
                        return@Runnable
                    }
                    if (closed.get() || isStale(lane, token)) {
                        safeInvoke { onResult(null) }
                        return@Runnable
                    }
                }
                safeInvoke { onResult(null) }
            } catch (_: Throwable) {
                // 防御：任何异常都不得冒泡到无障碍服务，且保证回调恰好一次。
                safeInvoke { onResult(null) }
            }
        }
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            safeInvoke { onResult(null) }
        } catch (_: Throwable) {
            safeInvoke { onResult(null) }
        }
    }

    private class PostResult(
        val code: Int,
        val body: String?,
        val retryable: Boolean = false,
        val canceled: Boolean = false,
    )

    private fun attemptPost(
        client: OkHttpClient,
        url: String,
        jsonBody: String,
        lane: ReadLane?,
        token: Long,
    ): PostResult {
        val request = try {
            Request.Builder()
                .url(url)
                .post(jsonBody.toRequestBody(jsonMedia))
                .header("Content-Type", "application/json; charset=utf-8")
                .build()
        } catch (_: IllegalArgumentException) {
            // URL 非法（用户在设置页填错）——直接放弃，不崩溃也不重试
            return PostResult(-1, null, retryable = false, canceled = false)
        }

        val call = client.newCall(request)
        if (lane != null) {
            lane.currentCall.set(call)
            if (closed.get() || lane.generation.get() != token) {
                lane.currentCall.compareAndSet(call, null)
                call.cancel()
                return PostResult(0, null, retryable = false, canceled = true)
            }
        }
        activeCalls.add(call)
        if (closed.get()) {
            activeCalls.remove(call)
            if (lane != null) lane.currentCall.compareAndSet(call, null)
            call.cancel()
            return PostResult(0, null, retryable = false, canceled = true)
        }
        return try {
            call.execute().use { response ->
                val code = response.code
                if (!response.isSuccessful) {
                    // 非 2xx 不再当作健康成功，也不做二次 CenterResponse.parse；
                    // 4xx（除 408/429）不重试，5xx/408/429 由调用方按幂等读策略最多重试 1 次。
                    PostResult(
                        code = code,
                        body = null,
                        retryable = code == 408 || code == 429 || code >= 500,
                        canceled = false,
                    )
                } else {
                    val text = readBodyLimited(response)
                    if (text.isNullOrEmpty()) {
                        PostResult(code, null, retryable = false, canceled = false)
                    } else {
                        PostResult(code, text, retryable = false, canceled = false)
                    }
                }
            }
        } catch (_: IOException) {
            val canceled = call.isCanceled()
            PostResult(code = 0, body = null, retryable = !canceled, canceled = canceled)
        } catch (_: Exception) {
            // 防御：任何解析/协议异常都不得冒泡到无障碍服务
            PostResult(-1, null, retryable = false, canceled = false)
        } finally {
            activeCalls.remove(call)
            if (lane != null) lane.currentCall.compareAndSet(call, null)
        }
    }

    /** 流式读取响应体，超过 512KB 立即放弃，防止异常大响应 OOM。 */
    private fun readBodyLimited(response: Response): String? {
        val body = response.body ?: return null
        val contentLength = try {
            body.contentLength()
        } catch (_: Throwable) {
            -1L
        }
        if (contentLength > MAX_RESPONSE_BYTES) return null
        return try {
            val input = body.byteStream()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                if (total > MAX_RESPONSE_BYTES) return null
                out.write(buffer, 0, read)
            }
            out.toString("UTF-8").trim()
        } catch (_: Throwable) {
            null
        }
    }

    private fun peekCacheKey(url: String, report: ReadReport): String = buildString {
        // 语义键：刻意排除 ts（同一页面重复快照可命中）。
        append(url).append('\u0000')
        append(report.pageType).append('\u0000')
        append(report.title.orEmpty()).append('\u0000')
        append(report.contactWechatId.orEmpty()).append('\u0000')
        append(report.contactPhone.orEmpty()).append('\u0000')
        append(report.wechatId.orEmpty()).append('\u0000')
        append(report.selfNickname.orEmpty()).append('\u0000')
        report.recentMessages.forEach {
            append(it)
            append('\u0001')
        }
    }

    private fun safeInvoke(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            try {
                logger.event("callback_exception")
            } catch (_: Throwable) {
                // ignore
            }
        }
    }

    fun shutdown() {
        closed.set(true)
        try {
            cancelLane(peekLane)
        } catch (_: Throwable) {
            // ignore
        }
        try {
            cancelLane(openLane)
        } catch (_: Throwable) {
            // ignore
        }
        try {
            for (call in activeCalls) {
                try {
                    call.cancel()
                } catch (_: Throwable) {
                    // ignore
                }
            }
            activeCalls.clear()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            ioRead.shutdownNow()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            ioOpen.shutdownNow()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            ioAction.shutdownNow()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            connectionPool.evictAll()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            readCache.clear()
        } catch (_: Throwable) {
            // ignore
        }
    }

    private class PeekResponseCache(
        private val maxEntries: Int,
        private val ttlMs: Long,
    ) {
        private data class Entry(val response: CenterResponse, val storedAtMs: Long)

        private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

        @Synchronized
        fun get(key: String, nowMs: Long): CenterResponse? {
            val entry = entries[key] ?: return null
            val age = nowMs - entry.storedAtMs
            if (age < 0L || age > ttlMs) {
                entries.remove(key)
                return null
            }
            return entry.response
        }

        @Synchronized
        fun put(key: String, response: CenterResponse, nowMs: Long) {
            if (maxEntries <= 0) return
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                val age = nowMs - item.value.storedAtMs
                if (age < 0L || age > ttlMs) iterator.remove()
            }
            if (!entries.containsKey(key) && entries.size >= maxEntries) {
                val eldestKey = entries.keys.iterator().next()
                entries.remove(eldestKey)
            }
            entries[key] = Entry(response, nowMs)
        }

        @Synchronized
        fun clear() {
            entries.clear()
        }
    }

    companion object {
        const val TIMEOUT_SECONDS = 4L
        const val PEEK_CONNECT_TIMEOUT_SECONDS = 3L
        const val PEEK_TIMEOUT_SECONDS = 4L
        const val PEEK_WRITE_TIMEOUT_SECONDS = 4L
        const val PEEK_CALL_TIMEOUT_SECONDS = 6L
        const val ACTION_CONNECT_TIMEOUT_SECONDS = 5L
        /** action 请求 read/write 超时（与后端慢岚时路径对齐为 25s）。 */
        const val ACTION_TIMEOUT_SECONDS = 25L
        /** action 请求总调用超时（30s）。 */
        const val ACTION_CALL_TIMEOUT_SECONDS = 30L

        /** 首次 + 重试 1 次 = 2 次尝试（仅幂等读请求）。 */
        const val MAX_ATTEMPTS = 2

        /** 幂等读重试退避（毫秒）。 */
        const val RETRY_BACKOFF_MS = 200L

        /** 只读 peek 短 TTL 缓存时长（毫秒）。 */
        const val READ_CACHE_TTL_MS = 2_500L

        /** 只读 peek 缓存最大条数。 */
        const val READ_CACHE_MAX_ENTRIES = 32

        /** 单次响应体读取上限 512KB。 */
        const val MAX_RESPONSE_BYTES = 512L * 1024L

        const val CONNECTION_POOL_MAX_IDLE = 5
        const val CONNECTION_POOL_KEEP_ALIVE_MINUTES = 5L
    }
}
