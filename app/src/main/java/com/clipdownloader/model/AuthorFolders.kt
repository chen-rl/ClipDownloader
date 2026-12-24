package com.clipdownloader.model

import java.io.File

/**
 * 博主目录：主页下载的作品存在 `<保存路径>/<平台>/<博主>/<作品>/` 下，「博主」这一层用的是下载当时的昵称。
 * 博主改名后，新作品要是按新昵称另建目录，同一个人就被拆成两个目录（作品库里也会拆成两组）。
 * 所以下载前先找这位博主**已经在用的**目录名：登记表（不随下载记录清空而丢）→ 历史下载记录 →
 * 都没有才用当前昵称。
 *
 * 另一半给作品库用：把「作者目录名」对回主页 ID，让没有下载记录的作品也能认回博主名下。
 *
 * 纯 Kotlin、不依赖 Android，附单元测试。
 */
object AuthorFolders {

    /**
     * 主页 ID 的形态：抖音 sec_uid（`MS4w` 开头）、B站 mid（纯数字）、快手 userId。
     * 形态不对的一律当作没有——老记录的主页批量栏位可能存过别的值，不能拿它把不相干的作品归到一个人名下
     */
    fun looksLikeProfileId(platform: Platform, id: String): Boolean {
        val v = id.trim()
        return when (platform) {
            Platform.DOUYIN -> v.startsWith("MS4w") && v.length >= 20
            Platform.BILIBILI -> v.isNotEmpty() && v.all { it.isDigit() }
            Platform.KUAISHOU -> v.isNotEmpty()
            else -> false
        }
    }

    /** 一条下载记录对应的主页 ID：只有主页批量记录才有，而且形态得对 */
    fun profileIdOf(record: DownloadRecord): String =
        if (record.isProfile && looksLikeProfileId(record.platform, record.mediaId)) record.mediaId.trim() else ""

    /** 文件所在路径里的「博主」那一层目录名；没有（文件直接放在平台目录下、或关闭了平台分文件夹）返回空串 */
    fun folderOf(platform: Platform, path: String): String =
        LibraryWorks.authorOf(platform, path, WorkLayout.tokenOf(File(path).name) ?: "")

    /**
     * 这位博主已经在用的作者目录名。先看登记表（[registered]），再翻主页下载记录——
     * 取**最近一条**有文件的主页下载记录所在的目录（按记录时间排，不依赖传入顺序）；
     * 都没有、或者主页 ID 形态不对，返回 null
     */
    fun existingName(
        platform: Platform,
        profileId: String,
        registered: String?,
        records: List<DownloadRecord>
    ): String? {
        if (!looksLikeProfileId(platform, profileId)) return null
        registered?.takeIf { it.isNotBlank() }?.let { return it }
        return records.asSequence()
            .filter { profileIdOf(it) == profileId && it.platform == platform }
            .sortedByDescending { it.timestamp }
            .mapNotNull { r -> r.filePaths.firstOrNull { it.isNotBlank() }?.let { folderOf(platform, it) } }
            .firstOrNull { it.isNotBlank() }
    }

    /** 下载时该用的作者目录名：沿用这位博主已有的目录，没有才用当前昵称 */
    fun resolve(
        platform: Platform,
        profileId: String,
        currentAuthor: String,
        registered: String?,
        records: List<DownloadRecord>
    ): String = existingName(platform, profileId, registered, records) ?: currentAuthor

    /**
     * 「平台|作者目录名」→ 主页 ID，从主页批量的下载记录里推出来。一位博主先后用过两个目录名
     * （改名前后各下载过）的话，两个目录都会对到同一个主页 ID
     */
    fun idByFolder(records: List<DownloadRecord>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        records.forEach { r ->
            val id = profileIdOf(r)
            if (id.isEmpty()) return@forEach
            val path = r.filePaths.firstOrNull { it.isNotBlank() } ?: return@forEach
            val folder = folderOf(r.platform, path)
            if (folder.isNotBlank()) out.putIfAbsent("${r.platform.name}|$folder", id)
        }
        return out
    }
}
