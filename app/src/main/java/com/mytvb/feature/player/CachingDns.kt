package com.mytvb.feature.player

import com.mytvb.core.common.log.AppLog
import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 进程内 DNS 缓存，实现 [Dns]，套在底层 delegate（默认 [Dns.SYSTEM]）之前。
 *
 * 背景（issue #210：低配设备播放中周期性卡顿 + 起播慢）：极米投影/Android 6.0 上 SYSTEM
 * 解析固定 8~16s（PlaybackNet cdn_net 行 dns=16028ms，推断为系统解析器内部等 AAAA 超时），
 * 与 host 无关。旧版"到期即删 + 同步重解析"会让播放中每 TTL（300s）卡一次约 7s；起播首次
 * 解析同样撞慢，2.5s 首帧看门狗连环误判换线。
 *
 * 语义：
 * - TTL [DEFAULT_TTL_MS] ms，从写入算起（命中不续期）。
 * - 未过期：直接返回缓存（hit=memory）。
 * - 已过期且过期时长 < [MAX_STALE_MS]（24h）：不删条目，立即返回旧地址（hit=stale），同时
 *   提交后台刷新——播放不被 DNS 阻塞。刷新成功写回新值；失败保留旧条目，并在
 *   [REFRESH_RETRY_MIN_INTERVAL_MS] 内不再重复提交。
 * - 已过期且超过 [MAX_STALE_MS]：旧地址不可信，删条目按 miss 同步重查（hit=expired）。
 * - miss：single-flight——并发同 host 的第一个调用在调用线程同步查 delegate，其余调用等待
 *   同一个结果（hit=miss / hit=wait）；成功共享结果，失败共享同一异常。查询失败不缓存，
 *   原样抛出 delegate 的异常。
 * - 上限 [MAX_ENTRIES] 个 host，超出淘汰最久未使用条目（LinkedHashMap accessOrder）。
 *
 * 线程安全：查表/写表/flight 表一把锁；慢查询（低配设备可达 10~16s）一律在锁外做——
 * miss 的 leader 在调用线程查，stale 的刷新在 [refreshExecutor]（默认进程级单线程 daemon）
 * 后台查，都不阻塞其他 host 的并发查询。
 *
 * delegate 注入便于单测用 fake 计数与控制返回；refreshExecutor 注入同步执行器便于单测
 * 不依赖 sleep 验证刷新；clock 注入便于冻结时间测 TTL。
 */
class CachingDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val refreshExecutor: Executor = sharedRefreshExecutor,
) : Dns {

    private class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)

    // accessOrder=true：每次 get/put 把条目挪到队尾，removeEldestEntry 删队头即最久未使用
    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean {
            return size > maxEntries
        }
    }

    // 后台刷新去重：同 host 刷新进行中不重复提交（随 cache 锁访问）
    private val refreshing = HashSet<String>()

    // 刷新最近失败时刻：节流窗口内 stale lookup 不再重复提交刷新
    private val lastRefreshFailAtMs = HashMap<String, Long>()

    // miss single-flight：同 host 并发 miss 共享同一个 in-flight 查询结果
    private val inFlight = HashMap<String, CompletableFuture<List<InetAddress>>>()

    override fun lookup(hostname: String): List<InetAddress> {
        synchronized(cache) {
            val entry = cache[hostname]
            if (entry != null) {
                val now = clock()
                if (now < entry.expiresAtMs) {
                    AppLog.d(LOG_TAG, "dns_cache hit=memory host=$hostname")
                    return entry.addresses
                }
                val staleAgeMs = now - entry.expiresAtMs
                if (staleAgeMs < MAX_STALE_MS) {
                    // 到期不中断：立即返回旧地址，刷新交后台（播放不被 DNS 卡住）
                    AppLog.d(LOG_TAG, "dns_cache hit=stale host=$hostname staleAgeMs=$staleAgeMs")
                    scheduleRefreshLocked(hostname)
                    return entry.addresses
                }
                // 过期太久，旧地址不可信：删条目按 miss 同步重查
                AppLog.d(LOG_TAG, "dns_cache hit=expired host=$hostname staleAgeMs=$staleAgeMs")
                cache.remove(hostname)
            }
        }
        return lookupWithSingleFlight(hostname)
    }

    /**
     * miss / 过期超限路径：并发同 host 只有第一个调用成为 leader 在调用线程查 delegate，
     * 其余调用等待同一个结果（成功共享结果、失败共享同一异常）。
     */
    private fun lookupWithSingleFlight(hostname: String): List<InetAddress> {
        val leaderFlight = CompletableFuture<List<InetAddress>>()
        val existing: CompletableFuture<List<InetAddress>> = synchronized(cache) {
            // 缓存快路径与 flight 注册必须同一把锁内完成：否则并发 leader 在本调用顶部
            // 判 miss 后完成写回并移除 flight，本调用会错过缓存又重新成为 leader 重查一遍
            val entry = cache[hostname]
            if (entry != null && clock() < entry.expiresAtMs) {
                AppLog.d(LOG_TAG, "dns_cache hit=memory host=$hostname")
                return entry.addresses
            }
            inFlight.getOrPut(hostname) {
                AppLog.d(LOG_TAG, "dns_cache hit=miss host=$hostname")
                leaderFlight
            }
        }
        if (existing !== leaderFlight) {
            // 已有 in-flight 查询：等待同一结果
            AppLog.d(LOG_TAG, "dns_cache hit=wait host=$hostname")
            return awaitSharedFlight(hostname, existing)
        }
        return try {
            // 慢查询在锁外：不阻塞其他 host 的并发查询
            val addresses = delegate.lookup(hostname)
            synchronized(cache) {
                inFlight.remove(hostname)
                writeEntryLocked(hostname, addresses)
            }
            leaderFlight.complete(addresses)
            addresses
        } catch (t: Throwable) {
            synchronized(cache) { inFlight.remove(hostname) }
            leaderFlight.completeExceptionally(t)
            throw t
        }
    }

    private fun awaitSharedFlight(
        hostname: String,
        flight: CompletableFuture<List<InetAddress>>,
    ): List<InetAddress> = try {
        flight.get()
    } catch (e: ExecutionException) {
        // 解包共享 leader 的原异常，保持"失败原样抛出 delegate 异常"语义
        @Suppress("THROWS_EXCEPTION_FROM_CATCH")
        throw e.cause ?: e
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw UnknownHostException("interrupted while waiting for dns lookup of $hostname")
    }

    /** 提交后台刷新（调用方持 cache 锁）：同 host in-flight 判重 + 失败节流。 */
    private fun scheduleRefreshLocked(hostname: String) {
        if (hostname in refreshing) return
        val lastFailAt = lastRefreshFailAtMs[hostname]
        if (lastFailAt != null && clock() - lastFailAt < REFRESH_RETRY_MIN_INTERVAL_MS) return
        refreshing.add(hostname)
        val startMs = clock()
        try {
            refreshExecutor.execute { refreshNow(hostname, startMs) }
        } catch (e: RejectedExecutionException) {
            // executor 已关闭等极端情况：放弃本次刷新，下次 stale lookup 再试
            refreshing.remove(hostname)
        }
    }

    /** 在刷新线程执行：成功写回新 Entry；失败保留旧条目并记录失败时刻（节流）。 */
    private fun refreshNow(hostname: String, startMs: Long) {
        val result = runCatching { delegate.lookup(hostname) }
        val elapsedMs = clock() - startMs
        synchronized(cache) {
            refreshing.remove(hostname)
            result.fold(
                onSuccess = { addresses ->
                    lastRefreshFailAtMs.remove(hostname)
                    writeEntryLocked(hostname, addresses)
                    AppLog.d(LOG_TAG, "dns_cache refresh ok host=$hostname elapsedMs=$elapsedMs")
                },
                onFailure = { t ->
                    lastRefreshFailAtMs[hostname] = clock()
                    AppLog.w(LOG_TAG, "dns_cache refresh fail host=$hostname elapsedMs=$elapsedMs", t)
                },
            )
        }
    }

    /** 写回并逐个淘汰到上限内（调用方持 cache 锁；队头即最久未使用）。 */
    private fun writeEntryLocked(hostname: String, addresses: List<InetAddress>) {
        cache[hostname] = Entry(addresses, clock() + ttlMs)
        val iterator = cache.entries.iterator()
        while (cache.size > maxEntries && iterator.hasNext()) {
            val evicted = iterator.next()
            lastRefreshFailAtMs.remove(evicted.key)
            iterator.remove()
        }
    }

    companion object {
        // 与 cdn_net / cdn_diag 生态同 tag，排查时可对照同一窗口的解析与连接行为
        private const val LOG_TAG = "PlaybackNet"
        const val DEFAULT_TTL_MS = 300_000L
        const val MAX_ENTRIES = 64

        /** 过期条目最长可用时长：超过则不再返回旧地址（stale 上限），改按 miss 同步重查。 */
        const val MAX_STALE_MS = 24 * 60 * 60 * 1000L

        /** 刷新失败后的最小重试间隔：失败抖动期不反复提交后台查询。 */
        const val REFRESH_RETRY_MIN_INTERVAL_MS = 30_000L

        // 进程级共享单线程 daemon：stale 刷新不阻塞调用线程；单测注入同步 executor 替代
        private val sharedRefreshExecutor: Executor by lazy {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "dns-cache-refresh").apply { isDaemon = true }
            }
        }
    }
}
