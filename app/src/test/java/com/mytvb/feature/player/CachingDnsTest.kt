package com.mytvb.feature.player

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * CachingDns 纯 JVM 验证：命中不重复查底层、到期返回旧值且后台刷新写回、刷新失败保留旧值
 * 且节流、miss single-flight 共享结果/异常、超 stale 上限同步重查、失败不缓存且抛原异常、
 * 上限 LRU 淘汰。delegate 用 fake（计数 + 可控返回/抛错），时钟注入冻结，后台刷新注入
 * 同步执行器（不依赖 sleep）。
 */
class CachingDnsTest {

    /** 可控 fake delegate：计数调用、按 host 返回预置地址（overrides 队列模拟记录变化）或抛异常。 */
    private class FakeDns(
        private val table: Map<String, List<InetAddress>> = emptyMap(),
        val failures: MutableMap<String, UnknownHostException> = mutableMapOf(),
    ) : Dns {
        var callCount = 0
        val queriedHosts = mutableListOf<String>()

        /** 按 host 覆盖下一次返回（模拟 DNS 记录变化），弹完回落 table。 */
        val overrides = mutableMapOf<String, ArrayDeque<List<InetAddress>>>()

        override fun lookup(hostname: String): List<InetAddress> {
            callCount++
            queriedHosts.add(hostname)
            failures[hostname]?.let { throw it }
            // overrides 模拟"记录变化"：只作用于后续调用（首查走 table 初始记录）
            if (callCount > 1) {
                overrides[hostname]?.removeFirstOrNull()?.let { return it }
            }
            return table[hostname]
                ?: throw UnknownHostException("fake dns: no entry for $hostname")
        }
    }

    // ms 冻结时钟，各用例独立推进
    private val clock = longArrayOf(0L)

    private fun inet(octet4: Int) = InetAddress.getByAddress(
        "test$octet4",
        byteArrayOf(10, 0, 0, octet4.toByte()),
    )

    private fun newCachingDns(delegate: Dns, ttlMs: Long = CachingDns.DEFAULT_TTL_MS) =
        CachingDns(
            delegate = delegate,
            ttlMs = ttlMs,
            clock = { clock[0] },
            refreshExecutor = Executor { it.run() },
        )

    private fun advanceMs(v: Long) {
        clock[0] += v
    }

    // ===== 命中不重复查底层 =====

    @Test
    fun `cache hit within ttl does not re-query delegate`() {
        val a = inet(1)
        val fake = FakeDns(table = mapOf("upos.bilivideo.com" to listOf(a)))
        val dns = newCachingDns(fake)

        val first = dns.lookup("upos.bilivideo.com")
        advanceMs(CachingDns.DEFAULT_TTL_MS - 1)
        val second = dns.lookup("upos.bilivideo.com")

        assertEquals("TTL 内第二次命中缓存，底层只查一次", 1, fake.callCount)
        assertEquals(listOf(a), first)
        assertEquals(listOf(a), second)
    }

    // ===== 到期返回旧值（stale），刷新走后台 =====

    @Test
    fun `expired entry returns stale value immediately and refreshes in background`() {
        val old = inet(2)
        val fresh = inet(12)
        val fake = FakeDns(table = mapOf("upos.bilivideo.com" to listOf(old)))
        fake.overrides["upos.bilivideo.com"] = ArrayDeque(listOf(listOf(fresh)))
        val dns = newCachingDns(fake)

        assertEquals(listOf(old), dns.lookup("upos.bilivideo.com"))
        advanceMs(CachingDns.DEFAULT_TTL_MS)

        // 到期：立即返回旧地址而非等待/采用刷新后的新值（播放不被 DNS 阻塞）；
        // 注入的同步执行器下，后台刷新已在本次 lookup 内完成
        assertEquals("到期返回旧值而非刷新后的新值", listOf(old), dns.lookup("upos.bilivideo.com"))
        assertEquals("stale 返回触发了一次后台刷新", 2, fake.callCount)

        // 刷新成功写回：后续查询命中新地址
        advanceMs(1)
        assertEquals(listOf(fresh), dns.lookup("upos.bilivideo.com"))
        assertEquals("写回后不再查底层", 2, fake.callCount)
    }

    @Test
    fun `refresh failure keeps old entry and throttles retry within 30s`() {
        val old = inet(3)
        val fresh = inet(13)
        val fake = FakeDns(table = mapOf("upos.bilivideo.com" to listOf(old)))
        val dns = newCachingDns(fake)
        assertEquals(listOf(old), dns.lookup("upos.bilivideo.com"))
        assertEquals(1, fake.callCount)

        advanceMs(CachingDns.DEFAULT_TTL_MS)
        val boom = UnknownHostException("refresh boom")
        fake.failures["upos.bilivideo.com"] = boom

        // 到期：返回旧值；后台（同步执行）刷新失败，旧条目保留
        assertEquals(listOf(old), dns.lookup("upos.bilivideo.com"))
        assertEquals(2, fake.callCount)

        // 节流窗口内再次 lookup：不重复提交刷新
        advanceMs(10_000)
        assertEquals(listOf(old), dns.lookup("upos.bilivideo.com"))
        assertEquals("30s 节流内不重试刷新", 2, fake.callCount)

        // 超过节流窗口：重新提交刷新，成功写回新值
        advanceMs(20_001)
        fake.failures.remove("upos.bilivideo.com")
        fake.overrides["upos.bilivideo.com"] = ArrayDeque(listOf(listOf(fresh)))
        assertEquals("本次 lookup 仍返回旧值", listOf(old), dns.lookup("upos.bilivideo.com"))
        assertEquals(3, fake.callCount)
        advanceMs(1)
        assertEquals(listOf(fresh), dns.lookup("upos.bilivideo.com"))
    }

    // ===== 超 stale 上限（MAX_STALE_MS）：按 miss 同步重查 =====

    @Test
    fun `beyond max stale age delegate failure surfaces instead of stale value`() {
        val fake = FakeDns(table = mapOf("upos.bilivideo.com" to listOf(inet(14))))
        val dns = newCachingDns(fake)
        dns.lookup("upos.bilivideo.com")

        advanceMs(CachingDns.DEFAULT_TTL_MS + CachingDns.MAX_STALE_MS + 1)
        val boom = UnknownHostException("stale too old")
        fake.failures["upos.bilivideo.com"] = boom

        val caught = runCatching { dns.lookup("upos.bilivideo.com") }.exceptionOrNull()
        assertSame("超过 stale 上限按 miss 同步重查，异常原样抛出而非返回旧地址", boom, caught)
        assertEquals(2, fake.callCount)
    }

    @Test
    fun `beyond max stale age re-queries synchronously and returns fresh value`() {
        val old = inet(15)
        val fresh = inet(16)
        val fake = FakeDns(table = mapOf("upos.bilivideo.com" to listOf(old)))
        val dns = newCachingDns(fake)
        assertEquals(listOf(old), dns.lookup("upos.bilivideo.com"))

        advanceMs(CachingDns.DEFAULT_TTL_MS + CachingDns.MAX_STALE_MS + 1)
        fake.overrides["upos.bilivideo.com"] = ArrayDeque(listOf(listOf(fresh)))

        assertEquals("超限删条目走同步重查，返回新值", listOf(fresh), dns.lookup("upos.bilivideo.com"))
        assertEquals(2, fake.callCount)
    }

    // ===== miss single-flight =====

    @Test
    fun `concurrent miss queries delegate once and both callers share the result`() {
        val addr = inet(11)
        val aligned = CyclicBarrier(2)
        val releaseDelegate = CountDownLatch(1)
        val delegate = object : Dns {
            var calls = 0
            override fun lookup(hostname: String): List<InetAddress> {
                calls++
                releaseDelegate.await(5, TimeUnit.SECONDS)
                return listOf(addr)
            }
        }
        val dns = newCachingDns(delegate)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit(Callable { aligned.await(5, TimeUnit.SECONDS); dns.lookup("h.host") })
            val f2 = pool.submit(Callable { aligned.await(5, TimeUnit.SECONDS); dns.lookup("h.host") })
            releaseDelegate.countDown()
            assertEquals(listOf(addr), f1.get(5, TimeUnit.SECONDS))
            assertEquals(listOf(addr), f2.get(5, TimeUnit.SECONDS))
            assertEquals("single-flight：并发同 host 只查一次 delegate", 1, delegate.calls)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `waiters share the same failure instance as the leader`() {
        val original = UnknownHostException("single-flight boom")
        val leaderInDelegate = CountDownLatch(1)
        val releaseDelegate = CountDownLatch(1)
        val delegate = object : Dns {
            var calls = 0
            override fun lookup(hostname: String): List<InetAddress> {
                calls++
                leaderInDelegate.countDown()
                releaseDelegate.await(5, TimeUnit.SECONDS)
                throw original
            }
        }
        val dns = newCachingDns(delegate)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // leader 已在 delegate 内挂起、flight 已注册
            val leader = pool.submit(Callable { dns.lookup("h.host") })
            assertTrue(leaderInDelegate.await(5, TimeUnit.SECONDS))
            // 此时提交的 waiter 必然等待同一个 flight（或缓存/flight 收尾后仍拿到同一异常）
            val waiter = pool.submit(Callable { dns.lookup("h.host") })
            releaseDelegate.countDown()

            val leaderCause =
                (runCatching { leader.get(5, TimeUnit.SECONDS) }.exceptionOrNull() as ExecutionException).cause
            val waiterCause =
                (runCatching { waiter.get(5, TimeUnit.SECONDS) }.exceptionOrNull() as ExecutionException).cause
            assertSame("leader 透出 delegate 原异常", original, leaderCause)
            assertSame("等待者与 leader 共享同一个异常实例", original, waiterCause)
        } finally {
            pool.shutdownNow()
        }
    }

    // ===== 失败不缓存且抛原异常（miss 路径）=====

    @Test
    fun `failure is not cached and rethrows original exception`() {
        val original = UnknownHostException("resolve failed: down.host")
        val fake = FakeDns(
            table = mapOf("upos.bilivideo.com" to listOf(inet(3))),
            failures = mutableMapOf("down.host" to original),
        )
        val dns = newCachingDns(fake)

        // 先缓存成功条目，末尾验证失败不把它挤掉
        assertEquals(listOf(inet(3)), dns.lookup("upos.bilivideo.com"))
        assertEquals(1, fake.callCount)

        val caught = runCatching { dns.lookup("down.host") }.exceptionOrNull()
        assertSame("抛出的是 delegate 的原异常实例", original, caught)
        assertEquals(2, fake.callCount)

        // 失败不缓存：紧接着再查仍走 delegate
        val caught2 = runCatching { dns.lookup("down.host") }.exceptionOrNull()
        assertSame(original, caught2)
        assertEquals("失败条目不落缓存，第二次仍查底层", 3, fake.callCount)

        // 失败不会挤掉缓存里其他 host 的成功条目
        val cached = dns.lookup("upos.bilivideo.com")
        assertEquals(listOf(inet(3)), cached)
        assertEquals("成功条目仍可命中", 3, fake.callCount)
    }

    // ===== 上限淘汰（LRU）=====

    @Test
    fun `evicts least recently used entry beyond capacity`() {
        val fake = FakeDns(
            table = mapOf(
                "a.host" to listOf(inet(4)),
                "b.host" to listOf(inet(5)),
                "c.host" to listOf(inet(6)),
            ),
        )
        val dns = CachingDns(
            delegate = fake,
            maxEntries = 2,
            clock = { clock[0] },
            refreshExecutor = Executor { it.run() },
        )

        dns.lookup("a.host") // cache: [a]
        dns.lookup("b.host") // cache: [a, b]
        dns.lookup("c.host") // 超限，淘汰最久未使用的 a → cache: [b, c]

        val callsBefore = fake.callCount
        dns.lookup("b.host")
        assertEquals("b 仍在缓存内命中", callsBefore, fake.callCount)
        dns.lookup("c.host")
        assertEquals("c 仍在缓存内命中", callsBefore, fake.callCount)

        dns.lookup("a.host")
        assertEquals("a 已被淘汰，重查底层", callsBefore + 1, fake.callCount)
        assertTrue(fake.queriedHosts.contains("a.host"))
    }

    @Test
    fun `hit refreshes lru order so older entry is evicted first`() {
        val fake = FakeDns(
            table = mapOf(
                "a.host" to listOf(inet(7)),
                "b.host" to listOf(inet(8)),
                "c.host" to listOf(inet(9)),
            ),
        )
        val dns = CachingDns(
            delegate = fake,
            maxEntries = 2,
            clock = { clock[0] },
            refreshExecutor = Executor { it.run() },
        )

        dns.lookup("a.host") // [a]
        dns.lookup("b.host") // [a, b]
        dns.lookup("a.host") // a 续用到队尾（accessOrder），最久未使用变为 b → [b, a]
        dns.lookup("c.host") // 淘汰 b → [a, c]

        val callsBefore = fake.callCount
        dns.lookup("a.host")
        assertEquals("刚续期过的 a 未被淘汰", callsBefore, fake.callCount)
        dns.lookup("c.host")
        assertEquals(callsBefore, fake.callCount)
        dns.lookup("b.host")
        assertEquals("被淘汰的是更久未使用的 b", callsBefore + 1, fake.callCount)
    }
}
