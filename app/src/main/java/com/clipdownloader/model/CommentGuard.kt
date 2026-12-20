package com.clipdownloader.model

import kotlin.random.Random

/**
 * 抖音评论抓取的防风控策略与熔断状态机（纯 Kotlin、无 Android 依赖，附单元测试）。
 *
 * 原则：宁可稳、宁可少抓几页，也绝不把已登录账号或本机 IP 刷进抖音滑块风控：
 * 1. 随机抖动限速：翻页、回复、作品间均使用随机区间，避开固定节拍特征；
 *    常规节奏（[Pace.NORMAL]）用于单作品下载后立即归档与手动拉取，
 *    后台补齐（[Pace.BACKFILL]）用更慢的节奏、作品之间停得更久；
 * 2. 回复楼层软上限：爆款作品按「置顶 → 点赞高」只展开前 N 个高价值有回复楼层；
 * 3. 熔断冷却：连续 2 次风控信号（HTTP 403/429、200 空体、非 0 status_code）立刻熔断，
 *    丢弃后台排队并暂停 3 分钟起（反复触发最长 15 分钟）；已登录态绝不反复硬撞。
 */
object CommentGuard {

    // ---- 常规节奏（毫秒）----

    /** 翻页间隔 */
    const val PAGE_DELAY_MIN_MS = 900L
    const val PAGE_DELAY_MAX_MS = 1600L

    /** 楼中楼回复请求间隔 */
    const val REPLY_DELAY_MIN_MS = 600L
    const val REPLY_DELAY_MAX_MS = 1200L

    /** 全局串行队列中，两个作品之间的间隔 */
    const val WORK_GAP_MIN_MS = 2800L
    const val WORK_GAP_MAX_MS = 4800L

    // ---- 后台补齐节奏（毫秒）：请求间隔约为常规的两倍，作品之间停 20–40 秒 ----

    const val BACKFILL_PAGE_DELAY_MIN_MS = 2000L
    const val BACKFILL_PAGE_DELAY_MAX_MS = 4000L
    const val BACKFILL_REPLY_DELAY_MIN_MS = 1200L
    const val BACKFILL_REPLY_DELAY_MAX_MS = 2400L
    const val BACKFILL_WORK_GAP_MIN_MS = 20_000L
    const val BACKFILL_WORK_GAP_MAX_MS = 40_000L

    // ---- 自适应节奏：不写死一个「安全速度」，而是从较慢起步、连续不出风控信号就逐档提速，一出信号立刻大幅放慢。
    //      真实的速度上限由实测得到，而不是靠猜 ----

    /** 起步间隔 */
    const val ADAPTIVE_START_DELAY_MS = 400L
    /** 单路最快请求间隔的下限（加上约 0.3 秒的请求耗时，单路大约每秒 2 次） */
    const val ADAPTIVE_MIN_DELAY_MS = 150L
    /** 放慢的上限 */
    const val ADAPTIVE_MAX_DELAY_MS = 4000L
    /** 连续多少次正常返回就提速一档 */
    const val ADAPTIVE_SPEEDUP_EVERY = 80

    // 设置里「补齐速度 → 细项」的可选项。默认值就是实测两万多轮请求零风控的那一组：
    // 最多 8 路、单路最快 150 毫秒、每连续 80 次正常返回提一档
    /** 「最多同时几路」的可选项 */
    val BACKFILL_STREAM_OPTIONS = listOf(1, 2, 4, 6, 8)

    /** 「单路最快请求间隔」的可选项（毫秒） */
    val BACKFILL_MIN_DELAY_OPTIONS = listOf(150L, 400L)

    /** 「提速前的观察期」的可选项：每连续多少次正常返回才提一档 */
    val BACKFILL_SPEEDUP_OPTIONS = listOf(80, 300)
    /** 每次提速到原来的 4/5 */
    const val ADAPTIVE_SPEEDUP_NUM = 4
    const val ADAPTIVE_SPEEDUP_DEN = 5
    /** 出风控信号时，间隔乘以这个倍数 */
    const val ADAPTIVE_RISK_FACTOR = 4
    /** 已经到最快间隔后，再连续多少次正常返回就多开一路（每多开一路都要再稳这么久） */
    const val ADAPTIVE_SECOND_STREAM_AFTER = 160
    /** 自适应默认最多开到几路（设置里可以调小）。出过风控信号后，上限还会减半，不再反复去撞 */
    const val ADAPTIVE_MAX_STREAMS = 8
    /** 自适应时两个作品之间的停顿 */
    const val ADAPTIVE_WORK_GAP_MIN_MS = 500L
    const val ADAPTIVE_WORK_GAP_MAX_MS = 1_500L
    /** 自适应开到两路时，跨线程任意两次请求之间的最小间隔 */
    const val ADAPTIVE_MIN_REQUEST_GAP_MS = 120L

    /**
     * 后台补齐遇到网络异常（断网 / 超时 / DNS 失败）后暂停多久再试——不算风控，也不记作品失败。
     * 先等 30 秒；连续失败逐次翻倍（30 秒 → 1 分钟 → 2 分钟 → … 最长 10 分钟），成功一次就回到 30 秒。
     * 一次瞬时的 DNS 抖动不该让补齐停 10 分钟
     */
    const val BACKFILL_NETWORK_SUSPEND_MIN_MS = 30_000L
    const val BACKFILL_NETWORK_SUSPEND_MAX_MS = 10L * 60L * 1000L

    fun backfillNetworkSuspendMs(consecutiveFailures: Int): Long {
        var ms = BACKFILL_NETWORK_SUSPEND_MIN_MS
        var doubles = (consecutiveFailures - 1).coerceAtLeast(0)
        while (ms < BACKFILL_NETWORK_SUSPEND_MAX_MS && doubles-- > 0) {
            ms = minOf(ms * 2L, BACKFILL_NETWORK_SUSPEND_MAX_MS)
        }
        return ms
    }

    /** 连续多少次风控信号触发熔断 */
    const val CONSECUTIVE_RISK_TO_TRIP = 2

    /**
     * 熔断后自动抓取暂停多久：第一次 [COOLDOWN_MS]（3 分钟），短时间内的第二次、第三次逐次翻倍，
     * 最长 [COOLDOWN_MAX_MS]（15 分钟）。一次偶发的限流不该让补齐停一刻钟，反复撞才停得久。
     */
    const val COOLDOWN_MS = 3L * 60L * 1000L
    const val COOLDOWN_MAX_MS = 15L * 60L * 1000L

    /** 距上一次熔断超过这么久都没再出信号，熔断次数清零（下次再从最短的暂停开始） */
    const val COOLDOWN_RESET_MS = 30L * 60L * 1000L

    /** 第 [trips] 次熔断该暂停多久（[baseMs] 是第一次的时长） */
    fun cooldownForTrip(trips: Int, baseMs: Long = COOLDOWN_MS): Long {
        var ms = baseMs.coerceAtMost(COOLDOWN_MAX_MS)
        repeat((trips - 1).coerceAtLeast(0)) { ms = minOf(ms * 2L, COOLDOWN_MAX_MS) }
        return ms
    }

    /** 请求节奏 */
    enum class Pace {
        /** 单作品下载后立即归档、手动拉取 */
        NORMAL,
        /** 后台补齐全部作品（稳档，默认）：更慢，作品之间停得更久 */
        BACKFILL,
        /** 自适应：请求间隔由 [AdaptivePace] 按风控信号动态决定，这里只管作品之间的短停顿 */
        ADAPTIVE
    }

    /** 区间随机抖动延迟，保证 min <= 结果 <= max */
    fun jitterMs(minMs: Long, maxMs: Long, random: Random = Random.Default): Long {
        if (maxMs <= minMs) return minMs.coerceAtLeast(0L)
        return minMs + random.nextLong(maxMs - minMs + 1)
    }

    /**
     * 开始抓下一个作品前还要等多久。
     *
     * @param sinceLastRequestMs 距上一次向评论接口发请求过了多久；null = 不知道（这个进程里没请求过，设置里也没记录）。
     *   负数说明系统时间被往回拨过，按最坏情况处理
     * @param previousTaskInProcess 这个进程里刚抓完上一个作品（不管重启前的情况，一律隔满）
     */
    fun waitBeforeNextWork(gapMs: Long, sinceLastRequestMs: Long?, previousTaskInProcess: Boolean): Long = when {
        previousTaskInProcess -> gapMs
        sinceLastRequestMs == null -> 0L
        sinceLastRequestMs < 0L -> gapMs
        else -> (gapMs - sinceLastRequestMs).coerceAtLeast(0L)
    }

    /** 评论翻页之间的间隔 */
    fun pageDelayMs(pace: Pace, random: Random = Random.Default): Long = when (pace) {
        Pace.NORMAL -> jitterMs(PAGE_DELAY_MIN_MS, PAGE_DELAY_MAX_MS, random)
        Pace.BACKFILL -> jitterMs(BACKFILL_PAGE_DELAY_MIN_MS, BACKFILL_PAGE_DELAY_MAX_MS, random)
        // 自适应时请求间隔由 AdaptivePace 决定，这里只是兜底值
        Pace.ADAPTIVE -> jitterMs(ADAPTIVE_MIN_DELAY_MS, ADAPTIVE_START_DELAY_MS, random)
    }

    /** 楼中楼回复请求之间的间隔 */
    fun replyDelayMs(pace: Pace, random: Random = Random.Default): Long = when (pace) {
        Pace.NORMAL -> jitterMs(REPLY_DELAY_MIN_MS, REPLY_DELAY_MAX_MS, random)
        Pace.BACKFILL -> jitterMs(BACKFILL_REPLY_DELAY_MIN_MS, BACKFILL_REPLY_DELAY_MAX_MS, random)
        Pace.ADAPTIVE -> jitterMs(ADAPTIVE_MIN_DELAY_MS, ADAPTIVE_START_DELAY_MS, random)
    }

    /** 队列里两个作品之间的间隔 */
    fun workGapMs(pace: Pace, random: Random = Random.Default): Long = when (pace) {
        Pace.NORMAL -> jitterMs(WORK_GAP_MIN_MS, WORK_GAP_MAX_MS, random)
        Pace.BACKFILL -> jitterMs(BACKFILL_WORK_GAP_MIN_MS, BACKFILL_WORK_GAP_MAX_MS, random)
        Pace.ADAPTIVE -> jitterMs(ADAPTIVE_WORK_GAP_MIN_MS, ADAPTIVE_WORK_GAP_MAX_MS, random)
    }

    /**
     * 分片：排好序的第 [index] 个候选楼层是否归第 [shard] 份（共 [shardCount] 份）。
     * 每个楼层恰好属于一份，各份合起来正好是全部——一个上万条评论的作品才能让几路同时补
     */
    fun belongsToShard(index: Int, shard: Int, shardCount: Int): Boolean =
        shardCount <= 1 || index % shardCount == shard

    /** 「不限制」的取值：主评、展开楼数、每楼回复数都不设上限，抖音给多少存多少 */
    const val LIMIT_ALL: Int = 0

    /**
     * 安全上限（不是给用户调的，只是防止接口异常时无限翻页）：
     * 主评列表实测一个作品可以有好几千条（平台显示的总评论数里还有一部分取不到），1500 页 = 3 万条足够；
     * 一个楼的回复按 20 条一页，100 页足够翻到底。
     */
    const val MAX_MAIN_PAGES = 1500
    const val MAX_REPLY_PAGES = 100

    /**
     * 后台补齐一次会话的额度：一个作品分几轮补完，不让一个评论多的作品长时间占着队列。
     * 会话额度用完时已抓的数据照常落盘，剩下的下一轮接着补。
     */
    const val BACKFILL_MAIN_PAGES_PER_SESSION = 60
    // 一个上万条评论的作品有几千个楼要展开：额度太小就要分几十轮，每轮结束都要把十几 MB 的档案重写一遍
    const val BACKFILL_REPLY_REQUESTS_PER_SESSION = 400

    /**
     * 根据主评上限给出每个作品最多展开多少个「有回复的楼层」，防止爆款单作品发出上百次 reply 请求；
     * [maxComments] 为 [LIMIT_ALL] 时每个有回复的楼层都展开。
     */
    fun maxReplyThreads(maxComments: Int): Int = when {
        maxComments == LIMIT_ALL -> Int.MAX_VALUE
        maxComments >= 1000 -> 60
        maxComments >= 300 -> 40
        maxComments >= 100 -> 25
        else -> 15
    }

    /**
     * 单条有回复的楼层最多拉取多少条二级回复；[maxComments] 为 [LIMIT_ALL] 时翻到底为止
     */
    fun maxRepliesPerThread(maxComments: Int): Int = when {
        maxComments == LIMIT_ALL -> Int.MAX_VALUE
        maxComments >= 1000 -> 50
        maxComments >= 300 -> 30
        else -> 20
    }

    /** 候选楼层摘要（纯数据，便于挑出最值得展开二级回复的楼层） */
    data class ReplyCandidate(
        val id: String,
        val isPinned: Boolean,
        val likeCount: Long,
        val replyTotal: Int,
        val orderIndex: Int
    )

    /**
     * 从有回复的一级评论里按「置顶 → 点赞高 → 原序」挑出最多 [maxThreads] 个楼层。
     * 常规作品（有回复楼层 ≤ maxThreads）会 100% 全部保留；爆款作品只展高价值楼层控请求量。
     */
    fun selectReplyThreads(candidates: List<ReplyCandidate>, maxThreads: Int): List<String> {
        if (maxThreads <= 0 || candidates.isEmpty()) return emptyList()
        return candidates
            .filter { it.id.isNotBlank() && it.replyTotal > 0 }
            .sortedWith(
                compareByDescending<ReplyCandidate> { it.isPinned }
                    .thenByDescending { it.likeCount }
                    .thenBy { it.orderIndex }
            )
            .take(maxThreads)
            .map { it.id }
    }

    /** 判定单次接口响应是否属于抖音风控 / 限流信号 */
    fun isRiskResponse(httpCode: Int, hasValidJson: Boolean, statusCode: Int): Boolean {
        if (httpCode == 403 || httpCode == 429) return true
        // 抖音风控最典型表现：HTTP 200 但返回空体（非 JSON），或 status_code != 0
        if (httpCode == 200 && (!hasValidJson || statusCode != 0)) return true
        return false
    }

    /**
     * 自适应节奏（纯逻辑，线程安全）：不靠猜一个「安全速度」。
     * - 从 [ADAPTIVE_START_DELAY_MS] 起步，每连续 [ADAPTIVE_SPEEDUP_EVERY] 次正常返回就提速一档，直到 [ADAPTIVE_MIN_DELAY_MS]；
     * - 到最快间隔后，每再稳 [ADAPTIVE_SECOND_STREAM_AFTER] 次就多开一路并行，最多 [ADAPTIVE_MAX_STREAMS] 路；
     * - 一出现风控信号（403 / 429 / 空体 / status 非 0）：间隔乘以 [ADAPTIVE_RISK_FACTOR]、回到单路，
     *   并把路数上限砍一半（这次是在这个速度上出的问题，之后不再爬回去），再重新往上爬。
     */
    class AdaptivePace(
        startDelayMs: Long = ADAPTIVE_START_DELAY_MS,
        minDelayMs: Long = ADAPTIVE_MIN_DELAY_MS,
        private val maxDelayMs: Long = ADAPTIVE_MAX_DELAY_MS,
        private val random: Random = Random.Default
    ) {
        private var delayMs = startDelayMs
        /** 单路最快请求间隔（设置里可调） */
        private var floorMs = minDelayMs
        /** 每连续多少次正常返回才提一档（设置里可调） */
        private var speedUpEvery = ADAPTIVE_SPEEDUP_EVERY
        /** 设置里允许的最多路数 */
        private var userMaxStreams = ADAPTIVE_MAX_STREAMS
        /** 出过风控信号后减半的上限 */
        private var learnedMaxStreams = ADAPTIVE_MAX_STREAMS
        private var cleanStreak = 0
        private var cleanAtFloor = 0
        private var streams = 1

        /** 实际生效的最多路数：用户设的上限和「出过信号后减半」的上限取小 */
        private fun ceiling(): Int = maxOf(1, minOf(userMaxStreams, learnedMaxStreams))

        /** 当前的目标间隔（毫秒，不含抖动） */
        @Synchronized
        fun currentDelayMs(): Long = delayMs

        /** 现在几路并行 */
        @Synchronized
        fun streams(): Int = streams

        /** 最多允许开到几路（用户设的上限；出过风控信号后会降低） */
        @Synchronized
        fun maxStreams(): Int = ceiling()

        /**
         * 用户改了设置：单路最快间隔、最多几路、提速前的观察期。立刻生效，
         * 已经开着的那几路如果超过了新上限，会退回到上限以内
         */
        @Synchronized
        fun reconfigure(minDelayMs: Long, maxStreams: Int, speedUpEvery: Int) {
            floorMs = minDelayMs.coerceIn(ADAPTIVE_MIN_DELAY_MS, ADAPTIVE_MAX_DELAY_MS)
            userMaxStreams = maxStreams.coerceAtLeast(1)
            this.speedUpEvery = speedUpEvery.coerceAtLeast(20)
            if (delayMs < floorMs) delayMs = floorMs
            if (streams > ceiling()) {
                streams = ceiling()
                cleanAtFloor = 0
            }
        }

        /** 下一次请求前等多久：目标间隔 ±20% 抖动 */
        fun nextDelayMs(): Long {
            val d = currentDelayMs()
            return d * (80 + random.nextInt(41)) / 100
        }

        /** 每次正常返回后调用；返回 true 表示节奏变了（提速了，或多开了一路） */
        @Synchronized
        fun recordSuccess(): Boolean {
            cleanStreak++
            if (cleanStreak < speedUpEvery) return false
            cleanStreak = 0
            if (delayMs > floorMs) {
                delayMs = maxOf(floorMs, delayMs * ADAPTIVE_SPEEDUP_NUM / ADAPTIVE_SPEEDUP_DEN)
                cleanAtFloor = 0
                return true
            }
            // 已经到最快间隔：每再稳一阵子就多开一路
            cleanAtFloor += speedUpEvery
            if (cleanAtFloor >= ADAPTIVE_SECOND_STREAM_AFTER && streams < ceiling()) {
                streams++
                cleanAtFloor = 0
                return true
            }
            return false
        }

        /** 出现风控信号：立刻大幅放慢、回到单路，并把路数上限砍一半。返回 true 表示间隔变大了 */
        @Synchronized
        fun recordRisk(): Boolean {
            cleanStreak = 0
            cleanAtFloor = 0
            streams = 1
            learnedMaxStreams = maxOf(1, learnedMaxStreams / 2)
            val before = delayMs
            delayMs = minOf(maxDelayMs, delayMs * ADAPTIVE_RISK_FACTOR)
            return delayMs != before
        }
    }

    /**
     * 线程安全的风控熔断器：
     * - 连续收到 [tripThreshold] 次风控信号即进入冷却期：第一次 [cooldownMs]（默认 3 分钟），
     *   短时间内再次熔断逐次翻倍，最长 [COOLDOWN_MAX_MS]；距上次熔断超过 [COOLDOWN_RESET_MS] 则重新从最短开始；
     * - 任意一次成功响应立即清零连续计数与冷却态；
     * - 自动任务严格遵守冷却期，用户显式点击「拉取/更新评论」可放行一次探测。
     */
    class CircuitBreaker(
        private val tripThreshold: Int = CONSECUTIVE_RISK_TO_TRIP,
        private val cooldownMs: Long = COOLDOWN_MS,
        private val clock: () -> Long = { System.currentTimeMillis() }
    ) {
        private var consecutiveRisk = 0
        private var cooldownUntilMs = 0L
        private var lastReason = ""
        private var trips = 0
        private var lastTripAtMs = 0L

        @Synchronized
        fun recordSuccess() {
            consecutiveRisk = 0
            cooldownUntilMs = 0L
            lastReason = ""
        }

        /** 记录一次风控命中；返回 true 表示刚刚触发（或已处于）熔断冷却 */
        @Synchronized
        fun recordRisk(reason: String, tripImmediately: Boolean = false): Boolean {
            val now = clock()
            // 上一次冷却期已自然结束时，开启新一轮计数窗口（手动探测仍可通过 allowManualProbe 保留单次即熔断）
            if (cooldownUntilMs > 0L && now >= cooldownUntilMs) {
                cooldownUntilMs = 0L
                consecutiveRisk = 0
            }
            // 已经很久没出过信号：这次算新的第一次，暂停时长从头算
            if (trips > 0 && now - lastTripAtMs >= COOLDOWN_RESET_MS) trips = 0
            lastReason = reason
            consecutiveRisk++
            if (tripImmediately || consecutiveRisk >= tripThreshold) {
                trips++
                lastTripAtMs = now
                cooldownUntilMs = now + cooldownForTrip(trips, cooldownMs)
                return true
            }
            return false
        }

        @Synchronized
        fun remainingCooldownMs(): Long = (cooldownUntilMs - clock()).coerceAtLeast(0L)

        @Synchronized
        fun isInCooldown(): Boolean = remainingCooldownMs() > 0L

        @Synchronized
        fun cooldownSummary(): String {
            val rem = remainingCooldownMs()
            if (rem <= 0L) return ""
            val mins = ((rem + 59_999L) / 60_000L).coerceAtLeast(1L)
            val tail = if (lastReason.isNotBlank()) "（$lastReason）" else ""
            return "触发抖音风控保护，已暂停自动抓评约 ${mins} 分钟$tail"
        }

        /** 手动点按钮强行探测前重置连续计数（不直接清掉旧原因，若仍失败会立即重新熔断） */
        @Synchronized
        fun allowManualProbe() {
            consecutiveRisk = (tripThreshold - 1).coerceAtLeast(0)
        }
    }
}
