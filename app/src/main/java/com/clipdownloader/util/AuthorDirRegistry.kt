package com.clipdownloader.util

import android.content.Context
import com.clipdownloader.model.Platform
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

/**
 * 博主目录登记表：主页 ID → 作者目录名，存在应用私有目录的 `author_dirs.json`，不随下载记录清空而丢失。
 *
 * 为什么要单独存一份：主页下载的作品放在「以博主名命名的目录」里，博主改名后新作品该落回哪个目录，
 * 以前只能从下载记录里查——记录会被清空，清空之后新作品就会按新名字另建目录，同一个人被拆成两个目录。
 * 只要给一位博主下载过作品，就把「他用的是哪个目录」记在这里，之后不管记录还在不在都找得回。
 * 作品库也靠它（反过来查）把目录里没有记录的作品认回博主名下。
 */
class AuthorDirRegistry internal constructor(private val file: File) {

    private val lock = Any()
    /** 「平台|主页ID」→ 作者目录名 */
    private val folders = LinkedHashMap<String, String>()
    private var loaded = false

    companion object {
        private const val FILE_NAME = "author_dirs.json"
        private val gson = Gson()
        private val TYPE = object : TypeToken<LinkedHashMap<String, String>>() {}.type
        @Volatile private var instance: AuthorDirRegistry? = null

        fun get(context: Context): AuthorDirRegistry =
            instance ?: synchronized(this) {
                instance ?: AuthorDirRegistry(File(context.applicationContext.filesDir, FILE_NAME))
                    .also { instance = it }
            }

        private fun keyOf(platform: Platform, profileId: String) = "${platform.name}|${profileId.trim()}"
    }

    /** 这位博主登记过的作者目录名；没登记过返回 null */
    fun folderOf(platform: Platform, profileId: String): String? = synchronized(lock) {
        ensureLoaded()
        folders[keyOf(platform, profileId)]?.takeIf { it.isNotBlank() }
    }

    /**
     * 登记这位博主用的作者目录名。已经登记过的不改：目录名沿用最早的那个，博主改名后也不换
     */
    fun remember(platform: Platform, profileId: String, folder: String) {
        synchronized(lock) {
            ensureLoaded()
            val id = profileId.trim()
            val name = folder.trim()
            if (id.isBlank() || name.isBlank()) return
            val key = keyOf(platform, id)
            if (folders.containsKey(key) || folders[key] == name) return
            folders[key] = name
            saveLocked()
        }
    }

    /** 反过来的一份：「平台|作者目录名」→ 主页 ID */
    fun idByFolder(): Map<String, String> = synchronized(lock) {
        ensureLoaded()
        folders.entries.associate { (key, folder) ->
            "${key.substringBefore('|')}|$folder" to key.substringAfter('|')
        }
    }

    /** 已登记的博主数 */
    val size: Int
        get() = synchronized(lock) {
            ensureLoaded()
            folders.size
        }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        runCatching {
            gson.fromJson<LinkedHashMap<String, String>>(file.readText(Charsets.UTF_8), TYPE)
        }.getOrNull()?.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) folders[k] = v }
    }

    private fun saveLocked() {
        runCatching {
            file.parentFile?.mkdirs()
            val text = gson.toJson(folders)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
