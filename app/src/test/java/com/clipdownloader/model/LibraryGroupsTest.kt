package com.clipdownloader.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 作品库按博主分组与搜索（[LibraryGroups]）单元测试。
 */
class LibraryGroupsTest {

    private fun work(
        token: String,
        author: String,
        title: String,
        publish: Long,
        platform: Platform = Platform.DOUYIN,
        comments: Int = 0,
        authorId: String = ""
    ) = LibraryWorks.Work(
        token = token, platform = platform, title = title, author = author, publishTimeMs = publish,
        dir = "/vault/$token", files = emptyList(), typeLabel = "视频", coverPath = "", coverUrl = "",
        commentCount = comments, authorId = authorId
    )

    @Test
    fun group_mergesByPlatformAndAuthor_andSortsByLatestWork() {
        val works = listOf(
            work("a1", "nie11", "旧作品", 1_000L),
            work("b1", "bishi", "b站作品", 9_000L, Platform.BILIBILI),
            work("a2", "nie11", "新作品", 5_000L),
            // 同名作者但不同平台：算两个博主
            work("c1", "bishi", "抖音上的另一个 bishi", 7_000L)
        )
        val r = LibraryGroups.group(works)

        assertEquals(3, r.authors.size)
        // 最新作品时间倒序：bishi(B站, 9000) → bishi(抖音, 7000) → nie11(5000)
        assertEquals(listOf(Platform.BILIBILI, Platform.DOUYIN, Platform.DOUYIN), r.authors.map { it.platform })
        assertEquals(listOf("b站作品", "抖音上的另一个 bishi"), r.authors.take(2).map { it.works.single().title })
        // 组内按发布时间倒序
        assertEquals(listOf("新作品", "旧作品"), r.authors[2].works.map { it.title })
        assertEquals(4, r.workCount)
    }

    @Test
    fun group_searchMatchesAuthorNameOrWorkTitle() {
        val works = listOf(
            work("a1", "nie11", "如花似梦是我们短暂的相逢", 1L),
            work("a2", "nie11", "关掉了我的手机", 2L),
            work("b1", "bishi", "最春哥", 3L, Platform.BILIBILI)
        )
        // 按博主名
        assertEquals(listOf("bishi"), LibraryGroups.group(works, "bishi").authors.map { it.name })
        // 按文案（部分匹配）
        val r = LibraryGroups.group(works, "手机")
        assertEquals(1, r.authors.size)
        assertEquals(listOf("关掉了我的手机"), r.authors[0].works.map { it.title })
        // 搜不到
        assertTrue(LibraryGroups.group(works, "不存在的关键词").isEmpty)
        // 大小写不敏感
        assertEquals(1, LibraryGroups.group(works, "BISHI").authors.size)
    }

    @Test
    fun group_blankAuthorGoesToUnknown_andCommentCountSums() {
        val works = listOf(
            work("x1", "", "无作者作品 A", 1L, comments = 5),
            work("x2", "  ", "无作者作品 B", 2L, comments = 7)
        )
        val r = LibraryGroups.group(works)
        assertEquals(1, r.authors.size)
        assertEquals("未知作者", r.authors[0].displayName)
        assertEquals(12, r.authors[0].commentCount)
    }

    // ==================== 博主改名：按主页 ID 归并，不按作者名 ====================

    private val eva = "MS4wLjABAAAAkzvqfrPQnKFz8e7K08oi4e_WY28XLuN8a4tUWxGYjmzLvN1S5jLKkU_mNlVZF8iM"

    @Test
    fun group_renamedAuthorStaysInOneGroup_showsNewestName_keepsOldNameForSearch() {
        // 公开实例：2023-11 的分享口令写「Eva桑」，今天同一件作品的页面上是「Eva」，sec_uid 没变
        val works = listOf(
            work("a1", "Eva桑", "真没拉腿#05", 1_000L, authorId = eva),
            work("a2", "Eva", "后来的作品", 5_000L, authorId = eva)
        )
        val r = LibraryGroups.group(works)

        assertEquals(1, r.authors.size)
        val a = r.authors[0]
        assertEquals("Eva", a.name)                       // 组名用最新的名字
        assertEquals(listOf("Eva", "Eva桑"), a.names)       // 旧名字留着
        assertEquals(listOf("Eva桑"), a.previousNames)
        assertEquals(eva, a.authorId)
        assertEquals(listOf("后来的作品", "真没拉腿#05"), a.works.map { it.title })

        // 搜旧名字能找到这位博主（整组保留），搜新名字当然也行
        assertEquals(2, LibraryGroups.group(works, "Eva桑").authors.single().works.size)
        assertEquals(2, LibraryGroups.group(works, "eva").authors.single().works.size)
        // 搜文案只留命中的作品，组名仍是当前名字
        val byTitle = LibraryGroups.group(works, "拉腿").authors.single()
        assertEquals(listOf("真没拉腿#05"), byTitle.works.map { it.title })
        assertEquals("Eva", byTitle.name)
        assertTrue(byTitle.previousNames.isNotEmpty())
    }

    @Test
    fun group_sameNameDifferentPeople_stayApartWhenTheyHaveDifferentProfileIds() {
        val works = listOf(
            work("a1", "小王", "第一个小王的作品", 2_000L, authorId = "MS4wLjABAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"),
            work("b1", "小王", "另一个小王的作品", 1_000L, authorId = "MS4wLjABBBBBBBBBBBBBBBBBBBBBBBBBBBBBB")
        )
        assertEquals(2, LibraryGroups.group(works).authors.size)
        assertEquals(2, LibraryGroups.group(works).workCount)
    }

    @Test
    fun group_worksWithoutProfileId_goByName_andJoinTheGroupWithTheSameCurrentName() {
        val works = listOf(
            work("a1", "nie11", "主页下载的", 1_000L, authorId = eva),
            // 单链接下载的同一博主的作品：没有主页 ID，但作者名和那个组的当前名字相同 → 并进去
            work("s1", "nie11", "单链接下载的", 9_000L),
            // 不同平台的同名作者：另算一位
            work("s2", "nie11", "B站上的 nie11", 8_000L, platform = Platform.BILIBILI),
            // 名字对不上任何带 ID 的组（比如改名前的旧名字、而又没有主页 ID）：自己一组
            work("s3", "旧名字", "没 ID 的旧作品", 500L)
        )
        val r = LibraryGroups.group(works)
        assertEquals(listOf("nie11", "nie11", "旧名字"), r.authors.map { it.name })
        val main = r.authors.first()
        assertEquals(eva, main.authorId)
        assertEquals(2, main.works.size)
        assertEquals("", r.authors[1].authorId)
        assertEquals(Platform.BILIBILI, r.authors[1].platform)
    }

    @Test
    fun group_usesTheAuthorsCurrentNameRightAfterARename_evenBeforeNewWorksArrive() {
        // 博主刚改名、还没发新作品：作品上的名字全是旧的，组名要用「已下载的博主」里记着的当前名字
        val onlyOld = listOf(work("a1", "Eva桑", "改名前的作品", 1_000L, authorId = eva))
        assertEquals("Eva桑", LibraryGroups.group(onlyOld).authors.single().name)
        val a = LibraryGroups.group(onlyOld, currentNames = mapOf(eva to "Eva")).authors.single()
        assertEquals("Eva", a.name)
        assertEquals(listOf("Eva", "Eva桑"), a.names)
        assertEquals(listOf("Eva桑"), a.previousNames)
        // 新旧两个名字都能搜到
        assertEquals(1, LibraryGroups.group(onlyOld, "Eva桑", currentNames = mapOf(eva to "Eva")).authors.size)
        assertEquals(1, LibraryGroups.group(onlyOld, "eva", currentNames = mapOf(eva to "Eva")).authors.size)
    }

    @Test
    fun group_showsHandleFromSavedProfiles_andFindsItBySearching() {
        val works = listOf(work("a1", "nie11", "作品", 1_000L, authorId = eva))
        assertEquals("", LibraryGroups.group(works).authors.single().handle)
        val a = LibraryGroups.group(works, handles = mapOf(eva to "nieTvTian")).authors.single()
        assertEquals("nieTvTian", a.handle)
        // 按抖音号搜索
        assertEquals(1, LibraryGroups.group(works, "nietvtian", mapOf(eva to "nieTvTian")).authors.size)
        assertTrue(LibraryGroups.group(works, "nietvtian").isEmpty)
    }
}
