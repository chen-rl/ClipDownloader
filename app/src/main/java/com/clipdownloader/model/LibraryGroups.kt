package com.clipdownloader.model

import java.util.Locale

/**
 * 作品库的「按博主」视图模型：把作品按作者归并成一个个博主分组，并提供搜索过滤。
 * 纯 Kotlin、无 Android 依赖，附单元测试。
 *
 * 归并键是博主的**主页 ID**（[LibraryWorks.Work.authorId]：抖音 sec_uid / B站 mid / 快手 userId），
 * 不是作者名——作者名博主随时能改，主页 ID 不变。同一个人改名前后的作品因此归在同一组，
 * 组名用最新的那个名字，旧名字留作「曾用名」（搜索时也能命中）。
 *
 * 没有主页 ID 的作品（单链接下载的、清空过记录的旧作品）退回按 `平台 + 作者名` 归并；
 * 作者名正好和某个带 ID 的组当前名字相同的，并进那个组（不会比原来按名字归并时更散）；
 * 作者名为空的归到「未知作者」。同名不同人（都没有主页 ID）仍会并在一起，和以前一样。
 *
 * 排序：按该博主**最新作品的发布时间**倒序——最近在追的博主排最前面。
 */
object LibraryGroups {

    /** 一位博主（或「未知作者」分组）及其作品 */
    data class Author(
        val key: String,
        val platform: Platform,
        /** 当前展示用的名字：优先用「已下载的博主」里记着的当前名字，其次是这位博主最新作品上的作者名 */
        val name: String,
        val works: List<LibraryWorks.Work>,
        /** 这位博主作品里最新的发布时间（毫秒，0 = 未知），用于排序 */
        val latestPublishMs: Long,
        val commentCount: Int,
        /** 这位博主出现过的全部名字，最新的在前；改名前的旧名字靠它搜索、显示「曾用名」 */
        val names: List<String> = emptyList(),
        /** 主页 ID（抖音 sec_uid / B站 mid / 快手 userId）；只按名字归并的组为空 */
        val authorId: String = "",
        /** 抖音号（调用方从「已下载的博主」里带进来，按主页 ID 对上）；没有为空 */
        val handle: String = ""
    ) {
        val displayName: String get() = name.ifBlank { "未知作者" }

        /** 改名前的旧名字，最新的在前 */
        val previousNames: List<String> get() = names.drop(1)
    }

    data class Result(
        val authors: List<Author>
    ) {
        val workCount: Int get() = authors.sumOf { it.works.size }

        /** 搜索后是否一位都没匹配上 */
        val isEmpty: Boolean get() = authors.isEmpty()
    }

    private const val SEPARATOR = '|'

    private fun idKey(platform: Platform, authorId: String) = "${platform.name}$SEPARATOR$SEPARATOR$authorId"

    private fun nameKey(platform: Platform, name: String) = "${platform.name}$SEPARATOR$name"

    /** 归并过程中的一位博主 */
    private class Buf(val platform: Platform, val authorId: String) {
        val works = ArrayList<LibraryWorks.Work>()
    }

    private fun Buf.sorted(): List<LibraryWorks.Work> = works.sortedByDescending { it.publishTimeMs }

    private fun displayNameOf(works: List<LibraryWorks.Work>): String =
        works.firstNotNullOfOrNull { it.author.trim().takeIf { n -> n.isNotBlank() } }.orEmpty()

    private fun namesOf(works: List<LibraryWorks.Work>): List<String> =
        works.map { it.author.trim() }.filter { it.isNotBlank() }.distinct()

    private fun Buf.toAuthor(): Author {
        val sorted = sorted()
        return Author(
            key = if (authorId.isNotBlank()) idKey(platform, authorId) else nameKey(platform, displayNameOf(sorted)),
            platform = platform,
            name = displayNameOf(sorted),
            works = sorted,
            latestPublishMs = sorted.firstOrNull()?.publishTimeMs ?: 0L,
            commentCount = sorted.sumOf { it.commentCount },
            names = namesOf(sorted),
            authorId = authorId,
        )
    }

    /**
     * @param query 搜索词：匹配博主的名字（含曾用名）、抖音号或作品文案。命中博主名 / 抖音号的组整组保留，
     *        否则只留文案命中的作品
     * @param handles 主页 ID → 抖音号（显示在博主行上，也能被搜索）
     * @param currentNames 主页 ID → 博主当前的名字（拉新时拿到的）。有就以它为组名——博主刚改名、
     *        还没发新作品时，作品上的名字都还是旧的，光看作品就不知道他改名了
     */
    fun group(
        works: List<LibraryWorks.Work>,
        query: String = "",
        handles: Map<String, String> = emptyMap(),
        currentNames: Map<String, String> = emptyMap()
    ): Result {
        // 1) 先把全部作品按博主归并（搜索前先归并，曾用名才查得到）
        val byId = LinkedHashMap<String, Buf>()
        val byName = LinkedHashMap<String, Buf>()
        works.forEach { w ->
            val id = w.authorId.trim()
            if (id.isNotBlank()) {
                byId.getOrPut(idKey(w.platform, id)) { Buf(w.platform, id) }.works.add(w)
            } else {
                val name = w.author.trim()
                byName.getOrPut(nameKey(w.platform, name)) { Buf(w.platform, "") }.works.add(w)
            }
        }
        // 2) 只按名字归并的：名字和同平台某个带 ID 的组当前名字相同的，并进那个组的作品里
        //    （并进去之后再统一生成，组名、最新发布时间、评论数才是并入后的值）
        val withId = byId.values.toList()
        val rest = ArrayList<Buf>()
        byName.values.forEach { buf ->
            val name = displayNameOf(buf.sorted())
            val host = withId.firstOrNull { h ->
                h.platform == buf.platform && displayNameOf(h.sorted()) == name
            }
            if (host != null) host.works.addAll(buf.works) else rest.add(buf)
        }
        val authors = (withId.map { it.toAuthor() } + rest.map { it.toAuthor() }).map { a ->
            val current = if (a.authorId.isBlank()) "" else currentNames[a.authorId].orEmpty().trim()
            a.copy(
                // 组名优先用博主当前的名字；作品上出现过的名字（含这个名字）都留着
                name = current.ifBlank { a.name },
                names = (listOf(current) + namesOf(a.works)).filter { it.isNotBlank() }.distinct(),
                handle = if (a.authorId.isBlank()) "" else handles[a.authorId].orEmpty()
            )
        }

        // 3) 搜索过滤
        val q = query.trim().lowercase(Locale.getDefault())
        val kept = if (q.isEmpty()) authors else authors.mapNotNull { a ->
            fun hit(text: String) = text.lowercase(Locale.getDefault()).contains(q)
            val authorHit = a.names.any { hit(it) } || hit(a.handle)
            val works = if (authorHit) a.works else a.works.filter { hit(it.title) }
            if (works.isEmpty()) null else a.copy(
                works = works,
                latestPublishMs = works.firstOrNull()?.publishTimeMs ?: 0L,
                commentCount = works.sumOf { it.commentCount }
            )
        }
        return Result(
            kept.sortedWith(compareByDescending<Author> { it.latestPublishMs }.thenBy { it.displayName })
        )
    }
}
