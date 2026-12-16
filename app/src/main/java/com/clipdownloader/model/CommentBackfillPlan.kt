package com.clipdownloader.model

/**
 * 后台补齐评论的计划（纯 Kotlin、无 Android 依赖，附单元测试）：
 * 决定「哪些作品现在该补主评、哪些该补回复」。
 *
 * 分两个阶段：先把所有作品的**主评**补齐（每个作品最多 5 次请求，很快每个作品都能看到评论），
 * 主评全部补完之后，再给只抓了主评的作品补楼中楼**回复**（每个作品最多 25 次请求，慢）。
 * 同一时刻只推进一个阶段，请求量可预期。
 *
 * 可中断可续传：计划每次按磁盘现状重算（作品有没有评论档案、档案是否标记「主评待补 / 回复待补」），
 * 所以关掉 App、重启手机都不需要保存「任务列表」，下次重算就能接着补。
 */
object CommentBackfillPlan {

    /** 同一个作品连续失败这么多次就不再自动补（手动拉取成功后会清零，重新参与） */
    const val MAX_ATTEMPTS = 2

    data class Item(
        val token: String,
        val platform: Platform,
        /** 作品目录里是否已有 comments.json */
        val hasArchive: Boolean,
        /** 有档案但主评没抓完（被风控 / 网络异常打断） */
        val mainPending: Boolean = false,
        /** 有档案但只抓了主评、回复留待补齐 */
        val repliesPending: Boolean = false,
        val failCount: Int,
        val publishTimeMs: Long = 0L
    )

    data class Plan(
        /** 要补主评的作品（按发布时间新 → 旧） */
        val mainTokens: List<String>,
        /** 要补回复的作品（按发布时间新 → 旧）；只有主评没有待补时才会有内容 */
        val replyTokens: List<String>
    ) {
        val isEmpty: Boolean get() = mainTokens.isEmpty() && replyTokens.isEmpty()
    }

    fun plan(items: List<Item>): Plan {
        val newestFirst = compareByDescending<Item> { it.publishTimeMs }.thenBy { it.token }
        val candidates = items.filter {
            it.platform == Platform.DOUYIN && it.token.isNotBlank() && it.failCount < MAX_ATTEMPTS
        }
        val main = candidates.filter { !it.hasArchive || it.mainPending }.sortedWith(newestFirst).map { it.token }
        if (main.isNotEmpty()) return Plan(main, emptyList())
        val replies = candidates
            .filter { it.hasArchive && it.repliesPending }
            .sortedWith(newestFirst)
            .map { it.token }
        return Plan(emptyList(), replies)
    }
}
