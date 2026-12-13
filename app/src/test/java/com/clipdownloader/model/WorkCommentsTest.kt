package com.clipdownloader.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 作品评论归档（[WorkComments]）单元测试：
 * 覆盖落盘读写、TXT 排版、增量合并（含保留已删旧评与本地配图路径）、筛选排序、作品库不污染与删除清理。
 */
class WorkCommentsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun saveAndLoad_writesJsonAndReadableTxtWithoutPollutingWorkLayout() {
        val dir = tmp.newFolder("2026-11-17_测试作品_06dee402ce")
        val mediaFile = File(dir, "comments_media/c_1_0.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val archive = WorkComments.Archive(
            platform = Platform.DOUYIN,
            workId = "7708828279771853898",
            workToken = "06dee402ce",
            workTitle = "测试作品",
            workAuthor = "nie11",
            fetchedAt = 1_797_077_000_000L,
            totalCount = 10,
            comments = listOf(
                WorkComments.Comment(
                    id = "1",
                    userName = "张三",
                    isPinned = true,
                    authorLiked = true,
                    ipLabel = "广东",
                    text = "拍得真好看",
                    likeCount = 12345,
                    createTimeMs = 1_797_000_000_000L,
                    replyTotal = 2,
                    media = listOf(WorkComments.CommentMedia("https://img/1.png", "comments_media/c_1_0.png", false)),
                    replies = listOf(
                        WorkComments.CommentReply(
                            id = "101",
                            userName = "nie11",
                            isAuthor = true,
                            ipLabel = "上海",
                            text = "谢谢支持！",
                            likeCount = 88,
                            createTimeMs = 1_797_000_600_000L
                        ),
                        WorkComments.CommentReply(
                            id = "102",
                            userName = "路人乙",
                            replyToUser = "nie11",
                            text = "求BGM",
                            likeCount = 3,
                            createTimeMs = 1_797_001_200_000L
                        )
                    )
                )
            )
        )

        WorkComments.save(dir, archive)

        assertTrue(WorkComments.jsonFile(dir).exists())
        assertTrue(WorkComments.txtFile(dir).exists())
        // 关键：评论文件绝不能被 WorkLayout 误认成作品媒体文件
        assertNull(WorkLayout.tokenOf(WorkComments.JSON_FILE_NAME))
        assertNull(WorkLayout.tokenOf(WorkComments.TXT_FILE_NAME))
        assertNotNull(WorkComments.resolveMediaFile(dir, "comments_media/c_1_0.png"))
        assertEquals(mediaFile.absolutePath, WorkComments.resolveMediaFile(dir, "comments_media/c_1_0.png")?.absolutePath)
        // 越界路径被拦截
        assertNull(WorkComments.resolveMediaFile(dir, "../escape.png"))

        val loaded = WorkComments.load(dir)
        assertNotNull(loaded)
        assertEquals(3, loaded!!.savedItemCount())
        assertEquals(1, loaded.savedMediaCount())
        assertEquals("7708828279771853898", WorkComments.quickSummary(dir).workId)
        assertEquals(3, WorkComments.quickSummary(dir).savedCount)

        val txt = WorkComments.txtFile(dir).readText(Charsets.UTF_8)
        assertTrue(txt.contains("[1] 张三 [置顶] [作者赞过]"))
        assertTrue(txt.contains("赞 1.2万"))
        assertTrue(txt.contains("[配图: comments_media/c_1_0.png]"))
        assertTrue(txt.contains("├─ nie11 [作者]"))
        assertTrue(txt.contains("└─ 路人乙 回复 nie11"))

        val deleted = WorkComments.deleteAll(dir)
        assertEquals(3, deleted) // json + txt + 1 png
        assertFalse(WorkComments.jsonFile(dir).exists())
        assertFalse(WorkComments.txtFile(dir).exists())
        assertFalse(WorkComments.mediaDir(dir).exists())
    }

    @Test
    fun merge_keepsDeletedOldCommentsUpdatesStatsAndPreservesLocalMediaPaths() {
        val old = WorkComments.Archive(
            platform = Platform.DOUYIN,
            workId = "aweme1",
            workToken = "06dee402ce",
            fetchedAt = 1000L,
            totalCount = 2,
            comments = listOf(
                WorkComments.Comment(
                    id = "c1",
                    userName = "甲",
                    text = "评论1",
                    likeCount = 10,
                    media = listOf(WorkComments.CommentMedia("https://img/a.png", "comments_media/c_c1_0.png")),
                    replies = listOf(
                        WorkComments.CommentReply(id = "r1", userName = "乙", text = "旧回复")
                    )
                ),
                WorkComments.Comment(
                    id = "c_deleted",
                    userName = "已被删",
                    text = "后来删掉的评论",
                    likeCount = 5
                )
            )
        )
        val incoming = WorkComments.Archive(
            platform = Platform.DOUYIN,
            workId = "aweme1",
            workToken = "06dee402ce",
            fetchedAt = 2000L,
            totalCount = 3,
            comments = listOf(
                WorkComments.Comment(
                    id = "c1",
                    userName = "甲",
                    text = "评论1",
                    likeCount = 99,
                    media = listOf(WorkComments.CommentMedia("https://img/a.png", "")), // 未重新下载时应保留旧路径
                    replies = listOf(
                        WorkComments.CommentReply(id = "r2", userName = "丙", text = "新回复")
                    )
                ),
                WorkComments.Comment(
                    id = "c2",
                    userName = "新用户",
                    text = "新评论",
                    likeCount = 1
                )
            )
        )

        val merged = WorkComments.merge(old, incoming)

        assertEquals(3, merged.comments.size)
        val c1 = merged.comments.first { it.id == "c1" }
        assertEquals(99L, c1.likeCount)
        assertEquals("comments_media/c_c1_0.png", c1.media.first().localPath)
        assertEquals(listOf("r2", "r1"), c1.replies.map { it.id })
        // 平台删掉的旧评论在本地档案中保留
        assertTrue(merged.comments.any { it.id == "c_deleted" })
        assertTrue(merged.comments.any { it.id == "c2" })
    }

    @Test
    fun filterAndSort_supportsHotTimeAuthorOnlyAndKeywordSearch() {
        val list = listOf(
            WorkComments.Comment(id = "1", userName = "普通", text = "不错", likeCount = 50, createTimeMs = 1000L),
            WorkComments.Comment(
                id = "2", userName = "置顶君", text = "大家好", isPinned = true,
                likeCount = 5, createTimeMs = 500L
            ),
            WorkComments.Comment(
                id = "3", userName = "粉丝", text = "求滤镜", likeCount = 200, createTimeMs = 2000L,
                replies = listOf(
                    WorkComments.CommentReply(id = "31", userName = "nie11", isAuthor = true, text = "剪映自带")
                )
            )
        )

        // 按热度：置顶优先，再按点赞
        assertEquals(listOf("2", "3", "1"), WorkComments.filterAndSort(list, sortByHot = true).map { it.id })
        // 按时间：最新优先
        assertEquals(listOf("3", "1", "2"), WorkComments.filterAndSort(list, sortByHot = false).map { it.id })
        // 仅看作者：包含作者回复的楼也命中
        assertEquals(listOf("3"), WorkComments.filterAndSort(list, authorOnly = true).map { it.id })
        // 搜索命中楼中楼正文
        assertEquals(listOf("3"), WorkComments.filterAndSort(list, query = "剪映").map { it.id })
    }
}
