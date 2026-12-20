package com.clipdownloader.download

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.clipdownloader.App
import com.clipdownloader.model.CommentGuard
import com.clipdownloader.model.WorkComments
import com.clipdownloader.util.LogFile
import com.clipdownloader.util.PreferencesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 全局串行评论抓取队列（进程内单例）：
 * - 全应用同一时刻最多只抓 1 个抖音作品的评论，避免「后台自动归档 + 详情页手点」并发撞风控；
 * - 按 `workToken` 自动去重：详情页打开正在后台抓的作品时直接复用到同一进度，不发第二份请求；
 * - 用户在详情页触发的交互任务插队到队首；后台任务排在其后，作品之间留随机冷却；
 * - 共享 [CommentGuard.CircuitBreaker]：触发风控熔断后立刻清空剩余后台排队并暂停（首次 3 分钟，反复触发最长 15 分钟）；
 * - 后台补齐任务（[Task.isBackfill]）用更慢的节奏，App 在前台、或补齐评论的前台服务（[CommentBackfillService]）在跑时进行，
 *   遇到网络异常时暂停一段时间再试（不记为作品失败）；
 * - 每次进度更新与任务结束通过主线程监听器回推给 `WorkDetailActivity` 与 `MainActivity`。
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
        /** 抓哪些：一次抓全 / 只抓主评 / 只补回复 */
        val phase: DouyinCommentFetcher.Phase = DouyinCommentFetcher.Phase.FULL,
        /** true = 后台补齐任务：慢节奏、App 在前台或前台服务在跑时才进行、网络异常时暂停而不是记失败 */
        val isBackfill: Boolean = false,
        /** 后台补齐任务的批次号：暂停 / 关闭开关时批次号加一，之前排队的补齐任务全部作废 */
        val backfillGen: Int = 0,
        val activityRef: WeakReference<Activity>? = null,
        /**
         * 「只补回复」任务的分片：一个上万条评论的作品有几千个楼要逐个请求，
         * 只剩它一个没补完时，把它的楼层拆给几路同时补（见 [CommentBackfill]）。[shardCount] > 1 时这是第 [shard] 份
         */
        val shard: Int = 0,
        val shardCount: Int = 1
    ) {
        /** 是否必须独占这个作品：主评 / 一次抓全必须独占，分片的「只补回复」任务之间可以并行 */
        val exclusive: Boolean
            get() = phase != DouyinCommentFetcher.Phase.REPLIES || shardCount <= 1
    }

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
        val riskTripped: Boolean,
        val isBackfill: Boolean = false,
        val networkError: Boolean = false,
        /** 这次任务把它负责的阶段抓完了（主评补完 / 回复补完 / 一次抓全） */
        val completed: Boolean = false
    )

    private val appContext = context.applicationContext
    private val prefs = PreferencesManager(appContext)
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    // 抓取器每个任务新建一个实例：任务自己的状态（中止检查、自适应节奏、请求间隔日志）都在实例里，
    // 多路并行时不会互相覆盖；HTTP 客户端和跨线程最小间隔是全局共享的

    /** 全应用共享的抖音评论风控熔断器 */
    val circuitBreaker = CommentGuard.CircuitBreaker()

    /** 队列把任务跑空时回调（在工作线程）：后台补齐的驱动器据此重算待补清单 */
    @Volatile var onIdle: (() -> Unit)? = null

    private val lock = Any()
    private val pending = ArrayDeque<Task>()

    /** 一个正在跑的任务及其进度文案（每个工作线程最多持有一个） */
    private class Running(val task: Task) {
        @Volatile var progress: String = ""
    }

    /** 所有正在跑的任务 */
    private val running = ArrayList<Running>()

    /** 最近开始的那个任务：状态文案看它 */
    @Volatile private var latestRunning: Running? = null

    /** 活着的工作线程数（最多 [parallelism] 个） */
    private var workerCount = 0

    /** 自适应节奏：后台补齐用它时，请求间隔和并行路数按风控信号动态调整 */
    private val adaptivePace = CommentGuard.AdaptivePace()

    /** 本次进程内发出的评论请求数 / 出现的风控信号数（设置页「当前节奏」显示用） */
    private val requestCount = java.util.concurrent.atomic.AtomicInteger()
    private val riskSignalCount = java.util.concurrent.atomic.AtomicInteger()

    /** 后台补齐因网络异常暂停到的时刻（elapsedRealtime 毫秒） */
    @Volatile private var backfillSuspendUntilElapsed = 0L

    /** 后台补齐连续遇到网络异常的次数（成功一次清零），决定下次暂停多久 */
    private var networkFailStreak = 0

    /** 后台补齐批次号：暂停 / 关闭开关时加一，之前排队的补齐任务（[Task.backfillGen] 不同）作废 */
    private var backfillCancelGeneration = 0

    /** 有用户任务插队时发一个信号，把正在等待的后台补齐任务叫醒来让路 */
    private val wakeSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 后台补齐当前为什么没在跑（风控冷却 / 网络异常 / App 在后台）；空串 = 正常进行 */
    @Volatile var backfillHoldReason: String = ""
        private set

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
     * @return 不能入队的原因（如 `"正在拉取该作品评论"` / `"触发风控冷却…"`），null 表示已入队
     */
    fun enqueue(task: Task): String? {
        if (task.awemeId.isBlank()) return "缺少抖音作品 ID"
        syncAdaptiveConfig()
        if (task.isAuto && circuitBreaker.isInCooldown()) {
            val msg = circuitBreaker.cooldownSummary()
            LogFile.w(TAG, "跳过自动抓评（熔断冷却中）aweme=${task.awemeId}：$msg")
            return msg
        }
        synchronized(lock) {
            // 同一个作品：必须独占的任务（主评 / 一次抓全）不能和它的任何任务同时跑；
            // 分片补回复的任务之间可以并行，但同一份分片不重复排队
            fun conflictsWith(other: Task): Boolean =
                (other.workToken == task.workToken || other.awemeId == task.awemeId) &&
                    (task.exclusive || other.exclusive || other.shard == task.shard)
            if (running.any { conflictsWith(it.task) }) {
                return "正在拉取该作品评论"
            }
            if (pending.any { conflictsWith(it) }) {
                // 点了正在后台排队补齐的作品（手动拉取 / 切到它的「评论」页）：用新任务顶替——
                // 撤掉它排着的后台任务（可能有好几份分片），换成提到队首、一次抓全、常规节奏的这一个
                if (!task.isBackfill) {
                    val first = pending.first { it.workToken == task.workToken || it.awemeId == task.awemeId }
                    pending.removeAll { it.workToken == task.workToken || it.awemeId == task.awemeId }
                    pending.addFirst(
                        task.copy(
                            workTitle = task.workTitle.ifBlank { first.workTitle },
                            workAuthor = task.workAuthor.ifBlank { first.workAuthor }
                        )
                    )
                    wakeSignal.tryEmit(Unit)
                }
                return null
            }
            if (!task.isAuto) {
                // 用户显式点「拉取/更新评论」插队到最前并放行一次探测
                circuitBreaker.allowManualProbe()
                pending.addFirst(task)
            } else if (task.isBackfill) {
                pending.addLast(task.copy(backfillGen = backfillCancelGeneration))
            } else {
                // 刚下载完的自动归档、切到「评论」页的自动补拉：都排在后台补齐任务前面
                pending.addFirst(task)
            }
            while (workerCount < parallelism()) startWorkerLocked()
            // 叫醒正在等待的后台补齐任务，让它发现自己该让路
            if (!task.isBackfill) wakeSignal.tryEmit(Unit)
        }
        notifyStateChanged()
        return null
    }

    /** 清空所有尚未开始的后台自动任务（用户关开关或触发熔断时调用）；进行中的后台补齐任务也会尽快收手 */
    fun cancelPendingAuto(): Int {
        val removed: Int
        synchronized(lock) {
            val before = pending.size
            pending.removeAll { it.isAuto }
            removed = before - pending.size
            backfillCancelGeneration++
        }
        wakeSignal.tryEmit(Unit)
        if (removed > 0) notifyStateChanged()
        return removed
    }

    /** 清空尚未开始的后台补齐任务（用户暂停 / 关闭开关时调用）：连同正在等待条件的那个一起作废 */
    fun cancelPendingBackfill(): Int {
        val removed: Int
        synchronized(lock) {
            val before = pending.size
            pending.removeAll { it.isBackfill }
            removed = before - pending.size
            backfillCancelGeneration++
        }
        wakeSignal.tryEmit(Unit)
        if (removed > 0) notifyStateChanged()
        return removed
    }

    /** 现在允许几路并行（自适应节奏会变） */
    fun currentParallelism(): Int = parallelism()

    /** 后台补齐当前的状态文案（界面显示用）；空串 = 没有在等什么 */
    fun backfillStatusText(): String {
        val r = latestRunning ?: return ""
        return when {
            backfillHoldReason.isNotBlank() -> backfillHoldReason
            r.task.isBackfill -> r.progress
            else -> ""
        }
    }

    /** 是否有后台补齐任务正在跑（不是在等待条件） */
    fun isBackfillTaskRunning(): Boolean =
        backfillHoldReason.isBlank() && synchronized(lock) { running.any { it.task.isBackfill } }

    /** 叫醒正在等待的后台补齐任务，让它立刻重新看一眼条件是否满足（比如常驻通知的服务起来了） */
    fun wakeBackfill() {
        wakeSignal.tryEmit(Unit)
    }

    /** 任务结束（或让路 / 作废）：从「正在跑」里拿掉，并叫醒在等的其它工作线程 */
    private fun releaseSlot(run: Running) {
        synchronized(lock) { running.remove(run) }
        wakeSignal.tryEmit(Unit)
    }

    /** 这个任务用的节奏：后台补齐按「稳 / 快」设置，其余都是常规节奏 */
    private fun paceOf(task: Task): CommentGuard.Pace = when {
        !task.isBackfill -> CommentGuard.Pace.NORMAL
        adaptiveOn() -> CommentGuard.Pace.ADAPTIVE
        else -> CommentGuard.Pace.BACKFILL
    }

    /** 查询指定作品当前是否正在拉取或排队中 */
    fun stateOf(workToken: String): WorkState {
        synchronized(lock) {
            running.firstOrNull { it.task.workToken == workToken }?.let {
                return WorkState(
                    active = true,
                    progress = it.progress.ifBlank { "正在拉取抖音评论…" }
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

    /**
     * 同时最多几个工作线程：用户任务永远独占，只有后台补齐任务可以并行。
     * 「稳」档是串行（1）；自适应按它当前爬到的路数
     */
    private fun parallelism(): Int = if (adaptiveOn()) adaptivePace.streams() else 1

    /** 后台补齐是否用自适应节奏 */
    private fun adaptiveOn(): Boolean =
        prefs.getCommentBackfillSpeed() == PreferencesManager.BACKFILL_SPEED_ADAPTIVE

    /** 把设置里的细项（单路最快间隔 / 最多几路 / 观察期）同步给自适应节奏；每次入队时调一次，很便宜 */
    private fun syncAdaptiveConfig() {
        adaptivePace.reconfigure(
            minDelayMs = prefs.getCommentBackfillMinDelayMs(),
            maxStreams = prefs.getCommentBackfillMaxStreams(),
            speedUpEvery = prefs.getCommentBackfillSpeedUpEvery()
        )
    }

    /** 当前节奏（设置页「当前节奏」显示用）：现在几路、间隔多少、本次进程发了多少请求、出过几次风控信号 */
    data class PaceStatus(
        val adaptive: Boolean,
        val streams: Int,
        val maxStreams: Int,
        val delayMs: Long,
        val requests: Int,
        val riskSignals: Int
    )

    fun paceStatus(): PaceStatus {
        // 用户刚改过细项、还没等到下一次入队：先同步一次，界面上立刻能看到
        syncAdaptiveConfig()
        val on = adaptiveOn()
        return PaceStatus(
            adaptive = on,
            streams = if (on) adaptivePace.streams() else 1,
            maxStreams = if (on) adaptivePace.maxStreams() else 1,
            delayMs = if (on) adaptivePace.currentDelayMs() else 0L,
            requests = requestCount.get(),
            riskSignals = riskSignalCount.get()
        )
    }

    private fun startWorkerLocked() {
        workerCount++
        workerScope.launch {
            var completedCount = 0
            while (true) {
                // 1) 取下一个任务。并行时：用户任务必须独占（有任务在跑就先等）；
                //    后台补齐任务不跟用户任务同时跑（有用户任务在跑或排着队就让路）
                var slot: Running? = null
                val idle = synchronized(lock) {
                    if (workerCount > parallelism()) {
                        // 并行度降了（比如出了风控信号回到单路）：多出来的工作线程退出
                        workerCount--
                        true
                    } else {
                        val next = pending.removeFirstOrNull()
                        when {
                            next == null -> {
                                workerCount--
                                true
                            }
                            running.isNotEmpty() && (!next.isBackfill || running.any { !it.task.isBackfill }) -> {
                                pending.addFirst(next)
                                false
                            }
                            else -> {
                                slot = Running(next).also { running.add(it); latestRunning = it }
                                false
                            }
                        }
                    }
                }
                if (idle) {
                    notifyStateChanged()
                    try {
                        onIdle?.invoke()
                    } catch (e: Exception) {
                        LogFile.w(TAG, "队列空闲回调异常: ${e.message}")
                    }
                    break
                }
                val run = slot
                if (run == null) {
                    // 得等正在跑的那个结束（它结束时会发信号）；最多 2 秒复查一次
                    withTimeoutOrNull(2000L) { wakeSignal.first() }
                    continue
                }
                val task = run.task
                run.progress = when {
                    task.isBackfill -> "后台补齐评论…"
                    task.isAuto -> "后台正在自动保存评论…"
                    else -> "正在拉取抖音评论…"
                }

                // 后台补齐：只在 App 前台、不在冷却 / 网络暂停期、（开了仅 WiFi 时）连着 WiFi 才进行。
                // 等待期间被暂停 / 关闭 → 作废；来了用户任务 → 排回队尾让路；作品目录已删 → 跳过
                if (task.isBackfill) {
                    val cancelled = !awaitBackfillReady(task)
                    val yieldToUser = !cancelled && synchronized(lock) {
                        pending.any { !it.isBackfill } || running.any { !it.task.isBackfill }
                    }
                    val dirGone = !cancelled && !yieldToUser && !task.workDir.isDirectory
                    if (cancelled || yieldToUser || dirGone) {
                        LogFile.d(
                            TAG,
                            "后台补齐任务跳过 aweme=${task.awemeId}" +
                                "（已取消=$cancelled，给用户任务让路=$yieldToUser，作品目录不在=$dirGone）"
                        )
                        synchronized(lock) {
                            running.remove(run)
                            if (yieldToUser) pending.addLast(task)
                        }
                        wakeSignal.tryEmit(Unit)
                        continue
                    }
                }
                if (task.isAuto && circuitBreaker.isInCooldown()) {
                    val dropped = cancelPendingAuto()
                    LogFile.w(TAG, "熔断生效，放弃 aweme=${task.awemeId} 及后续 $dropped 个自动抓评任务")
                    releaseSlot(run)
                    notifyStateChanged()
                    continue
                }

                // 两个作品之间留随机防风控间隔（后台补齐的间隔长得多）。上一次请求的时刻记在设置里，
                // 进程被杀掉重启之后同样要隔够
                run {
                    val backfill = task.isBackfill
                    val gap = CommentGuard.workGapMs(paceOf(task))
                    val lastAt = prefs.getCommentLastRequestAt()
                    val wait = CommentGuard.waitBeforeNextWork(
                        gapMs = gap,
                        sinceLastRequestMs = if (lastAt > 0L) System.currentTimeMillis() - lastAt else null,
                        previousTaskInProcess = completedCount > 0
                    )
                    if (wait > 0L) {
                        run.progress = if (backfill) "后台补齐评论：防风控间隔等待中…" else "防风控间隔等待中…"
                        notifyStateChanged()
                        delay(wait)
                    }
                }

                notifyStateChanged()
                val limit = prefs.getCommentLimit()
                val pace = paceOf(task)
                val prefix = when {
                    task.isBackfill -> "后台补齐评论："
                    task.isAuto -> "自动保存评论："
                    else -> ""
                }
                val res = try {
                    DouyinCommentFetcher().fetchAndSave(
                        awemeId = task.awemeId,
                        workToken = task.workToken,
                        workDir = task.workDir,
                        workTitle = task.workTitle,
                        workAuthor = task.workAuthor,
                        maxComments = limit,
                        maxRepliesPerComment = CommentGuard.maxRepliesPerThread(limit),
                        maxReplyThreads = CommentGuard.maxReplyThreads(limit),
                        phase = task.phase,
                        shard = task.shard,
                        shardCount = task.shardCount,
                        // 用户暂停 / 关了开关 / 触发熔断：这个后台任务做完手上这一次请求就停，已抓到的先存盘
                        abortCheck = if (task.isBackfill) ({
                            synchronized(lock) { task.backfillGen != backfillCancelGeneration }
                        }) else null,
                        pace = pace,
                        activity = task.activityRef?.get(),
                        circuitBreaker = circuitBreaker,
                        onRequestSent = {
                            prefs.setCommentLastRequestAt(System.currentTimeMillis())
                            requestCount.incrementAndGet()
                        },
                        onRiskSignal = { riskSignalCount.incrementAndGet() },
                        // 后台补齐只补回复的一轮有额度：评论多的作品分几轮补，不长时间占着队列
                        maxReplyRequestsThisSession = if (task.isBackfill) {
                            CommentGuard.BACKFILL_REPLY_REQUESTS_PER_SESSION
                        } else Int.MAX_VALUE,
                        // 多路并行时，跨线程的任意两次请求之间至少隔这么久（串行时不限）
                        // 多路并行时，跨线程的任意两次请求之间至少隔这么久（串行时不限）
                        minRequestGapMs = if (task.isBackfill && adaptiveOn()) CommentGuard.ADAPTIVE_MIN_REQUEST_GAP_MS else 0L,
                        adaptive = if (task.isBackfill && adaptiveOn()) adaptivePace else null,
                        onProgress = { msg ->
                            run.progress = prefix + msg
                            notifyStateChanged()
                        }
                    )
                } catch (e: OutOfMemoryError) {
                    // 评论太多、内存装不下：按这个任务失败处理，不让整个 App 崩溃后又被拉起来从头抓
                    LogFile.e(TAG, "内存不足，aweme=${task.awemeId} 的评论处理不了", e)
                    DouyinCommentFetcher.FetchResult(null, error = "内存不足：这个作品的评论太多，本机内存装不下")
                } catch (e: Exception) {
                    LogFile.w(TAG, "评论队列执行异常 aweme=${task.awemeId}: ${e.message}")
                    DouyinCommentFetcher.FetchResult(null, error = "拉取评论异常：${e.javaClass.simpleName}")
                }

                if (task.isBackfill) {
                    if (res.networkError) {
                        // 网络异常不算风控、不算作品失败：先等 30 秒再试，连续失败逐次翻倍（最长 10 分钟）
                        networkFailStreak++
                        val suspendMs = CommentGuard.backfillNetworkSuspendMs(networkFailStreak)
                        backfillSuspendUntilElapsed = SystemClock.elapsedRealtime() + suspendMs
                        LogFile.w(TAG, "补齐评论遇到网络异常（连续第 $networkFailStreak 次），${suspendMs / 1000} 秒后再试")
                    } else {
                        networkFailStreak = 0
                    }
                }
                if (res.riskTripped) {
                    val dropped = cancelPendingAuto()
                    LogFile.w(TAG, "触发抖音评论风控熔断，已取消后续 $dropped 个自动抓评任务")
                }

                // 这个任务负责的部分是否正常做完（抓取器判定：被打断的会留着「待补」标记，
                // 只补回复的一轮额度用完提前收尾也算做完）
                val completed = res.archive != null && res.completed
                completedCount++
                releaseSlot(run)
                notifyStateChanged()
                notifyCompleted(
                    CompletionEvent(
                        workToken = task.workToken,
                        archive = res.archive,
                        downloadedImages = res.downloadedImages,
                        error = res.error,
                        isAuto = task.isAuto,
                        riskTripped = res.riskTripped,
                        isBackfill = task.isBackfill,
                        networkError = res.networkError,
                        completed = completed
                    )
                )
            }
        }
    }

    /**
     * 后台补齐任务开始前等待条件满足：App 在前台（或补齐评论的前台服务在跑）、不在熔断冷却、不在网络异常暂停期、
     * （开了「仅 WiFi 下载」时）连着 WiFi。等待期间把原因写到 [backfillHoldReason] 供界面显示。
     *
     * @return true = 条件已满足，可以开始；false = 等待期间补齐被暂停 / 关闭，这个任务作废
     */
    private suspend fun awaitBackfillReady(task: Task): Boolean {
        while (true) {
            val cooldown = circuitBreaker.remainingCooldownMs()
            val suspended = backfillSuspendUntilElapsed - SystemClock.elapsedRealtime()
            // App 在前台，或者补齐评论的前台服务（常驻通知）在跑：都算可以继续
            val foreground = App.isForeground() || CommentBackfillService.isRunning
            val wifiOk = !prefs.isWifiOnly() || isConnectedWifi()
            val cancelled = synchronized(lock) { task.backfillGen != backfillCancelGeneration }
            val ready = cooldown <= 0L && suspended <= 0L && foreground && wifiOk
            if (ready || cancelled) {
                backfillHoldReason = ""
                return !cancelled
            }
            backfillHoldReason = when {
                cooldown > 0L ->
                    "补齐评论：触发了风控保护，约 ${((cooldown + 59_999L) / 60_000L)} 分钟后自动继续"
                suspended >= 60_000L ->
                    "补齐评论：网络不可用，约 ${((suspended + 59_999L) / 60_000L)} 分钟后自动重试"
                suspended > 0L ->
                    "补齐评论：网络不可用，约 ${((suspended + 999L) / 1_000L).coerceAtLeast(1L)} 秒后自动重试"
                !wifiOk -> "补齐评论：等连上 WiFi 后继续（已开启「仅 WiFi 下载」）"
                else -> "补齐评论：等 App 回到前台后继续"
            }
            notifyStateChanged()
            // 等条件变化（用户插队、暂停会发信号），最多 30 秒复查一次（回到前台靠这里发现）
            withTimeoutOrNull(30_000L) { wakeSignal.first() }
        }
    }

    private fun isConnectedWifi(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Exception) {
            true // 判断不了就不拦
        }
    }

    private fun notifyStateChanged() {
        mainHandler.post { stateListeners.forEach { it() } }
    }

    private fun notifyCompleted(event: CompletionEvent) {
        mainHandler.post { completionListeners.forEach { it(event) } }
    }
}
