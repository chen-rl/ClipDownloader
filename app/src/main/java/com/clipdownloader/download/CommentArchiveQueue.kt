package com.clipdownloader.download

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.clipdownloader.model.CommentGuard
import com.clipdownloader.model.WorkComments
import com.clipdownloader.util.LogFile
import com.clipdownloader.util.PreferencesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 全局串行评论抓取队列（进程内单例）：
 * - 全应用同一时刻最多只抓 1 个抖音作品的评论，避免「后台自动归档 + 详情页手点」并发撞风控；
 * - 按 `workToken` 自动去重：详情页打开正在后台抓的作品时直接复用到同一进度，不发第二份请求；
 * - 用户在详情页触发的交互任务插队到队首，后台批量任务排在其后且作品间带随机冷却（2.8–4.8s）；
 * - 共享 [CommentGuard.CircuitBreaker]：触发风控熔断后立刻清空剩余后台排队并冷却 15 分钟；
 * - 每次进度更新与任务结束通过主线程监听器回推给 `WorkDetailActivity` 与 `MainActivity`（实时刷作品库角标）。
 */
class CommentArchiveQueue private constructor(context: Context) {

    data class Task(
        val awemeId: String,
        val workToken: String,
        val workDir: File,
        val workTitle: String = "",
        val workAuthor: String = "",
        /** true = 后台自动触发（严格遵守冷却期、熔断时清空）；false = 用户在详情页显式点按 */
        val isAuto: Boolean = true,
        val activityRef: WeakReference<Activity>? = null
    )

    /** 单个作品的当前队列状态（供作品详情页实时渲染） */
    data class WorkState(
        val active: Boolean = false,
        val queuedPosition: Int = 0, // >0 表示排在队里第几位
        val progress: String = "",
        val lastError: String = ""
    )

    data class CompletionEvent(
        val workToken: String,
        val archive: WorkComments.Archive?,
        val downloadedImages: Int,
        val error: String,
        val isAuto: Boolean,
        val riskTripped: Boolean
    )

    private val appContext = context.applicationContext
    private val prefs = PreferencesManager(appContext)
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fetcher = DouyinCommentFetcher()

    /** 全应用共享的抖音评论风控熔断器 */
    val circuitBreaker = CommentGuard.CircuitBreaker()

    private val lock = Any()
    private val pending = ArrayDeque<Task>()
    private var activeTask: Task? = null
    private var activeProgress: String = ""
    private var workerRunning = false

    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()
    private val completionListeners = CopyOnWriteArrayList<(CompletionEvent) -> Unit>()

    companion object {
        private const val TAG = "CommentArchiveQueue"
        @Volatile private var instance: CommentArchiveQueue? = null

        fun get(context: Context): CommentArchiveQueue =
            instance ?: synchronized(this) {
                instance ?: CommentArchiveQueue(context).also { instance = it }
            }
    }

    /**
     * 入队一个评论抓取任务。
     *
     * @return 入队状态文案（如 `"已在后台拉取"` / `"触发风控冷却"`），null 表示已正常入队开始
     */
    fun enqueue(task: Task): String? {
        if (task.awemeId.isBlank()) return "缺少抖音作品 ID"
        if (task.isAuto && circuitBreaker.isInCooldown()) {
            val msg = circuitBreaker.cooldownSummary()
            LogFile.w(TAG, "跳过自动抓评（熔断冷却中）aweme=${task.awemeId}：$msg")
            return msg
        }
        synchronized(lock) {
            if (activeTask?.workToken == task.workToken || activeTask?.awemeId == task.awemeId) {
                return "正在拉取该作品评论"
            }
            val dupIdx = pending.indexOfFirst { it.workToken == task.workToken || it.awemeId == task.awemeId }
            if (dupIdx >= 0) {
                // 若用户显式点按了已在后台排队的作品，把它提到队首优先处理
                if (!task.isAuto) {
                    val existing = pending.removeAt(dupIdx)
                    pending.addFirst(task.copy(workTitle = task.workTitle.ifBlank { existing.workTitle }))
                    notifyStateChanged()
                }
                return null
            }
            if (!task.isAuto) {
                // 用户显式点「拉取/更新评论」插队到最前并放行一次探测
                circuitBreaker.allowManualProbe()
                pending.addFirst(task)
            } else {
                pending.addLast(task)
            }
            if (!workerRunning) {
                workerRunning = true
                startWorkerLocked()
            }
        }
        notifyStateChanged()
        return null
    }

    /** 清空所有尚未开始的后台自动任务（用户不想等或触发熔断时调用） */
    fun cancelPendingAuto(): Int {
        val removed: Int
        synchronized(lock) {
            val before = pending.size
            pending.removeAll { it.isAuto }
            removed = before - pending.size
        }
        if (removed > 0) notifyStateChanged()
        return removed
    }

    /** 查询指定作品当前是否正在拉取或排队中 */
    fun stateOf(workToken: String): WorkState {
        synchronized(lock) {
            if (activeTask?.workToken == workToken) {
                return WorkState(
                    active = true,
                    progress = activeProgress.ifBlank { "正在拉取抖音评论…" }
                )
            }
            val idx = pending.indexOfFirst { it.workToken == workToken }
            if (idx >= 0) {
                return WorkState(
                    active = false,
                    queuedPosition = idx + 1,
                    progress = "排队等待保存评论（前方 ${idx + 1} 个作品）…"
                )
            }
            return WorkState()
        }
    }

    fun addStateListener(listener: () -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    fun addCompletionListener(listener: (CompletionEvent) -> Unit) {
        completionListeners.add(listener)
    }

    fun removeCompletionListener(listener: (CompletionEvent) -> Unit) {
        completionListeners.remove(listener)
    }

    private fun startWorkerLocked() {
        workerScope.launch {
            var completedCount = 0
            while (true) {
                val task = synchronized(lock) {
                    val next = pending.removeFirstOrNull()
                    if (next == null) {
                        activeTask = null
                        activeProgress = ""
                        workerRunning = false
                        null
                    } else {
                        activeTask = next
                        activeProgress = if (next.isAuto) "后台正在自动保存评论…" else "正在拉取抖音评论…"
                        next
                    }
                }
                if (task == null) {
                    notifyStateChanged()
                    break
                }

                // 再次检查冷却期：上一作品刚触发熔断时，排队的后台自动任务立刻跳过
                if (task.isAuto && circuitBreaker.isInCooldown()) {
                    val dropped = cancelPendingAuto()
                    LogFile.w(TAG, "熔断生效，放弃 aweme=${task.awemeId} 及后续 $dropped 个自动抓评任务")
                    notifyStateChanged()
                    continue
                }

                // 连续拉多个作品时，作品之间留随机防风控冷却间隔
                if (completedCount > 0) {
                    val gap = CommentGuard.jitterMs(CommentGuard.WORK_GAP_MIN_MS, CommentGuard.WORK_GAP_MAX_MS)
                    synchronized(lock) {
                        activeProgress = "防风控间隔等待中…"
                    }
                    notifyStateChanged()
                    delay(gap)
                }

                notifyStateChanged()
                val limit = prefs.getCommentLimit()
                val res = try {
                    fetcher.fetchAndSave(
                        awemeId = task.awemeId,
                        workToken = task.workToken,
                        workDir = task.workDir,
                        workTitle = task.workTitle,
                        workAuthor = task.workAuthor,
                        maxComments = limit,
                        maxRepliesPerComment = CommentGuard.maxRepliesPerThread(limit),
                        maxReplyThreads = CommentGuard.maxReplyThreads(limit),
                        activity = task.activityRef?.get(),
                        circuitBreaker = circuitBreaker,
                        onProgress = { msg ->
                            synchronized(lock) {
                                if (activeTask?.workToken == task.workToken) {
                                    activeProgress = if (task.isAuto) "自动保存评论：$msg" else msg
                                }
                            }
                            notifyStateChanged()
                        }
                    )
                } catch (e: Exception) {
                    LogFile.w(TAG, "评论队列执行异常 aweme=${task.awemeId}: ${e.message}")
                    DouyinCommentFetcher.FetchResult(null, error = "拉取评论异常：${e.javaClass.simpleName}")
                }

                if (res.riskTripped) {
                    val dropped = cancelPendingAuto()
                    LogFile.w(TAG, "触发抖音评论风控熔断，已取消后续 $dropped 个自动抓评任务")
                }

                completedCount++
                synchronized(lock) {
                    activeTask = null
                    activeProgress = ""
                }
                notifyStateChanged()
                notifyCompleted(
                    CompletionEvent(
                        workToken = task.workToken,
                        archive = res.archive,
                        downloadedImages = res.downloadedImages,
                        error = res.error,
                        isAuto = task.isAuto,
                        riskTripped = res.riskTripped
                    )
                )
            }
        }
    }

    private fun notifyStateChanged() {
        mainHandler.post { stateListeners.forEach { it() } }
    }

    private fun notifyCompleted(event: CompletionEvent) {
        mainHandler.post { completionListeners.forEach { it(event) } }
    }
}
