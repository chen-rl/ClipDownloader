package com.clipdownloader.model

import com.google.gson.GsonBuilder
import com.google.gson.stream.JsonReader
import java.io.File
import java.io.FileReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 作品评论与二级回复的数据模型、落盘归档（`comments.json` + `comments.txt` + `comments_media/`）、
 * 增量合并、排序筛选与清理工具。纯 Kotlin、不依赖 Android，附完整单元测试。
 *
 * 命名设计：
 * - `comments.json` / `comments.txt` 不带 `_<10位标识>` 后缀，不会被 [WorkLayout.tokenOf] 或
 *   [LibraryWorks] 当作媒体文件混入文件网格，也不会干扰本地去重扫描；
 * - 评论配图与表情包存在作品目录下的 `comments_media/` 子目录，[CommentMedia.localPath]
 *   存相对作品目录的路径（如 `comments_media/c_77088_0.png`），整个作品文件夹搬到电脑也依然有效。
 */
object WorkComments {

    const val SCHEMA_VERSION = 1
    const val JSON_FILE_NAME = "comments.json"
    const val TXT_FILE_NAME = "comments.txt"
    const val SUMMARY_FILE_NAME = "comments.summary"
    const val MEDIA_DIR_NAME = "comments_media"

    private val prettyGson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val plainGson = GsonBuilder().create()

    /** 评论或回复附带的图片 / 表情包 */
    data class CommentMedia(
        /** 原始远程地址（离线文件缺失时的兜底） */
        val url: String = "",
        /** 相对作品目录的本地路径，如 `comments_media/c_123_0.png`；未下载为空 */
        val localPath: String = "",
        /** true = 表情贴纸（sticker），false = 评论配图（image_list） */
        val isSticker: Boolean = false
    )

    /** 二级回复（楼中楼） */
    data class CommentReply(
        val id: String = "",
        val userName: String = "",
        val userId: String = "",
        val avatarUrl: String = "",
        /** 楼中楼回复他人时的对方昵称；直接回复主评时为空 */
        val replyToUser: String = "",
        val isAuthor: Boolean = false,
        val authorLiked: Boolean = false,
        val ipLabel: String = "",
        val text: String = "",
        val likeCount: Long = 0L,
        val createTimeMs: Long = 0L,
        val media: List<CommentMedia> = emptyList()
    )

    /** 一级评论 */
    data class Comment(
        val id: String = "",
        val userName: String = "",
        val userId: String = "",
        val avatarUrl: String = "",
        val isAuthor: Boolean = false,
        val isPinned: Boolean = false,
        val authorLiked: Boolean = false,
        val ipLabel: String = "",
        val text: String = "",
        val likeCount: Long = 0L,
        val createTimeMs: Long = 0L,
        /** 平台标称的回复总数（可能大于实际已拉取的 [replies] 数） */
        val replyTotal: Int = 0,
        /** 这条评论下的回复已经翻到底（或到了用户设的上限）；false = 还没展开过，或没翻完 */
        val repliesDone: Boolean = false,
        val media: List<CommentMedia> = emptyList(),
        val replies: List<CommentReply> = emptyList()
    )

    /** 单个作品的评论档案（直接序列化为 `comments.json`） */
    data class Archive(
        val schemaVersion: Int = SCHEMA_VERSION,
        val platform: Platform = Platform.DOUYIN,
        val workId: String = "",
        val workToken: String = "",
        val workTitle: String = "",
        val workAuthor: String = "",
        val fetchedAt: Long = 0L,
        /** 平台标称总评论数（可能含折叠/未拉完条目） */
        val totalCount: Int = 0,
        /** 是否因抓取上限或接口风控未抓完全部评论 */
        val truncated: Boolean = false,
        val comments: List<Comment> = emptyList(),
        /** 主评没抓完（被风控或网络异常打断），后台补齐会接着补 */
        val mainPending: Boolean = false,
        /** 主评列表已经翻到底（接口说没有更多了）。旧版本存的档案没有这个标记，会被当作需要再翻一遍 */
        val mainDone: Boolean = false,
        /** 抓主评时用的上限（[com.clipdownloader.model.CommentGuard.LIMIT_ALL] = 不限）：
         *  后来把上限调大了，按小上限抓过的档案要再翻一遍补到新范围 */
        val mainLimit: Int = CommentGuard.LIMIT_ALL,
        /** 只抓了主评，楼中楼回复留给后台慢速补齐 */
        val repliesPending: Boolean = false
    ) {
        /** 本地实际保存的一级评论 + 二级回复总条数 */
        fun savedItemCount(): Int = comments.size + comments.sumOf { it.replies.size }

        /** 本地实际保存的评论配图/贴纸数量 */
        fun savedMediaCount(): Int =
            comments.sumOf { c ->
                c.media.count { it.localPath.isNotBlank() } +
                    c.replies.sumOf { r -> r.media.count { it.localPath.isNotBlank() } }
            }

        /** 还没翻到底的「有回复的楼层」数：后台补齐按它判断回复补没补完 */
        fun pendingReplyThreads(): Int = comments.count { it.replyTotal > 0 && !it.repliesDone }
    }

    /** 供作品库卡片列表快速读取的轻量摘要 */
    data class Summary(
        val savedCount: Int = 0,
        val totalCount: Int = 0,
        val workId: String = "",
        /** 作品目录里确实有 comments.json */
        val present: Boolean = false,
        val mainPending: Boolean = false,
        val mainDone: Boolean = false,
        val mainLimit: Int = 0,
        val repliesPending: Boolean = false,
        /** 还没翻到底的「有回复的楼层」数 */
        val pendingThreads: Int = 0,
        val truncated: Boolean = false
    )

    fun jsonFile(workDir: File): File = File(workDir, JSON_FILE_NAME)
    fun txtFile(workDir: File): File = File(workDir, TXT_FILE_NAME)

    /** 摘要文件：作品库扫描、后台补齐只读它，不用把动辄几 MB 的 comments.json 整个解析一遍 */
    fun summaryFile(workDir: File): File = File(workDir, SUMMARY_FILE_NAME)
    fun mediaDir(workDir: File): File = File(workDir, MEDIA_DIR_NAME)

    /** 把相对路径 [localPath] 解析成作品目录里的实际文件（越界或为空返回 null） */
    fun resolveMediaFile(workDir: File, localPath: String): File? {
        val rel = localPath.trim().replace('\\', '/')
        if (rel.isBlank() || rel.startsWith("/") || rel.contains("..")) return null
        val f = File(workDir, rel)
        return if (f.exists() && f.isFile) f else null
    }

    /**
     * 从作品目录读取 `comments.json`，不存在或损坏返回 null。
     * 流式读取：一个上万条评论的档案有十几 MB，不先把整个文件读成字符串。
     * 内存不够装下整个档案时抛 OutOfMemoryError，由调用方处理（不当成「没有档案」）。
     */
    fun load(workDir: File): Archive? {
        val file = jsonFile(workDir)
        if (!file.exists() || !file.isFile) return null
        return try {
            FileReader(file).use { reader ->
                // 必须显式给出类型：直接传 Archive::class.java 时 Kotlin 会把泛型推断成 Void，读出来永远失败
                val archiveType: java.lang.reflect.Type = Archive::class.java
                val raw: Archive = prettyGson.fromJson(JsonReader(reader), archiveType) ?: return null
                sanitizeArchive(raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 快速摘要：优先读 `comments.summary`（保存评论时顺带写的小文件），不去解析完整的 `comments.json`。
     * 摘要不存在或比 `comments.json` 旧时才完整解析一次，并顺手把摘要补上。
     */
    fun quickSummary(workDir: File): Summary {
        val file = jsonFile(workDir)
        if (!file.exists() || !file.isFile) return Summary()
        val sf = summaryFile(workDir)
        if (sf.isFile && sf.lastModified() >= file.lastModified()) {
            runCatching { plainGson.fromJson(sf.readText(Charsets.UTF_8), Summary::class.java) }
                .getOrNull()?.let { s -> if (s.present) return s.copy(workId = s.workId.orEmpty()) }
        }
        val archive = load(workDir) ?: return Summary()
        val s = summaryOf(archive)
        runCatching { writeAtomic(sf, plainGson.toJson(s)) }
        return s
    }

    /** 从完整档案算出摘要 */
    fun summaryOf(a: Archive): Summary = Summary(
        savedCount = a.savedItemCount(),
        totalCount = maxOf(a.totalCount, a.savedItemCount()),
        workId = a.workId,
        present = true,
        mainPending = a.mainPending,
        mainDone = a.mainDone,
        mainLimit = a.mainLimit,
        repliesPending = a.repliesPending,
        pendingThreads = a.pendingReplyThreads(),
        truncated = a.truncated
    )

    /** 同时落盘 `comments.json`（结构化数据）与 `comments.txt`（电脑/手机记事本直接可读），外加一份摘要 */
    fun save(workDir: File, archive: Archive) {
        if (!workDir.exists()) workDir.mkdirs()
        // 都是流式写：不先在内存里拼出十几 MB 的大字符串（那样大作品会把内存撑爆）
        writeAtomic(jsonFile(workDir)) { w -> prettyGson.toJson(archive, w) }
        writeAtomic(txtFile(workDir)) { w -> w.writeText(archive) }
        // 摘要最后写：它比 comments.json 新，才被认为有效
        writeAtomic(summaryFile(workDir)) { w -> w.write(plainGson.toJson(summaryOf(archive))) }
    }

    /** 删除整个作品时联动清理评论档案与评论配图目录 */
    fun deleteAll(workDir: File): Int {
        var removed = 0
        listOf(jsonFile(workDir), txtFile(workDir)).forEach { f ->
            if (f.exists() && f.delete()) removed++
        }
        // 摘要只是内部缓存，不算进「删了几个文件」
        summaryFile(workDir).delete()
        val mDir = mediaDir(workDir)
        if (mDir.exists()) {
            mDir.walkBottomUp().forEach { f ->
                val wasFile = f.isFile
                if (f.delete() && wasFile) removed++
            }
        }
        return removed
    }

    /**
     * 增量合并旧档案与新拉取结果：
     * - 按评论 ID 去重合并；
     * - 旧档案里有、本次没拉到（例如被原作者删除或跌出前 N 名）的评论**保留不丢**；
     * - 同一条评论更新点赞数、置顶、作者赞过、文案与回复列表，并保留之前已下载好的本地配图路径。
     */
    fun merge(old: Archive?, incoming: Archive): Archive {
        // 不再各拷贝一份做兜底：[load] 读出来时已经整理过，抓取器新建的对象也不含 null。
        // 上万条评论的档案每多拷一份就多占十几 MB
        if (old == null) return incoming
        val cleanOld = old
        val cleanNew = incoming

        val mergedMap = LinkedHashMap<String, Comment>()
        val oldById = cleanOld.comments.associateBy { it.id }

        // 先放新拉到的（保留新顺序），与同 ID 旧评论合并回复和本地配图
        for (nc in cleanNew.comments) {
            if (nc.id.isBlank()) continue
            val oc = oldById[nc.id]
            mergedMap[nc.id] = if (oc == null) nc else mergeComment(oc, nc)
        }
        // 再补上旧档案里独有的评论（原评论被删也不丢）
        for (oc in cleanOld.comments) {
            if (oc.id.isNotBlank() && oc.id !in mergedMap) {
                mergedMap[oc.id] = oc
            }
        }

        val mergedList = mergedMap.values.toList()
        val total = maxOf(
            cleanNew.totalCount,
            cleanOld.totalCount,
            mergedList.size + mergedList.sumOf { it.replies.size }
        )
        return Archive(
            schemaVersion = SCHEMA_VERSION,
            platform = cleanNew.platform,
            workId = cleanNew.workId.ifBlank { cleanOld.workId },
            workToken = cleanNew.workToken.ifBlank { cleanOld.workToken },
            workTitle = cleanNew.workTitle.ifBlank { cleanOld.workTitle },
            workAuthor = cleanNew.workAuthor.ifBlank { cleanOld.workAuthor },
            fetchedAt = maxOf(cleanNew.fetchedAt, cleanOld.fetchedAt),
            totalCount = total,
            truncated = cleanNew.truncated,
            comments = mergedList,
            // 「待补」标记以本次抓取的结果为准：本次抓完了就不再等后台补齐
            mainPending = cleanNew.mainPending,
            mainDone = cleanNew.mainDone,
            mainLimit = cleanNew.mainLimit,
            repliesPending = cleanNew.repliesPending
        )
    }

    private fun mergeComment(old: Comment, incoming: Comment): Comment {
        val oldReplies = old.replies.associateBy { it.id }
        val mergedReplies = LinkedHashMap<String, CommentReply>()
        for (nr in incoming.replies) {
            if (nr.id.isBlank()) continue
            val or = oldReplies[nr.id]
            mergedReplies[nr.id] = if (or == null) nr else mergeReply(or, nr)
        }
        for (or in old.replies) {
            if (or.id.isNotBlank() && or.id !in mergedReplies) {
                mergedReplies[or.id] = or
            }
        }
        val replies = mergedReplies.values.toList()
        return incoming.copy(
            userName = incoming.userName.ifBlank { old.userName },
            userId = incoming.userId.ifBlank { old.userId },
            avatarUrl = incoming.avatarUrl.ifBlank { old.avatarUrl },
            ipLabel = incoming.ipLabel.ifBlank { old.ipLabel },
            text = incoming.text.ifBlank { old.text },
            createTimeMs = if (incoming.createTimeMs > 0) incoming.createTimeMs else old.createTimeMs,
            replyTotal = maxOf(incoming.replyTotal, old.replyTotal, replies.size),
            media = mergeMedia(old.media, incoming.media),
            replies = replies,
            // 这次重新展开过这个楼层 → 以这次为准；这次没碰回复（只抓了主评）→ 沿用原来的「已翻到底」
            repliesDone = incoming.repliesDone || (old.repliesDone && incoming.replies.isEmpty())
        )
    }

    private fun mergeReply(old: CommentReply, incoming: CommentReply): CommentReply =
        incoming.copy(
            userName = incoming.userName.ifBlank { old.userName },
            userId = incoming.userId.ifBlank { old.userId },
            avatarUrl = incoming.avatarUrl.ifBlank { old.avatarUrl },
            replyToUser = incoming.replyToUser.ifBlank { old.replyToUser },
            ipLabel = incoming.ipLabel.ifBlank { old.ipLabel },
            text = incoming.text.ifBlank { old.text },
            createTimeMs = if (incoming.createTimeMs > 0) incoming.createTimeMs else old.createTimeMs,
            media = mergeMedia(old.media, incoming.media)
        )

    private fun mergeMedia(old: List<CommentMedia>, incoming: List<CommentMedia>): List<CommentMedia> {
        if (incoming.isEmpty()) return old
        if (old.isEmpty()) return incoming
        // 尽量按索引和 sticker 标记保留之前已经下到本地的 localPath
        return incoming.mapIndexed { idx, m ->
            if (m.localPath.isNotBlank()) m
            else {
                val prev = old.firstOrNull { it.url.isNotBlank() && it.url == m.url && it.localPath.isNotBlank() }
                    ?: old.getOrNull(idx)?.takeIf { it.isSticker == m.isSticker && it.localPath.isNotBlank() }
                if (prev != null) m.copy(localPath = prev.localPath) else m
            }
        }
    }

    /**
     * 主评这一轮抓完后，给展开过的楼层挂上回复：这些楼层标记「已翻到底」；
     * 没展开的楼层原样保留，本来就没人回复的楼层也算已翻到底。
     *
     * @param prepare 回复入库前的处理（下载回复配图）：纯逻辑之外的事都从这里注入
     */
    fun attachReplies(
        main: List<Comment>,
        fetched: Map<String, List<CommentReply>>,
        doneThreadIds: Set<String>,
        prepare: (List<CommentReply>) -> List<CommentReply>
    ): List<Comment> = main.map { c ->
        val reps = fetched[c.id].orEmpty()
        if (c.id in doneThreadIds) {
            c.copy(replyTotal = maxOf(c.replyTotal, reps.size), replies = prepare(reps), repliesDone = true)
        } else {
            c.copy(repliesDone = c.replyTotal <= 0)
        }
    }

    /**
     * 只补回复的一轮结束后，把这一轮展开的楼层合并回档案：这些楼层挂上新抓到的回复并标记「已翻到底」，
     * 其余原样不动（楼层原有的旧回复在 [merge] 时按 ID 合并回来，不会丢）。
     *
     * @param prepare 回复入库前的处理（下载回复配图）
     */
    fun attachFetchedReplies(
        base: List<Comment>,
        fetched: Map<String, List<CommentReply>>,
        doneThreadIds: Set<String>,
        prepare: (List<CommentReply>) -> List<CommentReply>
    ): List<Comment> = base.map { c ->
        if (c.id !in doneThreadIds) c
        else c.copy(replies = prepare(fetched[c.id].orEmpty()), repliesDone = true)
    }

    /** 排序 + 筛选（纯 Kotlin，供评论页实时搜索与「仅看作者」使用） */
    fun filterAndSort(
        comments: List<Comment>,
        sortByHot: Boolean = true,
        authorOnly: Boolean = false,
        query: String = ""
    ): List<Comment> {
        val q = query.trim().lowercase(Locale.getDefault())
        val filtered = comments.filter { c ->
            val authorOk = !authorOnly || c.isAuthor || c.authorLiked || c.replies.any { it.isAuthor }
            if (!authorOk) return@filter false
            if (q.isEmpty()) return@filter true
            c.text.lowercase(Locale.getDefault()).contains(q) ||
                c.userName.lowercase(Locale.getDefault()).contains(q) ||
                c.ipLabel.lowercase(Locale.getDefault()).contains(q) ||
                c.replies.any { r ->
                    r.text.lowercase(Locale.getDefault()).contains(q) ||
                        r.userName.lowercase(Locale.getDefault()).contains(q) ||
                        r.replyToUser.lowercase(Locale.getDefault()).contains(q) ||
                        r.ipLabel.lowercase(Locale.getDefault()).contains(q)
                }
        }
        return if (sortByHot) {
            filtered.sortedWith(
                compareByDescending<Comment> { it.isPinned }
                    .thenByDescending { it.likeCount }
                    .thenByDescending { it.createTimeMs }
            )
        } else {
            filtered.sortedByDescending { it.createTimeMs }
        }
    }

    /** 导出为清晰可读的纯文本（也可用于分享；落盘时用的是流式的 [writeText]） */
    fun formatText(archive: Archive): String = buildString { writeText(archive) }

    /** 把档案写成纯文本，边写边输出：上万条评论也不会先在内存里拼出一个大字符串 */
    private fun Appendable.writeText(archive: Archive) {
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        fun fmtTime(ms: Long): String = if (ms > 0L) timeFmt.format(Date(ms)) else ""

        appendLine("========================================")
        appendLine("作品：${archive.workTitle.ifBlank { archive.workId }}")
        val meta = listOfNotNull(
            archive.platform.displayName,
            archive.workAuthor.takeIf { it.isNotBlank() }?.let { "作者 $it" },
            archive.workId.takeIf { it.isNotBlank() }?.let { "ID $it" }
        ).joinToString(" · ")
        if (meta.isNotBlank()) appendLine("信息：$meta")
        val savedTotal = archive.savedItemCount()
        val fetched = fmtTime(archive.fetchedAt)
        append("评论：已保存 ${archive.comments.size} 条主评 / 共 $savedTotal 条含回复")
        if (archive.totalCount > 0) append("（平台共 ${archive.totalCount} 条）")
        if (archive.truncated) append(" [已按上限截断]")
        if (archive.mainPending) append(" [主评待补齐]")
        if (archive.repliesPending || archive.pendingReplyThreads() > 0) append(" [回复待补齐]")
        appendLine()
        if (fetched.isNotBlank()) appendLine("抓取时间：$fetched")
        appendLine("========================================")
        appendLine()

        archive.comments.forEachIndexed { idx, c ->
            val tags = buildList {
                if (c.isPinned) add("[置顶]")
                if (c.isAuthor) add("[作者]")
                if (c.authorLiked) add("[作者赞过]")
            }.joinToString(" ")
            val headerMeta = listOfNotNull(
                c.ipLabel.takeIf { it.isNotBlank() },
                fmtTime(c.createTimeMs).takeIf { it.isNotBlank() },
                if (c.likeCount > 0) "赞 ${formatCount(c.likeCount)}" else null
            ).joinToString(" · ")
            append("[${idx + 1}] ${c.userName.ifBlank { "匿名用户" }}")
            if (tags.isNotBlank()) append(" $tags")
            if (headerMeta.isNotBlank()) append(" · $headerMeta")
            appendLine()

            if (c.text.isNotBlank()) {
                c.text.lines().forEach { line -> appendLine("    $line") }
            }
            c.media.forEach { m ->
                val kind = if (m.isSticker) "表情" else "配图"
                val ref = m.localPath.ifBlank { m.url }
                if (ref.isNotBlank()) appendLine("    [$kind: $ref]")
            }

            c.replies.forEachIndexed { rIdx, r ->
                val last = rIdx == c.replies.lastIndex
                val branch = if (last) "└─" else "├─"
                val cont = if (last) "  " else "│ "
                val rTags = buildList {
                    if (r.isAuthor) add("[作者]")
                    if (r.authorLiked) add("[作者赞过]")
                }.joinToString(" ")
                val replyTarget = if (r.replyToUser.isNotBlank()) " 回复 ${r.replyToUser}" else ""
                val rMeta = listOfNotNull(
                    r.ipLabel.takeIf { it.isNotBlank() },
                    fmtTime(r.createTimeMs).takeIf { it.isNotBlank() },
                    if (r.likeCount > 0) "赞 ${formatCount(r.likeCount)}" else null
                ).joinToString(" · ")
                append("    $branch ${r.userName.ifBlank { "匿名用户" }}")
                if (rTags.isNotBlank()) append(" $rTags")
                append(replyTarget)
                if (rMeta.isNotBlank()) append(" · $rMeta")
                appendLine()
                if (r.text.isNotBlank()) {
                    r.text.lines().forEach { line -> appendLine("    $cont  $line") }
                }
                r.media.forEach { m ->
                    val kind = if (m.isSticker) "表情" else "配图"
                    val ref = m.localPath.ifBlank { m.url }
                    if (ref.isNotBlank()) appendLine("    $cont  [$kind: $ref]")
                }
            }
            if (c.replyTotal > c.replies.size) {
                appendLine("    （平台显示共 ${c.replyTotal} 条回复，已保存 ${c.replies.size} 条）")
            }
            appendLine()
        }
    }

    /** 点赞数简写：12345 → 1.2万，999 → 999 */
    fun formatCount(count: Long): String = when {
        count >= 100_000_000L -> String.format(Locale.US, "%.1f亿", count / 100_000_000.0)
        count >= 10_000L -> String.format(Locale.US, "%.1f万", count / 10_000.0)
        else -> count.toString()
    }

    private fun writeAtomic(target: File, content: String) = writeAtomic(target) { it.write(content) }

    /**
     * 先写到临时文件再改名替换：写到一半出错（比如内存不够）时，原来的文件还是完好的。
     * 内容由 [write] 边生成边写，不在内存里攒成一整份
     */
    private inline fun writeAtomic(target: File, write: (java.io.BufferedWriter) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            java.io.BufferedWriter(java.io.OutputStreamWriter(java.io.FileOutputStream(tmp), Charsets.UTF_8)).use { write(it) }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Throwable) {
            // 没写完的临时文件不能留下：下次会被当成半个档案
            tmp.delete()
            throw e
        }
    }

    /** 兜底 Gson 反序列化可能带来的 null 集合/字符串字段 */
    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS", "SENSELESS_COMPARISON")
    private fun sanitizeArchive(a: Archive): Archive = a.copy(
        platform = a.platform ?: Platform.DOUYIN,
        workId = a.workId ?: "",
        workToken = a.workToken ?: "",
        workTitle = a.workTitle ?: "",
        workAuthor = a.workAuthor ?: "",
        comments = (a.comments ?: emptyList()).map { c ->
            c.copy(
                id = c.id ?: "",
                userName = c.userName ?: "",
                userId = c.userId ?: "",
                avatarUrl = c.avatarUrl ?: "",
                ipLabel = c.ipLabel ?: "",
                text = c.text ?: "",
                media = (c.media ?: emptyList()).map { m ->
                    m.copy(url = m.url ?: "", localPath = m.localPath ?: "")
                },
                replies = (c.replies ?: emptyList()).map { r ->
                    r.copy(
                        id = r.id ?: "",
                        userName = r.userName ?: "",
                        userId = r.userId ?: "",
                        avatarUrl = r.avatarUrl ?: "",
                        replyToUser = r.replyToUser ?: "",
                        ipLabel = r.ipLabel ?: "",
                        text = r.text ?: "",
                        media = (r.media ?: emptyList()).map { m ->
                            m.copy(url = m.url ?: "", localPath = m.localPath ?: "")
                        }
                    )
                }
            )
        }
    )
}
