package com.clipdownloader

import com.clipdownloader.model.Platform
import com.clipdownloader.model.SavedProfile
import org.junit.Assert.assertEquals
import org.junit.Test

/** 「已下载的博主」副文案里的身份部分（[SavedProfilesAdapter.identityParts]） */
class SavedProfilesAdapterTest {

    private fun profile(
        platform: Platform = Platform.DOUYIN,
        author: String = "樂",
        handle: String = "",
        previousHandle: String = "",
        previousAuthor: String = ""
    ) = SavedProfile(
        platform = platform, profileId = "id", profileUrl = "https://example.com", author = author,
        handle = handle, previousHandle = previousHandle, previousAuthor = previousAuthor
    )

    @Test
    fun identityParts_showsCurrentHandle_andArrowWhenChanged() {
        assertEquals(listOf("抖音号 kuaikuailelellll"), SavedProfilesAdapter.identityParts(profile(handle = "kuaikuailelellll")))
        assertEquals(
            listOf("抖音号 dy6waq2pw5bb → kuaikuailelellll"),
            SavedProfilesAdapter.identityParts(profile(handle = "kuaikuailelellll", previousHandle = "dy6waq2pw5bb"))
        )
    }

    @Test
    fun identityParts_hidesHandleWhenUnknown_andIsSilentForOtherPlatforms() {
        assertEquals(emptyList<String>(), SavedProfilesAdapter.identityParts(profile()))
        assertEquals(emptyList<String>(), SavedProfilesAdapter.identityParts(profile(handle = "notdouyin", platform = Platform.BILIBILI)))
    }

    @Test
    fun identityParts_appendsPreviousNameOnlyWhenRenamed() {
        assertEquals(
            listOf("抖音号 kuaikuailelellll", "曾用名 樂"),
            SavedProfilesAdapter.identityParts(
                profile(author = "新名字", handle = "kuaikuailelellll", previousAuthor = "樂")
            )
        )
        // 曾用名和现在的名字一样（或者没记过）：不显示
        assertEquals(listOf<String>(), SavedProfilesAdapter.identityParts(profile(author = "樂", previousAuthor = "樂")))
    }
}
