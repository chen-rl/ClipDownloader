package com.clipdownloader.model

import kotlin.random.Random

/**
 * 抖音评论抓取的防风控策略与熔断状态机（纯 Kotlin、无 Android 依赖，附单元测试）。
 *
 * 原则：宁可稳、宁可少抓几页，也绝不把已登录账号或本机 IP 刷进抖音滑块风控：
 * 1. 分入口设闸：单作品下载默认自动抓；主页批量超过阈值（默认 5 个）自动跳过，留到详情页按需拉；
 * 2. 随机抖动限速：翻页、回复、作品间均使用随机区间，避开固定节拍特征；
 * 3. 回复楼层软上限：爆款作品按「置顶 → 点赞高」只展开前 N 个高价值有回复楼层；
 * 4. 熔断冷却：连续 2 次风控信号（HTTP 403/429、200 空体、非 0 status_code）立刻熔断，
 *    丢弃后台排队并冷却 15 分钟；已登录态绝不反复硬撞。
 */
object CommentGuard {

    /** 翻页间隔（毫秒）：模拟正常翻阅节奏 */
    const val PAGE_DELAY_MIN_MS = 900L
    const val PAGE_DELAY_MAX_MS = 1600L

    /** 楼中楼回复请求间隔（毫秒） */
    const val REPLY_DELAY_MIN_MS = 600L
    const val REPLY_DELAY_MAX_MS = 1200L

    /** 全局串行队列中，两个作品之间的冷却间隔（毫秒） */
    const val WORK_GAP_MIN_MS = 2800L
    const val WORK_GAP_MAX_MS = 4800L

    /** 连续多少次风控信号触发熔断 */
    const val CONSECUTIVE_RISK_TO_TRIP = 2

    /** 熔断后自动抓取暂停时长（15 分钟） */
    const val COOLDOWN_MS = 15L * 60L * 1000L

    /** 批量自动抓评判定结果 */
    data class BatchDecision(
        val allowed: Boolean,
        val reason: String = ""
    )

    /**
     * 判断本批下载完成后是否允许后台自动抓评：
     * - 单作品下载（[isProfile] == false）：只要有作品就允许；
     * - 主页批量（[isProfile] == true）：
     *   - [batchLimit] == 0：仅单作品自动抓，主页批量跳过；
     *   - [batchLimit] > 0：仅当本批唯一作品数 ≤ [batchLimit] 才自动抓；
     *   - [batchLimit] < 0：不限制（用户明确放开）。
     */
    fun shouldAutoArchiveBatch(
        isProfile: Boolean,
        uniqueWorkCount: Int,
        batchLimit: Int
    ): BatchDecision {
        if (uniqueWorkCount <= 0) return BatchDecision(false, "本批无待归档作品")
        if (!isProfile) return BatchDecision(true)
        if (batchLimit == 0) {
            return BatchDecision(
                false,
                "主页批量未开启自动抓评（共 $uniqueWorkCount 个作品），可在作品详情切到「评论」页签按需拉取"
            )
        }
        if (batchLimit > 0 && uniqueWorkCount > batchLimit) {
            return BatchDecision(
                false,
                "本批共 $uniqueWorkCount 个作品，超过批量防风控上限（$batchLimit 个），已跳过自动抓评，可在作品详情按需拉取"
            )
        }
        return BatchDecision(true)
    }

    /** 区间随机抖动延迟，保证 min <= 结果 <= max */
    fun jitterMs(minMs: Long, maxMs: Long, random: Random = Random.Default): Long {
        if (maxMs <= minMs) return minMs.coerceAtLeast(0L)
        return minMs + random.nextLong(maxMs - minMs + 1)
    }

    /** 根据主评上限给出每个作品最多展开多少个「有回复的楼层」，防止爆款单作品发出上百次 reply 请求 */
    fun maxReplyThreads(maxComments: Int): Int = when {
        maxComments >= 1000 -> 60
        maxComments >= 300 -> 40
        maxComments >= 100 -> 25
        else -> 15
    }

    /** 单条有回复的楼层最多拉取多少条二级回复 */
    fun maxRepliesPerThread(maxComments: Int): Int = when {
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
     * 线程安全的风控熔断器：
     * - 连续收到 [tripThreshold] 次风控信号即进入 [cooldownMs] 冷却期；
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
            lastReason = reason
            consecutiveRisk++
            if (tripImmediately || consecutiveRisk >= tripThreshold) {
                cooldownUntilMs = now + cooldownMs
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
