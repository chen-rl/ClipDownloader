package com.clipdownloader.util

import com.clipdownloader.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 博主目录登记表（[AuthorDirRegistry]）：主页 ID → 作者目录名，不依赖下载记录 */
class AuthorDirRegistryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val eva = "MS4wLjABAAAAkzvqfrPQnKFz8e7K08oi4e_WY28XLuN8a4tUWxGYjmzLvN1S5jLKkU_mNlVZF8iM"

    @Test
    fun remember_keepsTheFirstFolder_andSurvivesReopen() {
        val file = tmp.newFile("author_dirs.json")
        val a = AuthorDirRegistry(file)
        assertNull(a.folderOf(Platform.DOUYIN, eva))

        a.remember(Platform.DOUYIN, eva, "Eva桑")
        assertEquals("Eva桑", a.folderOf(Platform.DOUYIN, eva))
        // 博主改名后再下载：已经登记过，目录名不换
        a.remember(Platform.DOUYIN, eva, "Eva")
        assertEquals("Eva桑", a.folderOf(Platform.DOUYIN, eva))
        // 同一平台另一位博主、别的平台：互不影响
        a.remember(Platform.DOUYIN, "MS4wLjABAAAAKoSHpdcrBtD-BLlPR7AgdRhynsJ8U257", "nie11")
        a.remember(Platform.BILIBILI, "946974", "影视飓风")
        assertEquals(3, a.size)
        assertEquals("影视飓风", a.folderOf(Platform.BILIBILI, "946974"))
        assertNull(a.folderOf(Platform.DOUYIN, "946974"))

        // 模拟进程重启：从同一个文件重新读出来还在
        val b = AuthorDirRegistry(file)
        assertEquals("Eva桑", b.folderOf(Platform.DOUYIN, " " + eva + " "))
        assertEquals(3, b.size)
        // 空的主页 ID / 目录名被忽略
        b.remember(Platform.DOUYIN, "", "x")
        b.remember(Platform.DOUYIN, "MS4wLjABAAAAKoSHpdcrBtD-BLlPR7AgdRhynsJ8U257", "  ")
        assertEquals(3, b.size)
    }

    @Test
    fun idByFolder_isTheReverseMap() {
        val a = AuthorDirRegistry(tmp.newFile("author_dirs.json"))
        a.remember(Platform.DOUYIN, eva, "Eva桑")
        a.remember(Platform.BILIBILI, "946974", "影视飓风")
        assertEquals(
            mapOf("DOUYIN|Eva桑" to eva, "BILIBILI|影视飓风" to "946974"),
            a.idByFolder()
        )
        assertEquals(emptyMap<String, String>(), AuthorDirRegistry(tmp.newFile("other.json")).idByFolder())
    }
}
