package com.clipdownloader.download

import android.app.Activity
import android.os.SystemClock
import com.clipdownloader.App
import com.clipdownloader.download.sign.DouyinRequestSigner
import com.clipdownloader.model.CommentGuard
import com.clipdownloader.model.Platform
import com.clipdownloader.model.PublishTime
import com.clipdownloader.model.WorkComments
import com.clipdownloader.util.LogFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 抖音作品评论、二级回复与评论配图/表情包抓取器（带防风控抖动限速、回复楼层上限与熔断保护）。
 *
 * 经真机实测验证的接口与签名协议：
 * - 一级评论：`GET https://www.douyin.com/aweme/v1/web/comment/list/`
 * - 二级回复：`GET https://www.douyin.com/aweme/v2/web/comment/list/reply/`（v1 返回空体，必须用 v2）
 * - 均复用 [DouyinRequestSigner]（`a_bogus` + `x-secsdk-web-signature`）与
 *   [DouyinWebCookieSeeder] 的网页身份（游客态或应用内登录态 cookie）。
 * - 评论配图（`image_list[].origin_url`）与表情贴纸（`sticker.animate_url` / `static_url`）
 *   同步下载至作品目录下的 `comments_media/`，已有文件自动跳过不重下。
 *
 * 分阶段与可续传：
 * - [Phase.FULL] 一次抓全（主评 + 回复）；[Phase.MAIN] 只抓主评；[Phase.REPLIES] 只补回复；
 * - 抓取被风控 / 网络异常打断时，已抓到的数据照常落盘，并在档案上打「主评待补 / 回复待补」标记
 *   （[WorkComments.Archive.mainPending] / [WorkComments.Archive.repliesPending]），
 *   后台补齐据此接着补，不用从头再来。
 */
class DouyinCommentFetcher {

    /** 这次任务抓哪些 */
    enum class Phase {
        /** 主评 + 回复一次抓完 */
        FULL,
        /** 只抓主评（快），回复留给后台补齐 */
        MAIN,
        /** 只补楼中楼回复（慢），主评沿用已有档案 */
        REPLIES
    }

    data class FetchResult(
        val archive: WorkComments.Archive?,
        val downloadedImages: Int = 0,
        val error: String = "",
        /** true 表示请求过程中触发了风控熔断（队列应立刻停止后续后台自动任务并进入冷却） */
        val riskTripped: Boolean = false,
        /** true 表示请求过程中遇到网络异常（断网 / 超时）——不是风控，也不该算作品失败 */
        val networkError: Boolean = false
    )

    /** 单个楼层的二级回复抓取结果 */
    private class ReplyFetch(
        val replies: List<WorkComments.CommentReply>,
        /** 请求失败而中断（风控 / 网络异常 / 接口报错） */
        val cutShort: Boolean = false,
        /** 中断是因为触发了风控熔断 */
        val tripped: Boolean = false,
        /** 中断是因为网络异常 */
        val networkError: Boolean = false
    )

    /** 一次 HTTP 请求的结果；[networkError] = 抛了网络异常（断网 / 超时），此时 [code] 为 -1 */
    private class HttpResult(val code: Int, val json: JSONObject?, val networkError: Boolean)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * 拉取指定抖音作品的评论、二级回复与配图，合并已有档案并落盘为 `comments.json` + `comments.txt`。
     *
     * @param maxComments 一级评论上限（如 50 / 100 / 300 / 1000）
     * @param maxRepliesPerComment 单条有回复的楼层最多拉取多少条二级回复
     * @param maxReplyThreads 单个作品最多展开多少个有回复楼层（按置顶→点赞高挑选，控爆款请求量）
     * @param activity 可选前台 Activity（缺少 cookie 或游客态 403 时用 WebView 刷新；为空时尝试 [App.currentActivity]）
     * @param circuitBreaker 可选全局熔断器；连续收到风控信号时立即中止翻页并触发冷却
     * @param phase 抓哪些：一次抓全 / 只抓主评 / 只补回复（后台补齐分两步走）
     * @param pace 请求节奏：常规，或后台补齐用的更慢节奏
     */
    suspend fun fetchAndSave(
        awemeId: String,
        workToken: String,
        workDir: File,
        workTitle: String = "",
        workAuthor: String = "",
        maxComments: Int = 100,
        maxRepliesPerComment: Int = defaultRepliesLimit(maxComments),
        maxReplyThreads: Int = CommentGuard.maxReplyThreads(maxComments),
        activity: Activity? = null,
        circuitBreaker: CommentGuard.CircuitBreaker? = null,
        phase: Phase = Phase.FULL,
        pace: CommentGuard.Pace = CommentGuard.Pace.NORMAL,
        onProgress: ((String) -> Unit)? = null,
        /** 每次向评论接口发出请求时回调（队列用它记下「上次请求时刻」，重启后也要隔够间隔） */
        onRequestSent: (() -> Unit)? = null
    ): FetchResult = withContext(Dispatchers.IO) {
        this@DouyinCommentFetcher.onRequestSent = onRequestSent
        val cleanId = awemeId.trim()
        if (cleanId.isBlank()) {
            return@withContext FetchResult(null, error = "缺少抖音作品 ID，无法拉取评论")
        }
        try {
            val existing = WorkComments.load(workDir)
            // 只补回复，但档案已经不在了（被删）：退回一次抓全
            val mode = if (phase == Phase.REPLIES && existing == null) Phase.FULL else phase
            var cookie = obtainCookie(cleanId, activity, forceRefresh = false)
                ?: return@withContext FetchResult(
                    null,
                    error = "无法建立抖音网页身份（请先联网并在应用内打开页面重试）"
                )
            val loggedIn = DouyinWebCookieSeeder.isLoggedIn(cookie)
            val signer = DouyinRequestSigner(DouyinWebCookieSeeder.DESKTOP_UA)
            var refreshedGuest = false
            var riskTripped = false
            var networkError = false

            // 1) 拉取一级评论（分页 + 随机抖动 + 风控熔断）。只补回复时跳过，主评沿用已有档案
            val rawComments = mutableListOf<JSONObject>()
            val seenCids = HashSet<String>()
            var cursor = 0L
            var totalCount = 0
            var truncated = mode == Phase.REPLIES && existing?.truncated == true
            var mainComplete = true
            var page = 1

            while (mode != Phase.REPLIES && page <= MAX_COMMENT_PAGES && rawComments.size < maxComments) {
                onProgress?.invoke("正在拉取评论 ${rawComments.size}/$maxComments…")
                val uifid = uifidOf(cookie) ?: run {
                    return@withContext FetchResult(null, error = "抖音网页身份缺少 uifid，请重新尝试")
                }
                val count = minOf(20, maxComments - rawComments.size).coerceAtLeast(1)
                val pairs = basePairs(uifid) + listOf(
                    "aweme_id" to cleanId,
                    "cursor" to cursor.toString(),
                    "count" to count.toString(),
                    "item_type" to "0",
                    "insert_ids" to "",
                    "whale_cut_token" to "",
                    "cut_version" to "1",
                    "rcFT" to ""
                )
                val signed = signer.signProtectedQuery(pairs, uifid).query
                val res = getJson(COMMENT_LIST_API + "?" + signed, cleanId, cookie, uifid)
                val code = res.code
                val json = res.json
                val status = json?.optInt("status_code", -1) ?: -1

                // 仅游客态允许 403 时静默刷新 1 次网页身份；已登录态绝不反复强刷保护账号
                if (code == 403 && !loggedIn && !refreshedGuest) {
                    refreshedGuest = true
                    LogFile.w(TAG, "游客态评论接口 403，尝试静默刷新一次网页身份 aweme=$cleanId")
                    cookie = obtainCookie(cleanId, activity, forceRefresh = true) ?: return@withContext FetchResult(
                        null,
                        error = "无法建立抖音网页身份（请先联网并在应用内打开页面重试）"
                    )
                    continue
                }
                if (json == null || status != 0) {
                    if (res.networkError) networkError = true
                    val isRisk = CommentGuard.isRiskResponse(code, json != null, status)
                    val reason = when {
                        res.networkError -> "网络异常"
                        code == 403 || code == 429 -> "HTTP $code"
                        code == 200 && json == null -> "HTTP 200 空体"
                        status != 0 && json != null -> "status=$status"
                        else -> "HTTP $code"
                    }
                    LogFile.w(TAG, "拉取一级评论失败 aweme=$cleanId page=$page $reason risk=$isRisk")
                    if (isRisk && circuitBreaker != null) {
                        val immediate = loggedIn && (code == 403 || code == 429)
                        if (circuitBreaker.recordRisk(reason, tripImmediately = immediate)) {
                            riskTripped = true
                        }
                    }
                    // 被打断：已抓到的评论照常落盘并标记「主评待补」，后台补齐会接着补
                    mainComplete = false
                    truncated = true
                    if (rawComments.isEmpty()) {
                        val msg = when {
                            riskTripped && circuitBreaker != null -> circuitBreaker.cooldownSummary()
                            res.networkError -> "网络不可用，暂时无法拉取评论"
                            else -> "抖音评论接口无响应（$reason），请稍后重试"
                        }
                        return@withContext FetchResult(
                            null,
                            error = msg,
                            riskTripped = riskTripped,
                            networkError = res.networkError
                        )
                    }
                    break
                }

                circuitBreaker?.recordSuccess()
                if (totalCount == 0) totalCount = json.optInt("total", 0)
                val arr = json.optJSONArray("comments")
                if (arr == null || arr.length() == 0) break
                var added = 0
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val cid = obj.optString("cid")
                    if (cid.isNotBlank() && seenCids.add(cid)) {
                        rawComments.add(obj)
                        added++
                    }
                }
                val hasMore = json.optInt("has_more", 0) == 1
                val nextCursor = json.optLong("cursor", -1L)
                if (!hasMore) break
                if (rawComments.size >= maxComments) {
                    truncated = true
                    break
                }
                if (added == 0 || nextCursor <= cursor) {
                    // 游标不动了，剩下的拿不到
                    truncated = true
                    break
                }
                cursor = nextCursor
                page++
                delay(CommentGuard.pageDelayMs(pace))
            }

            // 2) 楼中楼回复：挑「有回复的楼层」，按置顶 → 点赞高展开前 N 个。
            //    只补回复时主评来自已有档案，已经有回复的楼层（上次补到一半）跳过，接着补剩下的
            val repliesByParent = HashMap<String, List<WorkComments.CommentReply>>()
            var repliesPending = false
            val replyCandidates = existing?.takeIf { mode == Phase.REPLIES }?.comments?.mapIndexedNotNull { idx, c ->
                if (c.id.isBlank() || c.replyTotal <= 0 || c.replies.isNotEmpty()) null
                else CommentGuard.ReplyCandidate(c.id, c.isPinned, c.likeCount, c.replyTotal, idx)
            } ?: rawComments.mapIndexedNotNull { idx, obj ->
                val cid = obj.optString("cid")
                val rt = obj.optInt("reply_comment_total", 0)
                if (cid.isBlank() || rt <= 0) null
                else CommentGuard.ReplyCandidate(
                    id = cid,
                    isPinned = obj.optInt("stick_position", 0) > 0,
                    likeCount = obj.optLong("digg_count", 0L),
                    replyTotal = rt,
                    orderIndex = idx
                )
            }
            // 只补回复但没有楼层可补、档案也没标「待补」：什么都不用做
            if (mode == Phase.REPLIES && replyCandidates.isEmpty() && existing?.repliesPending != true) {
                return@withContext FetchResult(existing)
            }
            when {
                // 只抓主评：回复留给后台补齐
                mode == Phase.MAIN -> repliesPending = replyCandidates.isNotEmpty()
                // 主评阶段就被打断了：回复一条都没抓
                riskTripped || networkError -> repliesPending = replyCandidates.isNotEmpty()
                maxRepliesPerComment > 0 && maxReplyThreads > 0 -> {
                    val selectedIds = CommentGuard.selectReplyThreads(replyCandidates, maxReplyThreads)
                    if (selectedIds.size < replyCandidates.size) truncated = true
                    val uifid = uifidOf(cookie)
                    if (uifid != null && selectedIds.isNotEmpty()) {
                        for ((idx, cid) in selectedIds.withIndex()) {
                            // 楼层之间隔开；紧接着主评翻页的第一个楼层也隔开（只补回复的第一个请求前面已经有作品间隔）
                            if (idx > 0 || mode != Phase.REPLIES) {
                                delay(CommentGuard.replyDelayMs(pace))
                            }
                            onProgress?.invoke("正在拉取回复 ${idx + 1}/${selectedIds.size}…")
                            val rf = fetchReplies(
                                signer, cleanId, cid, maxRepliesPerComment, cookie, uifid, loggedIn, circuitBreaker, pace
                            )
                            if (rf.networkError) networkError = true
                            if (rf.tripped) riskTripped = true
                            if (rf.replies.isNotEmpty()) repliesByParent[cid] = rf.replies
                            if (rf.cutShort) {
                                truncated = true
                                // 后面还有楼层没展开：标记「回复待补」，后台补齐接着补
                                repliesPending = idx + 1 < selectedIds.size
                                LogFile.w(
                                    TAG,
                                    "拉取二级回复中断（风控=$riskTripped 网络=$networkError），" +
                                        "保留已抓数据 aweme=$cleanId，剩余 ${selectedIds.size - idx - 1} 个楼层待补"
                                )
                                break
                            }
                        }
                    }
                }
            }

            // 3) 转换成领域模型 + 收集评论与回复配图并下载到 comments_media/
            val mDir = WorkComments.mediaDir(workDir)
            var downloadedImages = 0
            val totalMediaEstimate = (if (mode == Phase.REPLIES) 0 else rawComments.sumOf { countMedia(it) }) +
                repliesByParent.values.sumOf { list -> list.sumOf { it.media.size } }
            var mediaIdx = 0

            fun downloadCommentMedia(cid: String, mediaList: List<WorkComments.CommentMedia>): List<WorkComments.CommentMedia> {
                if (mediaList.isEmpty()) return emptyList()
                return mediaList.mapIndexed { idx, m ->
                    mediaIdx++
                    if (totalMediaEstimate > 0) {
                        onProgress?.invoke("正在下载评论配图 $mediaIdx/$totalMediaEstimate…")
                    }
                    val rel = downloadMediaFile(mDir, cid, idx, m)
                    if (rel != null) {
                        downloadedImages++
                        m.copy(localPath = rel)
                    } else m
                }
            }

            val parsedComments = if (mode == Phase.REPLIES) {
                // 只补回复：主评（文案、配图、已抓过的回复）原样沿用，只给这次展开的楼层挂上回复
                existing!!.comments.map { c ->
                    val reps = repliesByParent[c.id] ?: return@map c
                    c.copy(
                        replyTotal = maxOf(c.replyTotal, reps.size),
                        replies = reps.map { r ->
                            if (r.media.isEmpty()) r else r.copy(media = downloadCommentMedia(r.id, r.media))
                        }
                    )
                }
            } else {
                rawComments.map { obj ->
                    val cid = obj.optString("cid")
                    val rawMedia = extractMedia(obj)
                    val savedMedia = downloadCommentMedia(cid, rawMedia)
                    val replies = repliesByParent[cid].orEmpty().map { r ->
                        if (r.media.isEmpty()) r
                        else r.copy(media = downloadCommentMedia(r.id, r.media))
                    }
                    parseComment(obj, savedMedia, replies)
                }
            }

            val incoming = if (mode == Phase.REPLIES) {
                existing!!.copy(
                    comments = parsedComments,
                    fetchedAt = System.currentTimeMillis(),
                    truncated = truncated,
                    repliesPending = repliesPending
                )
            } else {
                WorkComments.Archive(
                    schemaVersion = WorkComments.SCHEMA_VERSION,
                    platform = Platform.DOUYIN,
                    workId = cleanId,
                    workToken = workToken,
                    workTitle = workTitle,
                    workAuthor = workAuthor,
                    fetchedAt = System.currentTimeMillis(),
                    totalCount = maxOf(totalCount, parsedComments.size + parsedComments.sumOf { it.replies.size }),
                    truncated = truncated,
                    comments = parsedComments,
                    mainPending = !mainComplete,
                    repliesPending = repliesPending
                )
            }

            // 4) 与旧档案按 ID 合并（保留历史已删评论与旧配图）后同时写 comments.json + comments.txt
            val merged = WorkComments.merge(existing, incoming)
            WorkComments.save(workDir, merged)

            LogFile.d(
                TAG,
                "评论已保存 aweme=$cleanId：主评 ${merged.comments.size} 条，含回复共 ${merged.savedItemCount()} 条，" +
                    "本次配图 $downloadedImages 张（平台总计 ${merged.totalCount}；主评待补=${merged.mainPending}，" +
                    "回复待补=$repliesPending，熔断=$riskTripped，网络异常=$networkError）"
            )
            FetchResult(
                archive = merged,
                downloadedImages = downloadedImages,
                error = if (riskTripped && circuitBreaker != null) circuitBreaker.cooldownSummary() else "",
                riskTripped = riskTripped,
                networkError = networkError
            )
        } catch (e: Exception) {
            LogFile.e(TAG, "抓取抖音评论异常 aweme=$cleanId", e)
            FetchResult(null, error = "抓取评论异常：${e.javaClass.simpleName}")
        }
    }

    /** 拉取某条一级评论下的二级回复（v2 接口） */
    private suspend fun fetchReplies(
        signer: DouyinRequestSigner,
        awemeId: String,
        commentId: String,
        maxReplies: Int,
        cookie: String,
        uifid: String,
        loggedIn: Boolean,
        circuitBreaker: CommentGuard.CircuitBreaker?,
        pace: CommentGuard.Pace
    ): ReplyFetch {
        val out = mutableListOf<WorkComments.CommentReply>()
        val seen = HashSet<String>()
        var cursor = 0L
        var page = 1
        while (out.size < maxReplies && page <= MAX_REPLY_PAGES) {
            val count = minOf(20, maxReplies - out.size).coerceAtLeast(1)
            val pairs = basePairs(uifid) + listOf(
                "item_id" to awemeId,
                "comment_id" to commentId,
                "cursor" to cursor.toString(),
                "count" to count.toString(),
                "item_type" to "0",
                "whale_cut_token" to "",
                "cut_version" to "1"
            )
            val signed = signer.signProtectedQuery(pairs, uifid).query
            val res = getJson(COMMENT_REPLY_V2_API + "?" + signed, awemeId, cookie, uifid)
            val code = res.code
            val json = res.json
            val status = json?.optInt("status_code", -1) ?: -1
            if (json == null || status != 0) {
                val isRisk = CommentGuard.isRiskResponse(code, json != null, status)
                LogFile.w(
                    TAG,
                    "拉取二级回复失败 cid=$commentId page=$page HTTP=$code status=$status " +
                        "risk=$isRisk 网络=${res.networkError}"
                )
                var tripped = false
                if (isRisk && circuitBreaker != null) {
                    val immediate = loggedIn && (code == 403 || code == 429)
                    if (circuitBreaker.recordRisk("回复 HTTP $code", tripImmediately = immediate)) {
                        tripped = true
                    }
                }
                return ReplyFetch(out, cutShort = true, tripped = tripped, networkError = res.networkError)
            }
            circuitBreaker?.recordSuccess()
            val arr = json.optJSONArray("comments") ?: break
            if (arr.length() == 0) break
            var added = 0
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val rid = r.optString("cid")
                if (rid.isBlank() || !seen.add(rid)) continue
                out.add(parseReply(r))
                added++
            }
            val hasMore = json.optInt("has_more", 0) == 1
            val nextCursor = json.optLong("cursor", -1L)
            if (!hasMore || added == 0 || nextCursor <= cursor) break
            cursor = nextCursor
            page++
            delay(CommentGuard.replyDelayMs(pace))
        }
        return ReplyFetch(out)
    }

    private fun parseComment(
        obj: JSONObject,
        media: List<WorkComments.CommentMedia>,
        replies: List<WorkComments.CommentReply>
    ): WorkComments.Comment {
        val user = obj.optJSONObject("user")
        return WorkComments.Comment(
            id = obj.optString("cid"),
            userName = user?.optString("nickname").orEmpty(),
            userId = user?.optString("uid").orEmpty(),
            avatarUrl = firstUrl(user?.optJSONObject("avatar_thumb")),
            isAuthor = isAuthorComment(obj),
            isPinned = obj.optInt("stick_position", 0) > 0,
            authorLiked = isAuthorLiked(obj),
            ipLabel = obj.optString("ip_label"),
            text = obj.optString("text"),
            likeCount = obj.optLong("digg_count", 0L),
            createTimeMs = PublishTime.toMillis(obj.optLong("create_time", 0L)),
            replyTotal = obj.optInt("reply_comment_total", replies.size),
            media = media,
            replies = replies
        )
    }

    private fun parseReply(obj: JSONObject): WorkComments.CommentReply {
        val user = obj.optJSONObject("user")
        val replyToId = obj.optString("reply_to_reply_id")
        val replyToUser = if (replyToId.isNotBlank() && replyToId != "0") {
            obj.optString("reply_to_username")
        } else ""
        return WorkComments.CommentReply(
            id = obj.optString("cid"),
            userName = user?.optString("nickname").orEmpty(),
            userId = user?.optString("uid").orEmpty(),
            avatarUrl = firstUrl(user?.optJSONObject("avatar_thumb")),
            replyToUser = replyToUser,
            isAuthor = isAuthorComment(obj),
            authorLiked = isAuthorLiked(obj),
            ipLabel = obj.optString("ip_label"),
            text = obj.optString("text"),
            likeCount = obj.optLong("digg_count", 0L),
            createTimeMs = PublishTime.toMillis(obj.optLong("create_time", 0L)),
            media = extractMedia(obj)
        )
    }

    private fun isAuthorComment(obj: JSONObject): Boolean {
        if (obj.optInt("label_type", -1) == 1) return true
        if (obj.optString("label_text") == "作者") return true
        val labels = obj.optJSONArray("label_list") ?: return false
        for (i in 0 until labels.length()) {
            val l = labels.optJSONObject(i) ?: continue
            if (l.optInt("type", -1) == 1 || l.optString("text") == "作者") return true
        }
        return false
    }

    private fun isAuthorLiked(obj: JSONObject): Boolean {
        if (obj.optBoolean("is_author_digged", false)) return true
        val labels = obj.optJSONArray("label_list") ?: return false
        for (i in 0 until labels.length()) {
            val l = labels.optJSONObject(i) ?: continue
            if (l.optInt("type", -1) == 20 || l.optString("text").contains("作者赞过")) return true
        }
        return false
    }

    private fun countMedia(obj: JSONObject): Int {
        val imgs = obj.optJSONArray("image_list")?.length() ?: 0
        val stk = if (obj.optJSONObject("sticker") != null) 1 else 0
        return imgs + stk
    }

    /** 提取评论或回复附带的所有图片（origin_url 优先）与贴纸表情（animate_url 优先） */
    private fun extractMedia(obj: JSONObject): List<WorkComments.CommentMedia> {
        val out = mutableListOf<WorkComments.CommentMedia>()
        val imgs = obj.optJSONArray("image_list")
        if (imgs != null) {
            for (i in 0 until imgs.length()) {
                val item = imgs.optJSONObject(i) ?: continue
                val url = firstUrl(item.optJSONObject("origin_url"))
                    .ifBlank { firstUrl(item.optJSONObject("medium_url")) }
                    .ifBlank { firstUrl(item.optJSONObject("download_url")) }
                    .ifBlank { firstUrl(item.optJSONObject("thumb_url")) }
                if (url.isNotBlank()) out.add(WorkComments.CommentMedia(url = url, isSticker = false))
            }
        }
        val sticker = obj.optJSONObject("sticker")
        if (sticker != null) {
            val url = firstUrl(sticker.optJSONObject("animate_url"))
                .ifBlank { firstUrl(sticker.optJSONObject("static_url")) }
            if (url.isNotBlank()) out.add(WorkComments.CommentMedia(url = url, isSticker = true))
        }
        return out
    }

    private fun firstUrl(urlObj: JSONObject?): String {
        val arr: JSONArray = urlObj?.optJSONArray("url_list") ?: return ""
        for (i in 0 until arr.length()) {
            val u = arr.optString(i)
            if (u.startsWith("http")) return u
        }
        return ""
    }

    private fun downloadMediaFile(
        mediaDir: File,
        cid: String,
        idx: Int,
        media: WorkComments.CommentMedia
    ): String? {
        if (media.url.isBlank()) return null
        val prefix = if (media.isSticker) "s_${cid}_$idx" else "c_${cid}_$idx"
        if (mediaDir.exists()) {
            mediaDir.listFiles()?.firstOrNull { it.isFile && it.name.startsWith("$prefix.") && it.length() > 0L }
                ?.let { return "${WorkComments.MEDIA_DIR_NAME}/${it.name}" }
        }
        val tmp = File(mediaDir, "$prefix.tmp")
        return try {
            if (!mediaDir.exists()) mediaDir.mkdirs()
            val req = Request.Builder()
                .url(media.url)
                .header("User-Agent", DouyinWebCookieSeeder.DESKTOP_UA)
                .header("Referer", "https://www.douyin.com/")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    LogFile.w(TAG, "评论配图下载失败 HTTP ${resp.code} cid=$cid")
                    return null
                }
                val body = resp.body ?: return null
                val contentLen = body.contentLength()
                if (contentLen > MAX_MEDIA_BYTES) {
                    LogFile.w(TAG, "评论配图过大（$contentLen B），跳过 cid=$cid")
                    return null
                }
                var written = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            written += n
                            if (written > MAX_MEDIA_BYTES) {
                                tmp.delete()
                                return null
                            }
                            output.write(buf, 0, n)
                        }
                    }
                }
                if (written <= 0L) {
                    tmp.delete()
                    return null
                }
            }
            val ext = sniffExt(tmp)
            val target = File(mediaDir, "$prefix.$ext")
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            "${WorkComments.MEDIA_DIR_NAME}/${target.name}"
        } catch (e: Exception) {
            tmp.delete()
            LogFile.w(TAG, "评论配图下载异常 cid=$cid: ${e.message}")
            null
        }
    }

    private fun sniffExt(file: File): String = try {
        val h = ByteArray(16)
        val n = file.inputStream().use { it.read(h) }
        when {
            n >= 4 && h[0] == 0x89.toByte() && h[1] == 'P'.code.toByte() && h[2] == 'N'.code.toByte() -> "png"
            n >= 4 && h[0] == 'G'.code.toByte() && h[1] == 'I'.code.toByte() && h[2] == 'F'.code.toByte() -> "gif"
            n >= 12 && h[0] == 'R'.code.toByte() && h[1] == 'I'.code.toByte() &&
                h[8] == 'W'.code.toByte() && h[9] == 'E'.code.toByte() -> "webp"
            n >= 12 && h[4] == 'f'.code.toByte() && h[5] == 't'.code.toByte() &&
                h[6] == 'y'.code.toByte() && h[7] == 'p'.code.toByte() -> "heic"
            else -> "jpg"
        }
    } catch (_: Exception) {
        "jpg"
    }

    private suspend fun obtainCookie(awemeId: String, activity: Activity?, forceRefresh: Boolean): String? {
        if (!forceRefresh) {
            val cached = DouyinWebCookieSeeder.currentCookie()
            if (DouyinWebCookieSeeder.hasIdentity(cached)) return cached
        }
        val act = activity ?: App.currentActivity() ?: return null
        return try {
            DouyinWebCookieSeeder.ensureIdentity(
                act,
                "https://www.douyin.com/video/$awemeId",
                forceRefresh = forceRefresh
            )
        } catch (e: Exception) {
            LogFile.w(TAG, "获取抖音网页身份异常: ${e.message}")
            null
        }
    }

    private fun uifidOf(cookie: String): String? =
        DouyinWebCookieSeeder.cookieValue(cookie, "UIFID")
            ?: DouyinWebCookieSeeder.cookieValue(cookie, "UIFID_TEMP")

    /** 每次向评论接口发出请求时回调（队列用来记「上次请求时刻」） */
    @Volatile private var onRequestSent: (() -> Unit)? = null

    /** 上一次请求发出的时刻（elapsedRealtime 毫秒），只用来在日志里体现请求间隔 */
    @Volatile private var lastRequestAt = 0L

    private fun getJson(url: String, awemeId: String, cookie: String, uifid: String): HttpResult {
        val startedAt = SystemClock.elapsedRealtime()
        val sinceLast = if (lastRequestAt == 0L) -1L else startedAt - lastRequestAt
        lastRequestAt = startedAt
        onRequestSent?.invoke()
        val kind = if (url.contains("/reply/")) "回复接口" else "评论接口"
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DouyinWebCookieSeeder.DESKTOP_UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "https://www.douyin.com/video/$awemeId")
                .header("x-tt-argus", "1")
                .header("uifid", uifid)
                .header("Cookie", cookie)
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val json = try {
                    if (body.isNotBlank()) JSONObject(body) else null
                } catch (_: Exception) {
                    null
                }
                HttpResult(resp.code, json, networkError = false).also { logRequest(kind, it, startedAt, sinceLast) }
            }
        } catch (e: Exception) {
            // 断网 / 超时等 IO 异常：算网络异常（后台补齐暂停一会儿再试），不算风控也不算作品失败
            val isNetwork = e is IOException
            LogFile.w(TAG, "请求抖音评论异常: ${e.javaClass.simpleName}: ${e.message}（网络异常=$isNetwork）")
            HttpResult(-1, null, networkError = isNetwork).also { logRequest(kind, it, startedAt, sinceLast) }
        }
    }

    /** 每次请求留一行日志：状态码、耗时、距上一次请求多久——核对限速节奏用 */
    private fun logRequest(kind: String, res: HttpResult, startedAt: Long, sinceLast: Long) {
        LogFile.d(
            TAG,
            "$kind HTTP=${res.code} status=${res.json?.optInt("status_code", -1) ?: -1} " +
                "耗时${SystemClock.elapsedRealtime() - startedAt}ms 距上次请求=" +
                (if (sinceLast < 0L) "首次" else "${sinceLast}ms")
        )
    }

    private fun basePairs(uifid: String): List<Pair<String, String>> {
        val chrome = "159.0.0.0"
        return listOf(
            "device_platform" to "webapp", "aid" to "6383", "channel" to "channel_pc_web",
            "update_version_code" to "170400", "pc_client_type" to "1", "pc_libra_divert" to "Windows",
            "support_h265" to "0", "support_dash" to "0", "version_code" to "290100",
            "version_name" to "29.1.0", "cookie_enabled" to "true", "screen_width" to "1920",
            "screen_height" to "1080", "browser_language" to "zh-CN", "browser_platform" to "Win32",
            "browser_name" to "Chrome", "browser_version" to chrome, "browser_online" to "true",
            "engine_name" to "Blink", "engine_version" to chrome, "os_name" to "Windows",
            "os_version" to "10", "cpu_core_num" to "12", "device_memory" to "8",
            "platform" to "PC", "downlink" to "10", "effective_type" to "4g", "round_trip_time" to "50",
            "uifid" to uifid
        )
    }

    companion object {
        private const val TAG = "DouyinCommentFetcher"
        private const val COMMENT_LIST_API = "https://www.douyin.com/aweme/v1/web/comment/list/"
        private const val COMMENT_REPLY_V2_API = "https://www.douyin.com/aweme/v2/web/comment/list/reply/"
        private const val MAX_COMMENT_PAGES = 60
        private const val MAX_REPLY_PAGES = 10
        private const val MAX_MEDIA_BYTES = 15L * 1024 * 1024

        /** 根据一级评论上限给出合适的单楼二级回复上限 */
        fun defaultRepliesLimit(maxComments: Int): Int = CommentGuard.maxRepliesPerThread(maxComments)
    }
}
