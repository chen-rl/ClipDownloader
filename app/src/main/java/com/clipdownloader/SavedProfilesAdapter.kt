package com.clipdownloader

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.recyclerview.widget.RecyclerView
import com.clipdownloader.databinding.ItemSavedProfileBinding
import com.clipdownloader.model.Platform
import com.clipdownloader.model.SavedProfile
import com.clipdownloader.util.ThumbLoader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「主页下载」页的已保存博主列表：
 * 点「拉新」直接增量拉取最新作品并按最高画质自动下载；
 * 点右侧「⋮」或长按可手动解析（选画质）、全量重新扫描、复制主页链接、移出列表。
 *
 * 副文案里带抖音号：博主改过抖音号的显示「旧号 → 新号」，改过名的附一句曾用名
 * （抖音号是博主唯一能自己改的标识，主页链接里的 sec_uid 不变，所以只提示、不影响拉新）。
 */
class SavedProfilesAdapter(
    private val onRefresh: (SavedProfile) -> Unit,
    private val onFullRescan: (SavedProfile) -> Unit,
    private val onManualParse: (SavedProfile) -> Unit,
    private val onRemove: (SavedProfile) -> Unit,
    private val onCopyLink: (SavedProfile) -> Unit
) : RecyclerView.Adapter<SavedProfilesAdapter.VH>() {

    private val items = mutableListOf<SavedProfile>()
    private var activeKey: String? = null
    private var busy: Boolean = false

    class VH(val binding: ItemSavedProfileBinding) : RecyclerView.ViewHolder(binding.root)

    fun submitList(newItems: List<SavedProfile>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun setRefreshState(activeKey: String?, busy: Boolean) {
        if (this.activeKey == activeKey && this.busy == busy) return
        this.activeKey = activeKey
        this.busy = busy
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemSavedProfileBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val profile = items[position]
        val b = holder.binding

        b.tvPlatform.text = profile.platform.displayName
        b.tvAuthor.text = profile.author.ifBlank {
            profile.profileId.ifBlank { profile.profileUrl }
        }
        b.tvSubtitle.text = subtitleOf(profile)
        ThumbLoader.load(b.imgAvatar, profile.avatarUrl.ifBlank { null }, null, profile.platform)

        val isCurrent = activeKey == profile.key
        b.btnRefresh.text = if (isCurrent) "拉新中…" else "拉新"
        b.btnRefresh.isEnabled = !busy
        b.btnRefresh.setOnClickListener { onRefresh(profile) }

        val showMenu: (View) -> Unit = { anchor ->
            val popup = PopupMenu(anchor.context, anchor)
            popup.menu.add(0, MENU_MANUAL, 0, "手动解析（可选画质）")
            popup.menu.add(0, MENU_FULL_RESCAN, 1, "全量重新扫描")
            popup.menu.add(0, MENU_COPY_LINK, 2, "复制主页链接")
            popup.menu.add(0, MENU_REMOVE, 3, "移出列表")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_MANUAL -> { onManualParse(profile); true }
                    MENU_FULL_RESCAN -> { onFullRescan(profile); true }
                    MENU_COPY_LINK -> { onCopyLink(profile); true }
                    MENU_REMOVE -> { onRemove(profile); true }
                    else -> false
                }
            }
            popup.show()
        }
        b.btnMore.isEnabled = !isCurrent
        b.btnMore.setOnClickListener(showMenu)
        b.root.setOnClickListener { if (!busy) onRefresh(profile) }
        b.root.setOnLongClickListener {
            if (!isCurrent) showMenu(b.btnMore)
            true
        }
    }

    private fun subtitleOf(profile: SavedProfile): String {
        val parts = mutableListOf<String>()
        if (profile.lastCheckedAt > 0L) {
            parts.add(TIME_FMT.format(Date(profile.lastCheckedAt)))
        }
        if (profile.lastStatus.isNotBlank()) {
            parts.add(profile.lastStatus)
        } else if (profile.lastTotalWorks > 0) {
            parts.add("共 ${profile.lastTotalWorks} 个作品")
        }
        if (parts.isEmpty()) return profile.profileId.ifBlank { profile.profileUrl }
        // 抖音号 / 曾用名另起一行：和「时间 · 状态」挤在一行会被截掉，而这正是要看的信息
        val identity = identityParts(profile)
        if (identity.isNotEmpty()) parts.add("\n" + identity.joinToString(" · "))
        return parts.joinToString(" · ")
    }

    companion object {
        private const val MENU_MANUAL = 1
        private const val MENU_FULL_RESCAN = 2
        private const val MENU_COPY_LINK = 4
        private const val MENU_REMOVE = 3

        /**
         * 副文案里的身份部分（纯函数，便于单测）：
         * - 抖音博主：改过号显示「抖音号 旧号 → 新号」，否则显示当前抖音号；没查到过抖音号就不显示；
         * - 改过名的附「曾用名 X」；其它平台没有抖音号，只可能有曾用名。
         */
        fun identityParts(profile: SavedProfile): List<String> {
            val out = mutableListOf<String>()
            if (profile.platform == Platform.DOUYIN) {
                when {
                    profile.previousHandle.isNotBlank() && profile.handle.isNotBlank() ->
                        out.add("抖音号 ${profile.previousHandle} → ${profile.handle}")
                    profile.handle.isNotBlank() -> out.add("抖音号 ${profile.handle}")
                }
            }
            if (profile.previousAuthor.isNotBlank() && profile.previousAuthor != profile.author) {
                out.add("曾用名 ${profile.previousAuthor}")
            }
            return out
        }

        private val TIME_FMT = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }
}
