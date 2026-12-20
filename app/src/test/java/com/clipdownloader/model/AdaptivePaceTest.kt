package com.clipdownloader.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 自适应节奏（[CommentGuard.AdaptivePace]）：从慢起步、连续不出风控信号就提速，出信号就放慢。
 */
class AdaptivePaceTest {

    @Test
    fun speedsUpStepByStep_untilTheFloor_thenOpensASecondStream() {
        val p = CommentGuard.AdaptivePace(random = Random(1))
        assertEquals(400L, p.currentDelayMs())
        assertEquals(1, p.streams())

        // 每 80 次正常返回提一档：400 → 320 → 256 → 204 → 163 → 150（下限）
        val seen = mutableListOf<Long>()
        repeat(80 * 5) { if (p.recordSuccess()) seen += p.currentDelayMs() }
        assertEquals(listOf(320L, 256L, 204L, 163L, 150L), seen)
        assertEquals(1, p.streams())

        // 到最快间隔后再稳 160 次才开第二路：159 次时还不开
        repeat(159) { p.recordSuccess() }
        assertEquals(1, p.streams())
        p.recordSuccess()
        assertEquals(2, p.streams())
    }

    @Test
    fun riskSlowsDownImmediately_andDropsBackToASingleStream() {
        val p = CommentGuard.AdaptivePace(random = Random(1))
        repeat(80 * 5 + 160) { p.recordSuccess() }
        assertEquals(150L, p.currentDelayMs())
        assertEquals(2, p.streams())

        // 一出风控信号：间隔 ×4，立刻回到单路
        assertTrue(p.recordRisk())
        assertEquals(600L, p.currentDelayMs())
        assertEquals(1, p.streams())

        // 连续出信号：一路放慢到上限为止
        repeat(10) { p.recordRisk() }
        assertEquals(CommentGuard.ADAPTIVE_MAX_DELAY_MS, p.currentDelayMs())

        // 出过信号之后要重新连续 80 次正常返回才会再提速
        repeat(79) { assertFalse(p.recordSuccess()) }
        assertTrue(p.recordSuccess())
    }

    @Test
    fun nextDelayJittersWithinTwentyPercent() {
        val p = CommentGuard.AdaptivePace(random = Random(3))
        repeat(200) {
            val d = p.nextDelayMs()
            assertTrue("got $d", d in 320L..480L)
        }
    }

    @Test
    fun opensMoreStreamsOneByOne_upToTheCeiling() {
        val p = CommentGuard.AdaptivePace(random = Random(2))
        assertEquals(8, p.maxStreams())
        // 先爬到最快间隔（400 次），之后每再稳 160 次多开一路
        repeat(400) { p.recordSuccess() }
        assertEquals(1, p.streams())
        repeat(160 * 7) { p.recordSuccess() }
        assertEquals(8, p.streams())
        // 到顶之后再怎么正常返回也不会更多
        repeat(160 * 3) { assertFalse(p.recordSuccess()) }
        assertEquals(8, p.streams())
    }

    @Test
    fun shards_splitAllThreadsBetweenThem_withoutOverlapOrGap() {
        val n = 7165
        for (shardCount in listOf(1, 2, 3, 8)) {
            val owners = (0 until shardCount).map { shard -> (0 until n).count { CommentGuard.belongsToShard(it, shard, shardCount) } }
            assertEquals(n, owners.sum())                                   // 不多不少
            assertEquals(owners.max(), owners.min() + (if (n % shardCount == 0) 0 else 1))   // 各份一样多（最多差 1）
        }
        // 不分片时全部归第 0 份
        assertTrue((0 until n).all { CommentGuard.belongsToShard(it, 0, 1) })
    }

    @Test
    fun reconfigure_appliesUserLimitsImmediately() {
        val p = CommentGuard.AdaptivePace(random = Random(5))
        repeat(400 + 160 * 7) { p.recordSuccess() }
        assertEquals(8, p.streams())
        assertEquals(150L, p.currentDelayMs())

        // 用户把最多路数调成 3：已经开着的路立刻退回到 3，之后最多到 3
        p.reconfigure(minDelayMs = 150L, maxStreams = 3, speedUpEvery = 80)
        assertEquals(3, p.streams())
        assertEquals(3, p.maxStreams())
        repeat(400 + 160 * 10) { p.recordSuccess() }
        assertEquals(3, p.streams())

        // 间隔下限调大到 400：当前间隔立刻抬上去，之后不会比它更快
        p.reconfigure(minDelayMs = 400L, maxStreams = 8, speedUpEvery = 80)
        assertEquals(400L, p.currentDelayMs())
        repeat(400 + 160 * 10) { p.recordSuccess() }
        assertEquals(400L, p.currentDelayMs())
    }

    @Test
    fun reconfigure_longerObservationWindow_slowsDownTheRamp() {
        val slow = CommentGuard.AdaptivePace(random = Random(8))
        slow.reconfigure(minDelayMs = 150L, maxStreams = 8, speedUpEvery = 300)
        // 观察期 300：前 299 次正常返回一档都不提
        repeat(299) { assertFalse(slow.recordSuccess()) }
        assertEquals(400L, slow.currentDelayMs())
        assertTrue(slow.recordSuccess())
        assertEquals(320L, slow.currentDelayMs())

        val normal = CommentGuard.AdaptivePace(random = Random(8))
        repeat(79) { assertFalse(normal.recordSuccess()) }
        assertTrue(normal.recordSuccess())
        assertEquals(320L, normal.currentDelayMs())
    }

    @Test
    fun userCeilingAndLearnedCeiling_bothApply() {
        val p = CommentGuard.AdaptivePace(random = Random(6))
        p.reconfigure(minDelayMs = 150L, maxStreams = 4, speedUpEvery = 80)
        repeat(400 + 160 * 10) { p.recordSuccess() }
        assertEquals(4, p.streams())
        p.recordRisk()                                    // 出过信号：学到的上限 8 → 4，和用户上限取小仍是 4
        assertEquals(4, p.maxStreams())
        p.recordRisk()                                    // 再出：4 → 2
        assertEquals(2, p.maxStreams())
        repeat(400 + 160 * 10) { p.recordSuccess() }
        assertEquals(2, p.streams())
    }

    @Test
    fun riskHalvesTheStreamCeiling_soItDoesNotClimbBack() {
        val p = CommentGuard.AdaptivePace(random = Random(2))
        repeat(400 + 160 * 6) { p.recordSuccess() }
        assertEquals(7, p.streams())
        p.recordRisk()
        assertEquals(1, p.streams())
        assertEquals(4, p.maxStreams())
        // 之后重新往上爬，最多只到 4 路
        repeat(400 + 160 * 10) { p.recordSuccess() }
        assertEquals(4, p.streams())
        // 再出一次信号：上限再砍半
        p.recordRisk()
        assertEquals(2, p.maxStreams())
    }
}
