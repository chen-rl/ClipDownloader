package com.clipdownloader.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 评论防风控策略与熔断状态机（[CommentGuard]）单元测试。
 */
class CommentGuardTest {

    @Test
    fun shouldAutoArchiveBatch_gatesProfileBatchesWhileAllowingSingleWorks() {
        // 单作品不受主页批量上限限制（即便是 0 = 仅单作品自动）
        assertTrue(CommentGuard.shouldAutoArchiveBatch(isProfile = false, uniqueWorkCount = 1, batchLimit = 0).allowed)
        assertTrue(CommentGuard.shouldAutoArchiveBatch(isProfile = false, uniqueWorkCount = 1, batchLimit = 5).allowed)

        // 主页批量：默认上限 5
        assertTrue(CommentGuard.shouldAutoArchiveBatch(isProfile = true, uniqueWorkCount = 5, batchLimit = 5).allowed)
        val blocked = CommentGuard.shouldAutoArchiveBatch(isProfile = true, uniqueWorkCount = 6, batchLimit = 5)
        assertFalse(blocked.allowed)
        assertTrue(blocked.reason.contains("6"))

        // 上限 0：主页批量即便是 1 个也不自动抓
        assertFalse(CommentGuard.shouldAutoArchiveBatch(isProfile = true, uniqueWorkCount = 1, batchLimit = 0).allowed)

        // 上限 -1：不限
        assertTrue(CommentGuard.shouldAutoArchiveBatch(isProfile = true, uniqueWorkCount = 100, batchLimit = -1).allowed)
    }

    @Test
    fun jitterMs_alwaysWithinBounds() {
        val rng = Random(42)
        repeat(50) {
            val v = CommentGuard.jitterMs(900L, 1600L, rng)
            assertTrue("got $v", v in 900L..1600L)
        }
        assertEquals(500L, CommentGuard.jitterMs(500L, 500L, rng))
        assertEquals(500L, CommentGuard.jitterMs(500L, 300L, rng))
    }

    @Test
    fun selectReplyThreads_prioritizesPinnedThenLikesAndCapsCount() {
        val candidates = listOf(
            CommentGuard.ReplyCandidate("c1", isPinned = false, likeCount = 10, replyTotal = 3, orderIndex = 0),
            CommentGuard.ReplyCandidate("c2", isPinned = false, likeCount = 500, replyTotal = 5, orderIndex = 1),
            CommentGuard.ReplyCandidate("c3", isPinned = true, likeCount = 1, replyTotal = 2, orderIndex = 2),
            CommentGuard.ReplyCandidate("c4", isPinned = false, likeCount = 100, replyTotal = 0, orderIndex = 3),
            CommentGuard.ReplyCandidate("c5", isPinned = false, likeCount = 100, replyTotal = 4, orderIndex = 4)
        )
        assertEquals(listOf("c3", "c2", "c5"), CommentGuard.selectReplyThreads(candidates, maxThreads = 3))
        assertEquals(emptyList<String>(), CommentGuard.selectReplyThreads(candidates, maxThreads = 0))
    }

    @Test
    fun isRiskResponse_identifiesHttpAndEmptyBodySignals() {
        assertTrue(CommentGuard.isRiskResponse(403, hasValidJson = false, statusCode = -1))
        assertTrue(CommentGuard.isRiskResponse(429, hasValidJson = false, statusCode = -1))
        assertTrue(CommentGuard.isRiskResponse(200, hasValidJson = false, statusCode = -1))
        assertTrue(CommentGuard.isRiskResponse(200, hasValidJson = true, statusCode = 2154))
        assertFalse(CommentGuard.isRiskResponse(200, hasValidJson = true, statusCode = 0))
        // 纯断网/超时（httpCode=-1）不算风控熔断，避免无网误熔断 15 分钟
        assertFalse(CommentGuard.isRiskResponse(-1, hasValidJson = false, statusCode = -1))
    }

    @Test
    fun circuitBreaker_tripsAfterConsecutiveRisksAndExpiresAfterCooldown() {
        var now = 1_000_000L
        val cb = CommentGuard.CircuitBreaker(tripThreshold = 2, cooldownMs = 60_000L) { now }

        assertFalse(cb.isInCooldown())
        // 第 1 次风控：未达阈值
        assertFalse(cb.recordRisk("HTTP 200 空体"))
        assertFalse(cb.isInCooldown())
        // 第 2 次连续风控：熔断
        assertTrue(cb.recordRisk("HTTP 403"))
        assertTrue(cb.isInCooldown())
        assertEquals(60_000L, cb.remainingCooldownMs())
        assertTrue(cb.cooldownSummary().contains("1 分钟"))

        // 冷却未过仍处于冷却中
        now += 30_000L
        assertTrue(cb.isInCooldown())

        // 冷却期过自动解除
        now += 30_001L
        assertFalse(cb.isInCooldown())
        assertEquals("", cb.cooldownSummary())

        // 成功响应重置计数
        assertFalse(cb.recordRisk("空体"))
        cb.recordSuccess()
        assertFalse(cb.recordRisk("空体"))
        assertFalse(cb.isInCooldown())
    }
}
