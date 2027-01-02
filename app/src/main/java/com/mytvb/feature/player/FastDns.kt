package com.mytvb.feature.player

import android.content.Context
import android.net.ConnectivityManager
import com.mytvb.MyBLBLApplication
import com.mytvb.core.common.log.AppLog
import okhttp3.Dns
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 快慢双路并行竞争 DNS，实现 [Dns]。
 *
 * 背景（issue #210 起播慢）：极米投影/Android 6.0 上系统解析器（InetAddress.getAllByName）
 * 固定 8~16s，推断为系统解析器内部等 AAAA 超时，与 host 无关——首次解析卡死起播链路。
 *
 * 设计：不绕过系统解析，只是抢时间。
 * - 快路（UDP 直查）：对活动网络的 DNS 服务器直发标准 DNS over UDP/53 查询。A（type=1）
 *   与 AAAA（type=28）两路独立并行（AAAA 交辅助线程，A 在调用线程），单次查询超时
 *   [UDP_TIMEOUT_MS]，路总预算 [UDP_BUDGET_MS]；一路先拿到结果后给另一路 [GRACE_MS] 宽限。
 *   任一路有确定答案（含 NXDOMAIN 空列表）即合并返回（A 在前、AAAA 在后、去重）。
 * - 慢路兜底（system）：system.lookup 同时提交到有界后台线程池并行跑；UDP 全失败时等待
 *   系统结果（提交被拒则调用线程直接查），异常原样抛出。
 * - 无 DNS 服务器（取不到活动网络）：直接走 system.lookup。
 * - 字面 IP（IPv4/IPv6）：直接返回，与 Dns.SYSTEM 行为对齐（JVM 短路，不触发 DNS 查询）。
 *
 * 可注入点（单测全部用 fake，不真网）：dnsServersProvider、udpQuery、systemExecutor、
 * udpLaneExecutor；udpBudgetMs/graceMs 亦可注入（默认 [UDP_BUDGET_MS]/[GRACE_MS]，
 * 单测缩短等待用）。
 * 默认实现：dnsServers 取 ConnectivityManager 活动网络 LinkProperties.dnsServers（必须在
 * lookup 时才访问 context——构造期不碰 context，本项目踩过 Activity 字段初始化器构造期
 * 取 context 的 NPE）；udpQuery 为标准 UDP/53 查询（DatagramSocket connect 过滤来源）。
 */
class FastDns(
    private val system: Dns = Dns.SYSTEM,
    private val dnsServersProvider: () -> List<InetAddress> = ::defaultDnsServers,
    private val udpQuery: (server: InetAddress, hostname: String, type: Int, timeoutMs: Int) -> List<InetAddress>? = ::defaultUdpQuery,
    private val systemExecutor: Executor = sharedSystemExecutor,
    private val udpLaneExecutor: Executor = sharedUdpLaneExecutor,
    private val udpBudgetMs: Long = UDP_BUDGET_MS.toLong(),
    private val graceMs: Long = GRACE_MS.toLong(),
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        if (isLiteralIp(hostname)) {
            // 字面 IP：JVM 内部短路返回，不触发 DNS 查询，与 Dns.SYSTEM 一致
            val literal = InetAddress.getAllByName(hostname).toList()
            AppLog.d(LOG_TAG, "fast_dns result=literal host=$hostname n=${literal.size}")
            return literal
        }
        // IPv4 优先、最多前 3 台；InetAddress 按地址去重，保持相对顺序
        val servers = dnsServersProvider()
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .distinct()
            .take(MAX_UDP_SERVERS)
        if (servers.isEmpty()) {
            val addresses = system.lookup(hostname)
            AppLog.d(LOG_TAG, "fast_dns result=system reason=no_servers host=$hostname n=${addresses.size}")
            return addresses
        }
        val startMs = System.currentTimeMillis()
        // 慢路兜底：系统解析并行铺出去；提交被拒则本次查询没有系统赛道
        val systemTask = submitSystemLookup(hostname)
        // 快路：AAAA 交辅助线程先行，调用线程随后跑 A 路，两路并行竞争
        val aaaaTask = submitAaaaLane(hostname, servers)
        val aResult = runUdpLane(hostname, DNS_TYPE_A, servers, udpBudgetMs)
        val aaaaResult = collectAaaaLane(aaaaTask, aResult, startMs)
        val merged = mergeLanes(aResult, aaaaResult)
        if (merged != null) {
            aaaaTask?.cancel(true)
            // 系统赛道结果丢弃；cancel 后其结果/异常无人读取，不会漏到日志或崩溃
            systemTask?.cancel(true)
            AppLog.d(
                LOG_TAG,
                "fast_dns result=udp host=$hostname a=${aResult?.size ?: 0} " +
                    "aaaa=${aaaaResult?.size ?: 0} elapsedMs=${System.currentTimeMillis() - startMs}",
            )
            return merged
        }
        // UDP 全失败：回退系统解析（Future 不存在=提交被拒，调用线程直接查）
        val addresses = try {
            if (systemTask != null) systemTask.get() else system.lookup(hostname)
        } catch (e: ExecutionException) {
            @Suppress("THROWS_EXCEPTION_FROM_CATCH")
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw UnknownHostException("interrupted while resolving $hostname")
        }
        AppLog.d(
            LOG_TAG,
            "fast_dns result=system reason=udp_failed host=$hostname " +
                "n=${addresses.size} elapsedMs=${System.currentTimeMillis() - startMs}",
        )
        return addresses
    }

    private fun submitSystemLookup(hostname: String): FutureTask<List<InetAddress>>? = try {
        FutureTask(Callable { system.lookup(hostname) }).also { systemExecutor.execute(it) }
    } catch (e: RejectedExecutionException) {
        null
    }

    private fun submitAaaaLane(
        hostname: String,
        servers: List<InetAddress>,
    ): FutureTask<List<InetAddress>?>? = try {
        FutureTask(Callable { runUdpLane(hostname, DNS_TYPE_AAAA, servers, udpBudgetMs) })
            .also { udpLaneExecutor.execute(it) }
    } catch (e: RejectedExecutionException) {
        null
    }

    /**
     * 一条 UDP 查询路（A 或 AAAA）：依次尝试服务器，单次超时 ≤[UDP_TIMEOUT_MS]，
     * 路总预算 [udpBudgetMs]。null=全部失败/超时；空列表=NXDOMAIN（确定性无记录），
     * 同样作为该路的最终答案返回。
     */
    private fun runUdpLane(
        hostname: String,
        type: Int,
        servers: List<InetAddress>,
        budgetMs: Long,
    ): List<InetAddress>? {
        val deadlineMs = System.currentTimeMillis() + budgetMs
        for (server in servers) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0) return null
            val timeoutMs = minOf(UDP_TIMEOUT_MS.toLong(), remainingMs).toInt()
            val answer = try {
                udpQuery(server, hostname, type, timeoutMs)
            } catch (e: Throwable) {
                // 单台失败/超时/IO 异常：换下一台
                null
            }
            if (answer != null) return answer
        }
        return null
    }

    /**
     * 收 AAAA 路结果：等待上限 = 本 lookup 的 UDP 预算余量 + [graceMs] 宽限——A 路已出
     * 答案时只给宽限收尾；A 路失败耗尽预算时也只剩宽限收尾。保证 UDP 阶段总耗时上限
     * ≈ 预算 + 宽限：AAAA 任务在辅助池排队（慢设备 AAAA 每次超时的常态）也不会把调用
     * 线程拖过预算。超时/预算耗尽即 cancel 返回 null。
     */
    private fun collectAaaaLane(
        aaaaTask: FutureTask<List<InetAddress>?>?,
        aResult: List<InetAddress>?,
        lookupStartMs: Long,
    ): List<InetAddress>? {
        if (aaaaTask == null) return null
        val waitMs = if (aResult != null) {
            graceMs
        } else {
            udpBudgetMs - (System.currentTimeMillis() - lookupStartMs) + graceMs
        }
        if (waitMs <= 0) {
            aaaaTask.cancel(true)
            return null
        }
        return try {
            aaaaTask.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            aaaaTask.cancel(true)
            null
        } catch (e: ExecutionException) {
            null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    /** A 在前、AAAA 在后、按地址去重；两路全失败（null）返回 null（回退系统）。 */
    private fun mergeLanes(a: List<InetAddress>?, aaaa: List<InetAddress>?): List<InetAddress>? {
        if (a == null && aaaa == null) return null
        val merged = LinkedHashSet<InetAddress>()
        if (a != null) merged.addAll(a)
        if (aaaa != null) merged.addAll(aaaa)
        return merged.toList()
    }

    /** 字面 IP 判定（IPv4 四段数字 / IPv6 hex+冒号，含 IPv4-mapped）：命中则不触发 DNS 查询。 */
    private fun isLiteralIp(hostname: String): Boolean {
        if (hostname.isEmpty()) return false
        if (hostname.contains(':')) {
            // IPv6（含 "::ffff:1.2.3.4"）：宽松字符集预筛，精确校验交给 getAllByName
            return hostname.all {
                it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
            }
        }
        if (!hostname.contains('.')) return false
        val parts = hostname.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { c -> c.isDigit() } && part.toInt() <= 255
        }
    }

    companion object {
        // 与 cdn_net / dns_cache 同 tag，排查时可对照同一窗口的解析与连接行为
        private const val LOG_TAG = "PlaybackNet"

        internal const val DNS_TYPE_A = 1
        internal const val DNS_TYPE_AAAA = 28
        const val UDP_TIMEOUT_MS = 2000
        const val UDP_BUDGET_MS = 3000
        const val GRACE_MS = 300
        private const val MAX_UDP_SERVERS = 3
        private const val SYSTEM_POOL_SIZE = 4
        private const val SYSTEM_QUEUE_CAPACITY = 4
        private const val UDP_LANE_POOL_SIZE = 2
        private const val UDP_LANE_QUEUE_CAPACITY = 2

        /** 系统解析慢路：有界池 + AbortPolicy，饱和即拒绝（该查询没有系统赛道，快路/同步直查兜底）。 */
        private val sharedSystemExecutor: Executor by lazy {
            ThreadPoolExecutor(
                SYSTEM_POOL_SIZE,
                SYSTEM_POOL_SIZE,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(SYSTEM_QUEUE_CAPACITY),
                { r -> Thread(r, "fast-dns-system").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            )
        }

        /** AAAA 快路辅助线程：有界池 + AbortPolicy，排队超限即拒绝（该查询没有 AAAA 路，只走 A 路）——AAAA 任务不得在无界队列积压拖住调用线程。 */
        private val sharedUdpLaneExecutor: Executor by lazy {
            ThreadPoolExecutor(
                UDP_LANE_POOL_SIZE,
                UDP_LANE_POOL_SIZE,
                60L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(UDP_LANE_QUEUE_CAPACITY),
                { r -> Thread(r, "fast-dns-udp").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            )
        }
    }
}

// ===== 默认实现：DNS 服务器来源 + 标准 DNS over UDP/53 =====

private const val DNS_PORT = 53
private const val DNS_MAX_RESPONSE_BYTES = 4096
private const val DNS_CLASS_IN = 1
private const val DNS_QUERY_FLAGS_RD = 0x0100
private const val DNS_HEADER_LENGTH = 12
private const val DNS_QUESTION_TRAILER_LENGTH = 4 // QTYPE + QCLASS
private const val DNS_RECORD_FIXED_LENGTH = 10 // TYPE + CLASS + TTL + RDLENGTH
private const val DNS_RECORD_RDLENGTH_OFFSET = 8
private const val DNS_FLAG_QR = 0x8000
private const val DNS_FLAG_TC = 0x0200
private const val DNS_FLAG_RCODE_MASK = 0x000F
private const val DNS_RCODE_NOERROR = 0
private const val DNS_RCODE_NXDOMAIN = 3
private const val DNS_MAX_NAME_LABELS = 128
private const val DNS_MAX_LABEL_LENGTH = 63

/**
 * 默认 DNS 服务器来源：ConnectivityManager 活动网络的 LinkProperties.dnsServers。
 * 任何异常（单测 JVM / 进程早期 instance 未初始化 / 取不到活动网络）返回空列表，
 * 调用方直接走 system.lookup。
 */
private fun defaultDnsServers(): List<InetAddress> = try {
    val context = MyBLBLApplication.instance.applicationContext
    val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    val network = connectivity?.activeNetwork
    if (network == null) {
        emptyList()
    } else {
        connectivity.getLinkProperties(network)?.dnsServers?.toList().orEmpty()
    }
} catch (e: Throwable) {
    emptyList()
}

/** 标准 DNS over UDP/53 查询：connect 过滤来源 + soTimeout 收包；失败/超时返回 null。 */
private fun defaultUdpQuery(
    server: InetAddress,
    hostname: String,
    type: Int,
    timeoutMs: Int,
): List<InetAddress>? {
    val queryId = ThreadLocalRandom.current().nextInt(0x10000)
    val request = buildDnsQuery(queryId, hostname, type)
    val buffer = ByteArray(DNS_MAX_RESPONSE_BYTES)
    DatagramSocket().use { socket ->
        socket.connect(InetSocketAddress(server, DNS_PORT))
        socket.soTimeout = timeoutMs
        socket.send(DatagramPacket(request, request.size))
        val response = DatagramPacket(buffer, buffer.size)
        socket.receive(response)
        return parseDnsResponse(buffer, response.length, queryId, type, hostname)
    }
}

/**
 * 构造标准 DNS 查询报文（RFC 1035 §4.1）：12 字节头（16 位 ID、RD=1）+ QNAME 标签编码
 * + QTYPE + QCLASS=IN。
 */
internal fun buildDnsQuery(id: Int, hostname: String, queryType: Int): ByteArray {
    val out = ByteArrayOutputStream(DNS_HEADER_LENGTH + hostname.length + 5)
    writeU16(out, id)
    writeU16(out, DNS_QUERY_FLAGS_RD)
    writeU16(out, 1) // QDCOUNT=1
    writeU16(out, 0) // ANCOUNT
    writeU16(out, 0) // NSCOUNT
    writeU16(out, 0) // ARCOUNT
    hostname.split('.').forEach { label ->
        if (label.isEmpty()) return@forEach // 容忍尾点
        val bytes = label.toByteArray(Charsets.US_ASCII)
        if (bytes.isEmpty() || bytes.size > DNS_MAX_LABEL_LENGTH) return@forEach
        out.write(bytes.size)
        out.write(bytes)
    }
    out.write(0) // root label 结束
    writeU16(out, queryType)
    writeU16(out, DNS_CLASS_IN)
    return out.toByteArray()
}

/**
 * 解析 DNS 响应报文。返回 null=报文不可信（ID 不匹配 / 非响应 / TC 截断 / 其他非 0 RCODE /
 * 结构畸形）；空列表=NXDOMAIN（确定性无记录）；地址列表=与查询 type 相同的 A（4 字节）/
 * AAAA（16 字节）记录，CNAME 等其它类型只用于定位边界、跳过不收。
 */
internal fun parseDnsResponse(
    data: ByteArray,
    length: Int,
    expectedId: Int,
    queryType: Int,
    hostname: String,
): List<InetAddress>? {
    if (length < DNS_HEADER_LENGTH || length > data.size) return null
    var pos = 0
    if (readU16(data, pos) != expectedId) return null // ID 不匹配，可能是晚到的旧响应
    pos += 2
    val flags = readU16(data, pos)
    pos += 2
    if (flags and DNS_FLAG_QR == 0) return null // 不是响应
    if (flags and DNS_FLAG_TC != 0) return null // UDP 截断：答案不完整，视为失败
    when (flags and DNS_FLAG_RCODE_MASK) {
        DNS_RCODE_NXDOMAIN -> return emptyList()
        DNS_RCODE_NOERROR -> Unit
        else -> return null
    }
    val questionCount = readU16(data, pos)
    pos += 2
    val answerCount = readU16(data, pos)
    pos += 2
    pos += 4 // NSCOUNT + ARCOUNT（不关心）
    repeat(questionCount) {
        pos = skipName(data, length, pos) ?: return null
        pos += DNS_QUESTION_TRAILER_LENGTH
        if (pos > length) return null
    }
    val addresses = mutableListOf<InetAddress>()
    repeat(answerCount) {
        pos = skipName(data, length, pos) ?: return null
        if (pos + DNS_RECORD_FIXED_LENGTH > length) return null
        val recordType = readU16(data, pos)
        val rdLength = readU16(data, pos + DNS_RECORD_RDLENGTH_OFFSET)
        val rdataStart = pos + DNS_RECORD_FIXED_LENGTH
        if (rdataStart + rdLength > length) return null
        val addressLength = when (recordType) {
            FastDns.DNS_TYPE_A -> 4
            FastDns.DNS_TYPE_AAAA -> 16
            else -> 0 // CNAME 等其它类型：跳过不收
        }
        if (recordType == queryType && addressLength > 0 && rdLength == addressLength) {
            addresses.add(
                InetAddress.getByAddress(hostname, data.copyOfRange(rdataStart, rdataStart + rdLength)),
            )
        }
        pos = rdataStart + rdLength
    }
    return addresses
}

/**
 * 跳过一个（可能压缩的）域名：遇 0xC0 压缩指针消费 2 字节即结束（只定位后续边界，不需要
 * 跟随指针读名字内容，天然无循环风险）；标签数上限防畸形报文死循环。返回新 offset，畸形返回 null。
 */
private fun skipName(data: ByteArray, length: Int, startPos: Int): Int? {
    var pos = startPos
    var labels = 0
    while (true) {
        if (pos >= length) return null
        val labelLength = data[pos].toInt() and 0xFF
        if ((labelLength and 0xC0) == 0xC0) {
            return if (pos + 2 <= length) pos + 2 else null
        }
        if (labelLength == 0) return pos + 1
        pos += 1 + labelLength
        labels++
        if (labels > DNS_MAX_NAME_LABELS || pos > length) return null
    }
}

private fun readU16(data: ByteArray, pos: Int): Int =
    ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)

private fun writeU16(out: ByteArrayOutputStream, value: Int) {
    out.write((value shr 8) and 0xFF)
    out.write(value and 0xFF)
}
