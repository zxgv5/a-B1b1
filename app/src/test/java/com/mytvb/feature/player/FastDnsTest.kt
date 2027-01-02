package com.mytvb.feature.player

import okhttp3.Dns
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * FastDns 纯 JVM 验证：字面 IP 直返、无服务器回退系统、UDP 快路成功不等系统、UDP 全败回退
 * 系统、系统异常原样透出、系统赛道提交被拒仍可用、A/AAAA 合并去重；DNS 报文编解码用固定
 * 字节夹具（RFC 1035 §4.1 示例 + 手工构造：多 A、CNAME 跳过、压缩指针、AAAA、NXDOMAIN、
 * TC 置位、ID 不匹配）。全部注入 fake，不真网。
 */
class FastDnsTest {

    /** 系统赛道同步执行器：提交即在调用线程跑完，结果确定无竞态。 */
    private val directExecutor = Executor { it.run() }

    /** fake 系统 DNS：按 host 返回预置地址；gate 非空时模拟慢解析（挂起直到放行）。 */
    private class FakeSystemDns(
        private val table: Map<String, List<InetAddress>> = emptyMap(),
        private val gate: CountDownLatch? = null,
    ) : Dns {
        var callCount = 0
        val queriedHosts = mutableListOf<String>()

        override fun lookup(hostname: String): List<InetAddress> {
            callCount++
            queriedHosts.add(hostname)
            gate?.await(10, TimeUnit.SECONDS)
            return table[hostname]
                ?: throw UnknownHostException("fake system dns: no entry for $hostname")
        }
    }

    /** fake UDP 查询：按查询 type 返回预置答案（缺省 null=失败/超时），计数调用。 */
    private class FakeUdpQuery(
        private val answers: Map<Int, List<InetAddress>> = emptyMap(),
    ) : (InetAddress, String, Int, Int) -> List<InetAddress>? {
        var callCount = 0
        val queriedTypes = mutableListOf<Int>()

        override fun invoke(server: InetAddress, hostname: String, type: Int, timeoutMs: Int): List<InetAddress>? {
            callCount++
            queriedTypes.add(type)
            return answers[type]
        }
    }

    private fun inet(octet4: Int) = InetAddress.getByAddress(
        "test$octet4",
        byteArrayOf(10, 0, 0, octet4.toByte()),
    )

    /** 假 DNS 服务器地址（TEST-NET-1），fake udpQuery 不会真发包。 */
    private fun fakeServers() = listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 53)))

    // ===== lookup 行为 =====

    @Test
    fun `udp lane success returns udp result without waiting for system`() {
        val udpAddr = inet(1)
        val systemGate = CountDownLatch(1) // 模拟系统慢解析：不放行前系统查询不返回
        val system = FakeSystemDns(gate = systemGate)
        val udp = FakeUdpQuery(answers = mapOf(FastDns.DNS_TYPE_A to listOf(udpAddr)))
        val dns = FastDns(system = system, dnsServersProvider = { fakeServers() }, udpQuery = udp)
        try {
            // 系统赛道挂在 gate 上（真实池后台线程）；若实现错误地等待系统，本断言会先超时失败
            assertEquals(listOf(udpAddr), dns.lookup("cache.example.com"))
            assertTrue("A 路已用 UDP 查询", udp.queriedTypes.contains(FastDns.DNS_TYPE_A))
        } finally {
            systemGate.countDown()
        }
    }

    @Test
    fun `udp all fail falls back to system result`() {
        val sysAddr = inet(2)
        val system = FakeSystemDns(table = mapOf("cache.example.com" to listOf(sysAddr)))
        val udp = FakeUdpQuery() // 全部返回 null=失败/超时
        val dns = FastDns(system, { fakeServers() }, udp, directExecutor)

        assertEquals(listOf(sysAddr), dns.lookup("cache.example.com"))
        assertEquals(1, system.callCount)
        assertTrue(
            "A 与 AAAA 两路都尝试过",
            udp.queriedTypes.containsAll(listOf(FastDns.DNS_TYPE_A, FastDns.DNS_TYPE_AAAA)),
        )
    }

    @Test
    fun `system failure surfaces as-is when udp all fail`() {
        val original = UnknownHostException("resolve failed: cache.example.com")
        val system = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw original
        }
        val dns = FastDns(system, { fakeServers() }, FakeUdpQuery(), directExecutor)

        val caught = runCatching { dns.lookup("cache.example.com") }.exceptionOrNull()
        assertSame("系统解析的原异常原样透出", original, caught)
    }

    @Test
    fun `no dns servers goes straight to system`() {
        val sysAddr = inet(4)
        val system = FakeSystemDns(table = mapOf("cache.example.com" to listOf(sysAddr)))
        val udp = FakeUdpQuery()
        val dns = FastDns(system, { emptyList() }, udp, directExecutor)

        assertEquals(listOf(sysAddr), dns.lookup("cache.example.com"))
        assertEquals("无 DNS 服务器不应触发 UDP 查询", 0, udp.callCount)
    }

    @Test
    fun `literal ip returns directly without any dns`() {
        val system = FakeSystemDns()
        val udp = FakeUdpQuery()
        val dns = FastDns(system, { fakeServers() }, udp, directExecutor)

        val v4 = dns.lookup("192.0.2.9")
        assertEquals("192.0.2.9", v4.first().hostAddress)
        val v6 = dns.lookup("::1")
        assertEquals(16, v6.first().address.size)
        assertEquals("字面 IP 不应碰系统解析", 0, system.callCount)
        assertEquals("字面 IP 不应碰 UDP 查询", 0, udp.callCount)
    }

    @Test
    fun `rejected system lane still works via direct system lookup`() {
        val sysAddr = inet(6)
        val system = FakeSystemDns(table = mapOf("cache.example.com" to listOf(sysAddr)))
        val dns = FastDns(
            system = system,
            dnsServersProvider = { fakeServers() },
            udpQuery = FakeUdpQuery(),
            systemExecutor = { throw RejectedExecutionException("pool exhausted") },
        )

        assertEquals("系统赛道被拒时回退调用线程直接查系统", listOf(sysAddr), dns.lookup("cache.example.com"))
        assertEquals(1, system.callCount)
    }

    @Test
    fun `udp lanes merge a first then aaaa deduplicated`() {
        val aAddr = InetAddress.getByAddress("a7", byteArrayOf(10, 0, 0, 7))
        val v6 = InetAddress.getByAddress("v6", ByteArray(16) { 1 })
        val udp = FakeUdpQuery(
            answers = mapOf(
                FastDns.DNS_TYPE_A to listOf(aAddr),
                FastDns.DNS_TYPE_AAAA to listOf(v6, aAddr), // 跨路重复地址应被去重
            ),
        )
        val dns = FastDns(FakeSystemDns(), { fakeServers() }, udp, directExecutor)

        assertEquals("A 在前、AAAA 在后、去重", listOf(aAddr, v6), dns.lookup("cache.example.com"))
    }

    @Test
    fun `rejected aaaa lane still returns a lane result`() {
        val aAddr = inet(8)
        val system = FakeSystemDns()
        val udp = FakeUdpQuery(answers = mapOf(FastDns.DNS_TYPE_A to listOf(aAddr)))
        val dns = FastDns(
            system = system,
            dnsServersProvider = { fakeServers() },
            udpQuery = udp,
            systemExecutor = directExecutor,
            udpLaneExecutor = { throw RejectedExecutionException("udp lane queue full") },
        )

        assertEquals("AAAA 路提交被拒时只走 A 路，A 路结果照常返回", listOf(aAddr), dns.lookup("cache.example.com"))
        assertTrue(udp.queriedTypes.contains(FastDns.DNS_TYPE_A))
        assertEquals("无 AAAA 路则不查询 AAAA", 1, udp.callCount)
    }

    @Test
    fun `aaaa lane stall is cut off by remaining budget plus grace and falls back to system`() {
        val sysAddr = inet(9)
        val system = FakeSystemDns(table = mapOf("cache.example.com" to listOf(sysAddr)))
        val aaaaGate = CountDownLatch(1) // AAAA 路挂起不放行，模拟慢设备 AAAA 超时常态
        val dns = FastDns(
            system = system,
            dnsServersProvider = { fakeServers() },
            udpQuery = { _, _, type, _ ->
                if (type == FastDns.DNS_TYPE_AAAA) aaaaGate.await(30, TimeUnit.SECONDS)
                null // A 路立即失败
            },
            systemExecutor = directExecutor,
            udpBudgetMs = 300,
            graceMs = 100,
        )
        try {
            val startNs = System.nanoTime()
            val result = dns.lookup("cache.example.com")
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
            assertEquals("AAAA 拖死也应回退系统结果", listOf(sysAddr), result)
            assertTrue(
                "UDP 阶段应被 预算+宽限 掐断而非无限等（实际 ${elapsedMs}ms）",
                elapsedMs < 5000,
            )
        } finally {
            aaaaGate.countDown()
        }
    }

    // ===== DNS 报文解析夹具 =====

    private fun name(vararg labels: String): ByteArray {
        val out = ByteArrayOutputStream()
        labels.forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun u16(v: Int) = byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun u32(v: Long): ByteArray = byteArrayOf(
        ((v shr 24) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun header(id: Int, flags: Int, answers: Int = 0, questions: Int = 1): ByteArray =
        u16(id) + u16(flags) + u16(questions) + u16(answers) + u16(0) + u16(0)

    private fun question(nameBytes: ByteArray, type: Int): ByteArray = nameBytes + u16(type) + u16(1)

    private fun aRecord(nameBytes: ByteArray, rdata: ByteArray): ByteArray =
        nameBytes + u16(1) + u16(1) + u32(60) + u16(rdata.size) + rdata

    @Test
    fun `builds standard query packet`() {
        val packet = buildDnsQuery(0x1234, "f.isi.arpa", FastDns.DNS_TYPE_A)
        val expected = byteArrayOf(
            0x12, 0x34, // ID
            0x01, 0x00, // flags: RD=1
            0x00, 0x01, // QDCOUNT=1
            0x00, 0x00, // ANCOUNT
            0x00, 0x00, // NSCOUNT
            0x00, 0x00, // ARCOUNT
            0x01, 0x66, // "f"
            0x03, 0x69, 0x73, 0x69, // "isi"
            0x04, 0x61, 0x72, 0x70, 0x61, // "arpa"
            0x00, // root label
            0x00, 0x01, // QTYPE=A
            0x00, 0x01, // QCLASS=IN
        )
        assertArrayEquals(expected, packet)
    }

    @Test
    fun `parses rfc1035 4-1 example - skips cname and follows compressed names to a record`() {
        val id = 0x1234
        // flags: QR=1 AA=1 RD=1 RA=1 RCODE=0 → 0x8580
        val qname = name("f", "isi", "arpa") // 12 字节
        val question = question(qname, FastDns.DNS_TYPE_A)
        // Answer1 NAME 压缩指针指向 Question QNAME（offset 12）
        val cnameRdata = name("frobozz", "isi", "arpa") // 18 字节
        val answer1 = byteArrayOf(0xC0.toByte(), 0x0C) + u16(5) + u16(1) + u32(3600) + u16(cnameRdata.size) + cnameRdata
        // Answer2 NAME 压缩指针指向 Answer1 的 RDATA（offset = 12 + 16 + 2 + 10 = 40）
        val offsetOfCnameRdata = 12 + question.size + 2 + 10
        assertEquals(40, offsetOfCnameRdata)
        val answer2 = byteArrayOf(0xC0.toByte(), offsetOfCnameRdata.toByte()) +
            u16(1) + u16(1) + u32(3600) + u16(4) + byteArrayOf(10, 0, 0, 52)

        val packet = header(id, 0x8580, answers = 2) + question + answer1 + answer2
        val parsed = parseDnsResponse(packet, packet.size, id, FastDns.DNS_TYPE_A, "f.isi.arpa")

        assertEquals("CNAME 跳过，只收 A 记录", 1, parsed?.size)
        assertEquals("10.0.0.52", parsed?.first()?.hostAddress)
    }

    @Test
    fun `parses multiple a records in order`() {
        val id = 0x0102
        val qname = name("a", "example", "com")
        val compressedName = byteArrayOf(0xC0.toByte(), 0x0C)
        val packet = header(id, 0x8180, answers = 2) +
            question(qname, FastDns.DNS_TYPE_A) +
            aRecord(compressedName, byteArrayOf(10, 0, 0, 1)) +
            aRecord(compressedName, byteArrayOf(10, 0, 0, 2))

        val parsed = parseDnsResponse(packet, packet.size, id, FastDns.DNS_TYPE_A, "a.example.com")

        assertEquals(listOf("10.0.0.1", "10.0.0.2"), parsed?.map { it.hostAddress })
    }

    @Test
    fun `parses aaaa record`() {
        val id = 0x0204
        val qname = name("v6", "example", "com")
        val rdata = ByteArray(16) { (it + 1).toByte() }
        val packet = header(id, 0x8180, answers = 1) +
            question(qname, FastDns.DNS_TYPE_AAAA) +
            (byteArrayOf(0xC0.toByte(), 0x0C) + u16(28) + u16(1) + u32(60) + u16(16) + rdata)

        val parsed = parseDnsResponse(packet, packet.size, id, FastDns.DNS_TYPE_AAAA, "v6.example.com")

        assertEquals(16, parsed?.first()?.address?.size)
    }

    @Test
    fun `nxdomain yields empty list not failure`() {
        val id = 0x0306
        // flags: QR=1 RD=1 RA=1 RCODE=3(NXDOMAIN) → 0x8183
        val packet = header(id, 0x8183) + question(name("nope", "example", "com"), FastDns.DNS_TYPE_A)

        val parsed = parseDnsResponse(packet, packet.size, id, FastDns.DNS_TYPE_A, "nope.example.com")

        assertEquals("NXDOMAIN 是确定性无记录，返回空列表而非 null", emptyList<InetAddress>(), parsed)
    }

    @Test
    fun `truncated response treated as failure`() {
        val id = 0x0408
        // flags: QR=1 TC=1 RD=1 → 0x8380
        val packet = header(id, 0x8380) +
            question(name("tc", "example", "com"), FastDns.DNS_TYPE_A) +
            aRecord(byteArrayOf(0xC0.toByte(), 0x0C), byteArrayOf(10, 0, 0, 1))

        assertNull("TC 置位视为失败", parseDnsResponse(packet, packet.size, id, FastDns.DNS_TYPE_A, "tc.example.com"))
    }

    @Test
    fun `id mismatch treated as failure`() {
        val packet = header(0x1111, 0x8180) + question(name("x", "example", "com"), FastDns.DNS_TYPE_A)

        assertNull(
            "响应 ID 与查询 ID 不匹配视为失败",
            parseDnsResponse(packet, packet.size, 0x2222, FastDns.DNS_TYPE_A, "x.example.com"),
        )
    }
}
