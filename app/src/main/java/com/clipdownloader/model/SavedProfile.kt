package com.clipdownloader.model

/**
 * 已下载过的博主主页（供「主页下载」一键复用与增量拉新）。
 *
 * 唯一标识由 [key] 决定：有规范 [profileId] 时按 `平台 + profileId` 去重，
 * 老记录尚未展开短链时暂以 `平台 + 原始链接` 兜底，首次拉新展开后自动升级并合并。
 */
data class SavedProfile(
    val platform: Platform,
    /** 规范主页 ID：抖音 sec_uid / B站 mid / 快手 userId；老记录未展开短链时可为空 */
    val profileId: String = "",
    /** 可直接拉取的主页地址（有 profileId 时优先存规范长链，否则保留原 shareText） */
    val profileUrl: String,
    val author: String = "",
    val avatarUrl: String = "",
    /** 最近一次解析/下载/查新时间（毫秒） */
    val lastCheckedAt: Long = 0L,
    /** 最近一次已知的博主总作品数（0 = 未知；增量早停不拿局部页数覆盖更大的全量数） */
    val lastTotalWorks: Int = 0,
    /**
     * 该博主是否已有过一次完整拉取并顺利完成（未受抖音游客登录墙截断、未中途失败/取消）。
     * 仅在 true 时，增量拉新才启用「连续整页均已下载则提前停页」，
     * 防止游客转登录或上次中途取消后漏掉旧作品。
     */
    val completeFetch: Boolean = false,
    /** 最近一次拉新/下载的状态摘要（供列表副文案直观展示） */
    val lastStatus: String = "",
    /** 上次已知的抖音号（抖音资料接口的 unique_id；其它平台为空）。旧记录、还没查到时为空 */
    val handle: String = "",
    /** 平台分配的数字用户 ID（抖音 uid；其它平台为空）。博主改抖音号、改名，它都不变 */
    val uid: String = "",
    /** 最近一次检测到改号 / 改名之前的值（没检测到过变化则为空） */
    val previousHandle: String = "",
    val previousAuthor: String = "",
    /** 最近一次检测到改号 / 改名的时间（毫秒；0 = 没检测到过） */
    val changedAt: Long = 0L,
) {
    val key: String
        get() = SavedProfiles.keyOf(platform, profileId, profileUrl)
}

/**
 * 已保存博主主页的纯 Kotlin 归并、规范化、老记录迁移与增量早停判据（无 Android 依赖，附单测）。
 */
object SavedProfiles {

    private val DOUYIN_USER_REGEX = Regex("douyin\\.com/user/(MS4w[A-Za-z0-9_-]+)")
    private val DOUYIN_SHARE_REGEX = Regex("iesdouyin\\.com/share/user/([A-Za-z0-9._-]+)")
    private val BILI_SPACE_REGEX = Regex("(?:space|m)\\.bilibili\\.com/(?:space/)?(\\d+)")
    private val KUAISHOU_PROFILE_REGEX = Regex("kuaishou\\.com/profile/([A-Za-z0-9_-]+)")
    private val KUAISHOU_FW_REGEX = Regex("chenzhongtech\\.com/fw/user/([A-Za-z0-9_.-]+)")

    /** 构造规范主页 URL（无短链失效风险，可直接被 PlatformParser.detectProfile 识别） */
    fun canonicalUrl(platform: Platform, profileId: String): String {
        val id = profileId.trim()
        if (id.isEmpty()) return ""
        return when (platform) {
            Platform.DOUYIN -> "https://www.douyin.com/user/$id"
            Platform.BILIBILI -> "https://space.bilibili.com/$id"
            Platform.KUAISHOU -> "https://www.kuaishou.com/profile/$id"
            else -> ""
        }
    }

    /** 唯一键：有规范 profileId 用 `PLATFORM:id`，否则退回 `PLATFORM:raw:url` */
    fun keyOf(platform: Platform, profileId: String, fallbackUrl: String): String {
        val id = profileId.trim()
        return if (id.isNotEmpty()) "${platform.name}:$id"
        else "${platform.name}:raw:${fallbackUrl.trim()}"
    }

    /** 从任意链接或分享文本提取规范主页 ID（与 PlatformParser.detectProfile 规则一致） */
    fun extractProfileId(platform: Platform, text: String): String {
        val raw = text.trim()
        if (raw.isEmpty()) return ""
        return when (platform) {
            Platform.DOUYIN -> DOUYIN_USER_REGEX.find(raw)?.groupValues?.get(1)
                ?: DOUYIN_SHARE_REGEX.find(raw)?.groupValues?.get(1)
                ?: ""
            Platform.BILIBILI -> BILI_SPACE_REGEX.find(raw)?.groupValues?.get(1) ?: ""
            Platform.KUAISHOU -> KUAISHOU_PROFILE_REGEX.find(raw)?.groupValues?.get(1)
                ?: KUAISHOU_FW_REGEX.find(raw)?.groupValues?.get(1)
                ?: ""
            else -> ""
        }
    }

    /**
     * 插入或更新一个博主：
     * - 按 [SavedProfile.key]（以及可选的 [replacedKey]，用于短链记录展开后升级为规范键）去重；
     * - 保留旧条目里已有的昵称/头像/全量作品数（新数据为空或 0 时不把好数据盖掉）；
     * - 若本次是提前停页的局部拉取（[preserveLargerTotal] = true），总作品数取两者较大值；
     * - 按 [SavedProfile.lastCheckedAt] 降序排列。
     */
    fun upsert(
        list: List<SavedProfile>,
        incoming: SavedProfile,
        replacedKey: String? = null,
        preserveLargerTotal: Boolean = false
    ): List<SavedProfile> {
        val targetKeys = buildSet {
            add(incoming.key)
            if (!replacedKey.isNullOrBlank()) add(replacedKey)
        }
        val existing = list.firstOrNull { it.key in targetKeys }
        val normalizedId = incoming.profileId.trim().ifBlank { existing?.profileId.orEmpty() }
        val normalizedUrl = canonicalUrl(incoming.platform, normalizedId)
            .ifBlank { incoming.profileUrl.trim() }
            .ifBlank { existing?.profileUrl.orEmpty() }
        val total = when {
            incoming.lastTotalWorks <= 0 -> existing?.lastTotalWorks ?: 0
            preserveLargerTotal -> maxOf(incoming.lastTotalWorks, existing?.lastTotalWorks ?: 0)
            else -> incoming.lastTotalWorks
        }
        val merged = SavedProfile(
            platform = incoming.platform,
            profileId = normalizedId,
            profileUrl = normalizedUrl,
            author = incoming.author.trim().ifBlank { existing?.author.orEmpty() },
            avatarUrl = incoming.avatarUrl.trim().ifBlank { existing?.avatarUrl.orEmpty() },
            lastCheckedAt = if (incoming.lastCheckedAt > 0L) incoming.lastCheckedAt
            else existing?.lastCheckedAt ?: 0L,
            lastTotalWorks = total,
            completeFetch = incoming.completeFetch || (existing?.completeFetch == true),
            lastStatus = incoming.lastStatus.ifBlank { existing?.lastStatus.orEmpty() },
            // 身份字段：这次拿到的优先，没拿到（空串）就保留原来的；变化历史同理
            handle = incoming.handle.ifBlank { existing?.handle.orEmpty() },
            uid = incoming.uid.ifBlank { existing?.uid.orEmpty() },
            previousHandle = incoming.previousHandle.ifBlank { existing?.previousHandle.orEmpty() },
            previousAuthor = incoming.previousAuthor.ifBlank { existing?.previousAuthor.orEmpty() },
            changedAt = if (incoming.changedAt > 0L) incoming.changedAt else existing?.changedAt ?: 0L
        )
        val remaining = list.filterNot { it.key in targetKeys || it.key == merged.key }
        return (listOf(merged) + remaining).sortedByDescending { it.lastCheckedAt }
    }

    /**
     * 从历史下载记录（仅 `isProfile == true`）一次性迁移出「已下载的博主」。
     * 同一博主的多条批次记录自动合并；迁移条目默认 `completeFetch = false`（保守策略：
     * 不假定历史批次曾完整拉完，首次拉新走一次全量后自动开启早停）。
     */
    fun migrateFromRecords(records: List<DownloadRecord>): List<SavedProfile> {
        var result = emptyList<SavedProfile>()
        // 从旧到新依次 upsert，让最新记录的昵称/头像/时间戳覆盖更早批次
        records
            .filter { it.isProfile }
            .sortedBy { it.timestamp }
            .forEach { rec ->
                val id = rec.mediaId.trim().ifBlank { extractProfileId(rec.platform, rec.shareText) }
                val url = canonicalUrl(rec.platform, id).ifBlank { rec.shareText.trim() }
                if (url.isBlank()) return@forEach
                val profile = SavedProfile(
                    platform = rec.platform,
                    profileId = id,
                    profileUrl = url,
                    author = rec.title.trim(),
                    avatarUrl = rec.avatarUrl.trim(),
                    lastCheckedAt = rec.timestamp,
                    lastTotalWorks = 0,
                    completeFetch = false,
                    lastStatus = ""
                )
                result = upsert(result, profile)
            }
        return result
    }

    /** 这次拉新拿到的博主身份：昵称（作品列表接口）、抖音号（资料接口）、数字 uid（作品列表接口） */
    data class Identity(val author: String, val handle: String, val uid: String)

    /**
     * 身份变化：[handle] 是「旧抖音号 to 新抖音号」，[name] 是「旧昵称 to 新昵称」；没变的那一段为 null。
     * 只有两边都非空且不同才算变化——查不到抖音号、或拿空值顶替，都不能当成「改了」。
     */
    data class Change(
        val handle: Pair<String, String>? = null,
        val name: Pair<String, String>? = null
    ) {
        val any: Boolean get() = handle != null || name != null

        /** 给人看的说明（不带博主名），如「抖音号 dy6waq2pw5bb → kuaikuailelellll，改名 樂 → 新名」 */
        fun describe(): String = listOfNotNull(
            handle?.let { "抖音号 ${it.first} → ${it.second}" },
            name?.let { "改名 ${it.first} → ${it.second}" },
        ).joinToString("，")
    }

    /**
     * 把这次拉新拿到的身份并进要保存的博主记录，并和库里原来的（[before]）比对出变化。
     * - 抖音号 / 数字 uid：这次拿到了就用这次的，没拿到保留原来的；
     * - 变化历史：变了就记下变化前的值和时间，没变就保留原有的历史。
     *
     * 背景实测（2026-12-24）：博主改抖音号后 sec_uid、uid 都不变，变的只有抖音号和昵称；
     * 而作品列表接口登录态下也不返回抖音号，所以抖音号只能靠资料接口单独查。
     */
    fun applyIdentity(
        incoming: SavedProfile,
        before: SavedProfile?,
        identity: Identity,
        nowMs: Long
    ): Pair<SavedProfile, Change> {
        val oldHandle = before?.handle.orEmpty()
        val oldAuthor = before?.author.orEmpty()
        val handleChange =
            if (oldHandle.isNotBlank() && identity.handle.isNotBlank() && identity.handle != oldHandle) oldHandle to identity.handle
            else null
        val nameChange =
            if (oldAuthor.isNotBlank() && identity.author.isNotBlank() && identity.author != oldAuthor) oldAuthor to identity.author
            else null
        val change = Change(handleChange, nameChange)
        val merged = incoming.copy(
            handle = identity.handle.ifBlank { oldHandle },
            uid = identity.uid.ifBlank { before?.uid.orEmpty() },
            previousHandle = if (handleChange != null) oldHandle else before?.previousHandle.orEmpty(),
            previousAuthor = if (nameChange != null) oldAuthor else before?.previousAuthor.orEmpty(),
            changedAt = if (change.any) nowMs else before?.changedAt ?: 0L,
        )
        return merged to change
    }

    /** [applyIdentity] 的常用形态：只要合并后的记录，不关心变化（首次把博主存进列表时用） */
    fun withIdentity(incoming: SavedProfile, before: SavedProfile?, identity: Identity): SavedProfile =
        applyIdentity(incoming, before, identity, System.currentTimeMillis()).first

    /**
     * 增量拉新分页早停判据：
     * 当前页拉回的作品 ID 列表非空、且**本页每一个作品都已下载过**时，说明已跨过上次断点
     * （即便首页前几条有置顶旧作品，只要发过任何 1 条新作品，本页就会出现未知 ID 而不会误停）。
     */
    fun shouldStopAfterPage(pageWorkIds: List<String>, isKnown: (String) -> Boolean): Boolean {
        val valid = pageWorkIds.filter { it.isNotBlank() }
        return valid.isNotEmpty() && valid.all(isKnown)
    }
}
