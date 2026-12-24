package com.clipdownloader.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 博主目录（[AuthorFolders]）：改名后沿用已有目录、目录名对回主页 ID。路径只是字符串，不碰磁盘 */
class AuthorFoldersTest {

    private val eva = "MS4wLjABAAAAkzvqfrPQnKFz8e7K08oi4e_WY28XLuN8a4tUWxGYjmzLvN1S5jLKkU_mNlVZF8iM"
    private val oldFolder = "/vault/Douyin/Eva桑/2023-08-27_真没拉腿05_06dee402ce/真没拉腿05_06dee402ce.mp4"
    private val newFolder = "/vault/Douyin/Eva/2026-01-01_x_53ee36dc47/x_53ee36dc47.mp4"

    private fun record(
        mediaId: String,
        path: String,
        profile: Boolean = true,
        timestamp: Long = 0L,
        platform: Platform = Platform.DOUYIN
    ) = DownloadRecord(
        batchId = timestamp, platform = platform, title = "x", filePath = path, filePaths = listOf(path),
        success = true, isProfile = profile, mediaId = mediaId, timestamp = timestamp
    )

    @Test
    fun looksLikeProfileId_checksShapePerPlatform() {
        assertTrue(AuthorFolders.looksLikeProfileId(Platform.DOUYIN, "MS4wLjABAAAAKoSHpdcrBtD-BLlPR7AgdRhynsJ8U257"))
        assertTrue(AuthorFolders.looksLikeProfileId(Platform.BILIBILI, "946974"))
        assertTrue(AuthorFolders.looksLikeProfileId(Platform.KUAISHOU, "3xabcdef"))
        // 抖音作品 ID、B站 BV 号、空值：都不是主页 ID
        assertFalse(AuthorFolders.looksLikeProfileId(Platform.DOUYIN, "7704268114222419112"))
        assertFalse(AuthorFolders.looksLikeProfileId(Platform.DOUYIN, "MS4w"))
        assertFalse(AuthorFolders.looksLikeProfileId(Platform.BILIBILI, "BV1GJ411x7h7"))
        assertFalse(AuthorFolders.looksLikeProfileId(Platform.DOUYIN, "   "))
    }

    @Test
    fun existingName_prefersRegistry_thenNewestRecord_thenNothing() {
        val records = listOf(record(eva, oldFolder, timestamp = 2_000L), record(eva, newFolder, timestamp = 3_000L))
        // 1) 登记表里有就用登记表的
        assertEquals("登记的目录", AuthorFolders.existingName(Platform.DOUYIN, eva, "登记的目录", records))
        // 2) 没登记：取最近一条有文件的主页下载记录所在的目录（不管传进来的顺序）
        assertEquals("Eva", AuthorFolders.existingName(Platform.DOUYIN, eva, null, records))
        assertEquals("Eva", AuthorFolders.existingName(Platform.DOUYIN, eva, null, records.reversed()))
        assertEquals("Eva桑", AuthorFolders.existingName(Platform.DOUYIN, eva, "", listOf(records.first())))
        // 3) 单链接下载的记录不算（即使 mediaId 碰巧一样）；形态不对的主页 ID 不查
        assertNull(AuthorFolders.existingName(Platform.DOUYIN, eva, null, listOf(record(eva, newFolder, profile = false))))
        assertNull(AuthorFolders.existingName(Platform.DOUYIN, "7704268114222419112", "x", records))
        // 4) 关闭了平台分文件夹、或文件直接放在平台目录下：没有作者目录
        val flat = "/vault/Douyin/2026-01-01_x_53ee36dc47/x_53ee36dc47.mp4"
        assertNull(AuthorFolders.existingName(Platform.DOUYIN, eva, null, listOf(record(eva, flat))))
    }

    @Test
    fun resolve_keepsTheExistingFolder_otherwiseUsesTheCurrentNickname() {
        assertEquals("Eva桑", AuthorFolders.resolve(Platform.DOUYIN, eva, "新名字", null, listOf(record(eva, oldFolder))))
        assertEquals("新名字", AuthorFolders.resolve(Platform.DOUYIN, eva, "新名字", null, emptyList()))
        // 没有主页 ID（老记录、短链没展开）：只能按当前昵称
        assertEquals("新名字", AuthorFolders.resolve(Platform.DOUYIN, "", "新名字", null, listOf(record(eva, oldFolder))))
    }

    @Test
    fun idByFolder_mapsEveryFolderTheAuthorUsed_toTheSameProfileId() {
        val records = listOf(
            record(eva, oldFolder), record(eva, newFolder),
            // 单链接下载、以及没有作者目录的：都不进这份映射
            record("7704268114222419112", "/vault/Douyin/nie11/2026-01-01_a_06dee402ce/a_06dee402ce.mp4", profile = false),
            record(eva, "/vault/Douyin/2026-01-01_x_53ee36dc47/x_53ee36dc47.mp4"),
            record("946974", "/vault/${Platform.BILIBILI.folderName}/影视飓风/1/x_06dee402ce.mp4", platform = Platform.BILIBILI)
        )
        assertEquals(
            mapOf("DOUYIN|Eva桑" to eva, "DOUYIN|Eva" to eva, "BILIBILI|影视飓风" to "946974"),
            AuthorFolders.idByFolder(records)
        )
    }
}
