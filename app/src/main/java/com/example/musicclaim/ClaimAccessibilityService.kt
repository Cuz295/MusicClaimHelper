package com.example.musicclaim

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ClaimAccessibilityService : AccessibilityService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runJob: Job? = null
    private var ocrHelper: OcrHelper? = null

    @Volatile
    private var lastPackageName: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ClaimStatus.setServiceConnected(true)
        ClaimStatus.log("无障碍服务已连接")
        createNotificationChannel()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.toString()?.takeIf { it.isNotEmpty() }?.let {
            lastPackageName = it
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        stopClaim()
        instance = null
        ClaimStatus.setServiceConnected(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        runJob?.cancel()
        serviceScope.cancel()
        ocrHelper?.close()
        ocrHelper = null
        if (instance === this) instance = null
        ClaimStatus.setServiceConnected(false)
        super.onDestroy()
    }

    fun startClaim() {
        if (runJob?.isActive == true) {
            ClaimStatus.log("任务已在运行，请勿重复启动")
            return
        }
        runJob = serviceScope.launch {
            try {
                runClaimInternal()
            } catch (cancelled: CancellationException) {
                ClaimStatus.update("任务已停止", false)
            } catch (error: Exception) {
                val message = error.message ?: error.javaClass.simpleName
                ClaimStatus.update("已暂停：$message", false)
                notifyUser("任务需要人工处理", message)
            } finally {
                runJob = null
            }
        }
    }

    fun stopClaim() {
        if (runJob?.isActive == true) {
            ClaimStatus.update("正在停止任务…", false)
            runJob?.cancel()
        }
    }

    private suspend fun runClaimInternal() {
        ClaimStatus.update("正在返回你预先打开的小米音乐任务页", true)
        // 仅把现有小米音乐任务带回前台，不执行任何入口导航或弹窗操作。
        launchMusic()
        delay(2_000)
        processTasks()
    }

    private suspend fun processTasks() {
        var page = waitForTaskPage(20_000)
            ?: error("没有识别到任务页。请先在小米音乐中手动打开“看视频兑豪华绿钻”页面，再切换到助手启动")
        var progress = TaskProgressParser.parse(page.fullText) ?: 0
        var unchangedCount = 0
        var clickRetryUsed = false
        var swipeCount = 0
        var round = 0
        var dwellExtraMs = 0L
        ClaimStatus.update("已读取任务进度：$progress/5", true)

        while (progress < REQUIRED_TASKS) {
            currentCoroutineContext().ensureActive()
            if (++round > 14) error("任务轮次过多，已停止以防重复操作")

            val browseButton = page.find("去浏览")
            val initialClaimButton = if (progress == 0 && browseButton == null) {
                page.find("点击领取")
            } else {
                null
            }
            if (browseButton == null && initialClaimButton == null) {
                if (swipeCount < 3) {
                    swipeCount++
                    ClaimStatus.log("当前屏幕没有任务按钮，向上滑动查找任务")
                    swipeUp(page)
                    delay(1_300)
                    page = captureOcrSafe() ?: error("滑动后无法识别任务页")
                    continue
                }
                error("找不到可执行的“去浏览”任务")
            }

            val isInitialClaim = browseButton == null
            val actionButton = browseButton ?: initialClaimButton!!
            ClaimStatus.update(
                if (isInitialClaim) "开始首个“点击领取”浏览任务" else "开始第 ${progress + 1} 个浏览任务",
                true
            )
            if (!clickOcrLine(actionButton)) {
                error("系统取消了任务按钮点击，请重新启动后再试")
            }

            val destination = waitForAdDestination()
            if (destination == null) {
                val checkPage = captureOcrSafe()
                val newProgress = checkPage?.let { TaskProgressParser.parse(it.fullText) }
                val isRealTaskPage = checkPage != null && activePackage() == MUSIC_PACKAGE && isTaskPage(checkPage)
                if (isRealTaskPage && newProgress != null && newProgress > progress) {
                    progress = newProgress
                    page = checkPage
                    unchangedCount = 0
                    clickRetryUsed = false
                    swipeCount = 0
                    continue
                }
                // 部分版本首次“点击领取”只展开任务列表，不进入广告。
                if (isInitialClaim && isRealTaskPage && checkPage.has("去浏览")) {
                    page = checkPage
                    ClaimStatus.log("首次按钮已展开任务列表，继续查找“去浏览”")
                    continue
                }
                if (isRealTaskPage && !clickRetryUsed) {
                    clickRetryUsed = true
                    unchangedCount = 1
                    page = checkPage
                    ClaimStatus.log("页面未进入广告，重新点击当前任务一次")
                    delay(800)
                    continue
                }
                if (isRealTaskPage) {
                    error("连续两次点击都未进入广告，已停止；请检查网络或手动打开一次广告")
                }
                error("任务按钮点击后页面没有变化，已停止以防重复操作")
            }

            clickRetryUsed = false
            // 任务只要求从跳转起满 5 秒，返回途中（含最近任务）时间也计入，因此停留秒数可配置。
            val dwellMs = (configuredDwellMs(destination) + dwellExtraMs).coerceAtMost(15_000)
            val typeLabel = if (destination == AdDestination.EXTERNAL_APP) "第三方" else "音乐内"
            ClaimStatus.log("广告目标已显示，保持页面 ${formatSeconds(dwellMs)}（${dwellModeLabel()}·$typeLabel）")
            delay(dwellMs)

            ClaimStatus.log("正在通过系统导航返回任务页")
            returnTowardTaskPage(destination)
            // 微信小程序等广告可能在停留期间才跳转，广告来源会被误判成内部页；
            // 因此返回、最近任务、唤起回退不再区分来源，逐级尝试并逐步核验。
            page = navigateBackToTaskPage()
                ?: error("系统返回、最近任务和最后唤起均未回到任务页；请手动返回后重新启动，已完成的进度不会丢失；${describeForeground()}")

            val newProgress = TaskProgressParser.parse(page.fullText)
            if (newProgress == null) {
                error("返回了任务页，但 OCR 没有读到 n/5 进度")
            }

            if (newProgress > progress) {
                ClaimStatus.update("任务进度已确认：$newProgress/5", true)
                progress = newProgress
                unchangedCount = 0
                clickRetryUsed = false
                swipeCount = 0
            } else {
                unchangedCount++
                ClaimStatus.log("返回后进度仍为 $progress/5（第 $unchangedCount 次）")
                if (isAdaptiveDwell() && dwellExtraMs < 10_000) {
                    dwellExtraMs += 2_500
                    ClaimStatus.log("自适应停留已升级：后续广告多停留 2.5 秒")
                }
                if (unchangedCount >= 2) {
                    error("同一任务完成后进度没有增加，请手动检查该广告任务")
                }
                delay(1_500)
            }
        }

        completeClaim(page)
    }

    private suspend fun completeClaim(taskPage: OcrPage) {
        ClaimStatus.update("已完成 5/5，正在自动领取会员", true)

        if (taskPage.has("恭喜获得1天豪华绿钻")) {
            if (!clickClaimButton(taskPage)) {
                error("领取弹窗中找不到“立即领取”；识别：${dumpOcrLines(taskPage)}")
            }
            delay(1_800)
        } else {
            var clicked = clickClaimButton(taskPage)
            if (!clicked) {
                ClaimStatus.log("未识别到领取按钮，识别内容：${dumpOcrLines(taskPage)}")
                // 完成后可能停留在页面中下部，回到顶部再找领取按钮。
                ClaimStatus.log("当前屏幕未看到领取按钮，回到页面顶部重新查找")
                swipeToTop()
                delay(1_200)
                val topPage = captureOcrSafe()
                if (topPage != null) {
                    clicked = clickClaimButton(topPage)
                    // OCR 与控件树都读不到按钮文字时，按完成态版面的固定按钮位置兜底点击。
                    if (!clicked && isCompletedClaimPage(topPage)) {
                        ClaimStatus.log("按钮文字不可读，按完成态版面坐标兜底点击")
                        clicked = clickNormalized(0.50f, 0.462f, topPage.width, topPage.height)
                    }
                }
            }
            if (!clicked) {
                error("已到 5/5，但找不到“立即领取”；识别：${dumpOcrLines(captureOcrSafe() ?: taskPage)}")
            }
            delay(1_800)

            val confirmationPage = captureOcrSafe()
            if (confirmationPage?.has("恭喜获得1天豪华绿钻") == true) {
                if (!clickClaimButton(confirmationPage)) {
                    error("领取确认弹窗中找不到“立即领取”；识别：${dumpOcrLines(confirmationPage)}")
                }
                delay(1_800)
            }
        }

        val verificationPage = captureOcrSafe()
        val verified = verificationPage?.let {
            it.has("已领取") || it.has("领取成功") || it.has("今日已领取")
        } == true
        val message = if (verified) "会员领取状态已确认" else "已执行自动领取，请在“记录”中核对是否到账"
        ClaimStatus.update(message, false)
        notifyUser("绿钻领取流程已完成", message)
    }

    private suspend fun clickClaimButton(page: OcrPage): Boolean {
        val line = findClaimButtonLine(page)
        if (line != null && clickOcrLine(line)) return true
        // OCR 读不到按钮文字时，再试系统控件树里的真实文本。
        return clickNativeText("立即领取") || clickNativeText("点击领取")
    }

    private fun findClaimButtonLine(page: OcrPage): OcrLine? {
        page.find("立即领取")?.let { return it }
        page.find("点击领取")?.let { return it }
        // 白字橙底按钮可能被 OCR 读成错字或拆成“领取”，放宽为含“领取”的短文本。
        return page.lines.firstOrNull {
            val text = it.normalized
            text.length <= 6 && text.contains("领取") && !text.contains("已") &&
                !text.contains("福利") && !text.contains("记录")
        }
    }

    private fun isCompletedClaimPage(page: OcrPage): Boolean {
        return TaskProgressParser.parse(page.fullText) == REQUIRED_TASKS &&
            (page.has("已完成") || page.has("恭喜获得1天豪华绿钻") || page.has("豪华绿钻"))
    }

    private fun dumpOcrLines(page: OcrPage): String {
        return page.lines.joinToString(" | ") { it.text }.take(300)
    }

    private suspend fun waitForAdDestination(): AdDestination? {
        var internalStableFrames = 0
        var externalStableFrames = 0
        var unchangedTaskFrames = 0

        repeat(36) {
            currentCoroutineContext().ensureActive()

            if (clickNativeText("本次允许")) {
                ClaimStatus.log("已点击系统弹窗“本次允许”")
                internalStableFrames = 0
                externalStableFrames = 0
                unchangedTaskFrames = 0
                delay(1_200)
                return@repeat
            }

            when (activePackage()) {
                MUSIC_PACKAGE, SECURITY_PACKAGE, packageName,
                "com.android.systemui", "com.miui.home", "", "android" -> {
                    externalStableFrames = 0
                }
                else -> {
                    externalStableFrames++
                    if (externalStableFrames >= 2) return AdDestination.EXTERNAL_APP
                }
            }

            if (activePackage() == MUSIC_PACKAGE) {
                val current = captureOcrSafe()
                if (current != null && isTaskPage(current)) {
                    internalStableFrames = 0
                    unchangedTaskFrames++
                    // 页面一直没有变化时尽快报告点击无效，由上层有限重试。
                    if (unchangedTaskFrames >= 6) return null
                } else if (current != null && current.lines.isNotEmpty()) {
                    unchangedTaskFrames = 0
                    internalStableFrames++
                    if (internalStableFrames >= 2) return AdDestination.INTERNAL_PAGE
                } else {
                    internalStableFrames = 0
                    unchangedTaskFrames = 0
                }
            } else {
                unchangedTaskFrames = 0
            }
            delay(550)
        }
        return null
    }

    private suspend fun returnTowardTaskPage(destination: AdDestination) {
        if (destination == AdDestination.INTERNAL_PAGE) {
            // 内置广告页优先点关闭，其次系统返回。
            if (!clickNativeClose()) performGlobalAction(GLOBAL_ACTION_BACK)
            delay(1_200)
        }
        // 跳转第三方的返回策略（次数可配）统一由 navigateBackToTaskPage 执行。
    }

    private suspend fun navigateBackToTaskPage(): OcrPage? {
        var inMusicBackCount = 0
        val backAttempts = configuredBackAttempts()
        var backUsed = 0
        var recentsUsed = 0
        var extraBackUsed = 0
        var launchUsed = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (clickNativeText("本次允许")) {
                ClaimStatus.log("已点击系统弹窗“本次允许”")
                delay(1_000)
                continue
            }
            if (activePackage() == MUSIC_PACKAGE) {
                val page = captureOcrSafe()
                if (page != null && isTaskPage(page)) return page
                // 已回到音乐但还不是任务页：多为广告链中间页，优先关闭，其次返回上一级。
                if (inMusicBackCount < 3) {
                    inMusicBackCount++
                    val sample = page?.fullText?.replace('\n', ' ')?.take(40) ?: "（截图为空）"
                    ClaimStatus.log("回到音乐但未识别到任务页（$sample），继续关闭/返回")
                    if (!clickNativeClose()) performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(1_300)
                    continue
                }
            }
            // 第三方页面：按设置次数试返回（返回常常无效且白耗时间，可设 0 直接跳过），
            // 随后用最近任务切回；最近任务未成时再补一次返回，最后唤起已有音乐任务。
            when {
                backUsed < backAttempts -> {
                    backUsed++
                    ClaimStatus.log("第三方页面系统返回（第 $backUsed/$backAttempts 次）")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(1_300)
                }
                recentsUsed < 2 -> {
                    recentsUsed++
                    ClaimStatus.log("通过最近任务切回任务页（第 $recentsUsed 轮）")
                    selectMusicFromRecents()
                    delay(600)
                }
                extraBackUsed < 1 -> {
                    extraBackUsed++
                    ClaimStatus.log("最近任务未成，补一次系统返回")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(1_300)
                }
                launchUsed < 2 -> {
                    launchUsed++
                    ClaimStatus.log("最后尝试唤起已有音乐任务（第 $launchUsed 次）")
                    launchMusic()
                    delay(1_800)
                }
                else -> {
                    ClaimStatus.log("所有返回方式都已尝试；${describeForeground()}")
                    return null
                }
            }
        }
    }

    private suspend fun describeForeground(): String {
        val pkg = activePackage().ifEmpty { "未知" }
        val sample = captureOcrSafe()
            ?.fullText?.replace('\n', ' ')?.take(60) ?: "（截图识别为空）"
        return "前台：$pkg，识别：$sample"
    }

    private fun configuredDwellMs(destination: AdDestination): Long {
        val prefs = getSharedPreferences(ClaimPrefs.NAME, MODE_PRIVATE)
        val seconds = if (destination == AdDestination.EXTERNAL_APP) {
            prefs.getFloat(ClaimPrefs.KEY_SECONDS_EXTERNAL, 2.0f)
        } else {
            prefs.getFloat(ClaimPrefs.KEY_SECONDS_INTERNAL, 2.0f)
        }
        return (seconds * 1000).toLong().coerceIn(500L, 15_000L)
    }

    private fun configuredBackAttempts(): Int {
        return getSharedPreferences(ClaimPrefs.NAME, MODE_PRIVATE)
            .getInt(ClaimPrefs.KEY_BACK_ATTEMPTS, 1)
            .coerceIn(0, 3)
    }

    private fun isAdaptiveDwell(): Boolean {
        return getSharedPreferences(ClaimPrefs.NAME, MODE_PRIVATE)
            .getString(ClaimPrefs.KEY_MODE, ClaimPrefs.MODE_ADAPTIVE) == ClaimPrefs.MODE_ADAPTIVE
    }

    private fun dwellModeLabel(): String = if (isAdaptiveDwell()) "自适应" else "固定"

    private fun formatSeconds(ms: Long): String = "%.1f 秒".format(ms / 1000.0)

    private suspend fun selectMusicFromRecents() {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            if (rootInActiveWindow?.packageName?.toString() == MUSIC_PACKAGE) return
            if (!performGlobalAction(GLOBAL_ACTION_RECENTS)) {
                ClaimStatus.log("系统拒绝了最近任务操作")
                return
            }
            delay(1_700)
            // 记录最近任务自身的前台包名，点击或滑动前确认仍在最近任务里，
            // 避免误点到其它应用后继续按截图文字乱点。
            val recentsPackage = activePackage()

            // 优先使用系统控件；点击后必须验证前台应用，不能把 performAction=true 当成成功。
            if (attempt == 0 && (
                    clickNativeText("音乐", exactOnly = true) ||
                        clickNativeText("小米音乐", exactOnly = true)
                    )
            ) {
                if (waitForMusicForeground(2_500)) return
                ClaimStatus.log("音乐原生标签点击后未进入前台，改用截图识别")
            }

            // 微信小程序广告会在最近任务里占用两个卡片，音乐卡片可能被挤出首屏；
            // 每看完一屏就横向翻页：先向左 2 屏，再向右 3 屏，覆盖两侧卡片。
            for (direction in RECENTS_SWEEP) {
                currentCoroutineContext().ensureActive()
                if (activePackage() != recentsPackage) {
                    ClaimStatus.log("已离开最近任务界面，停止翻页")
                    break
                }
                val recentsPage = captureOcrSafe()
                if (recentsPage == null) {
                    ClaimStatus.log("最近任务页面截图识别失败")
                } else if (clickMusicCardIn(recentsPackage, recentsPage)) {
                    return
                }
                if (!swipeRecents(direction)) break
                delay(1_200)
            }
            ClaimStatus.log("第 ${attempt + 1} 轮最近任务翻页后仍未进入音乐")
        }
    }

    private suspend fun clickMusicCardIn(recentsPackage: String, page: OcrPage): Boolean {
        val candidates = buildList {
            findRecentMusicLabel(page)?.let { add(it) }
            findRecentTaskTitle(page)?.let { add(it) }
        }.distinctBy { it.bounds }
        if (candidates.isEmpty()) {
            val visibleText = page.fullText.replace('\n', ' ').take(120)
            ClaimStatus.log("当前最近任务屏未找到音乐卡片；识别内容：$visibleText")
            return false
        }
        for (card in candidates) {
            if (activePackage() != recentsPackage) return false
            ClaimStatus.log("最近任务中点击候选：${card.normalized.take(24)}")
            if (clickOcrLine(card) && waitForMusicForeground(2_500)) return true

            // 小标签可能被识别缺字或偏离可点击区域，重新截图后改点缩略图/卡片中部。
            val retryPage = captureOcrSafe() ?: return false
            val retryTitle = findRecentTaskTitle(retryPage)
            val retryLabel = findRecentMusicLabel(retryPage)
            val bodyClickCompleted = when {
                retryTitle != null && retryTitle.bounds != card.bounds -> clickOcrLine(retryTitle)
                retryLabel != null && retryLabel.bounds != card.bounds ->
                    clickRecentCardBody(retryLabel, retryPage)
                else -> clickRecentCardBody(card, retryPage)
            }
            if (bodyClickCompleted) {
                ClaimStatus.log("标签点击未生效，已改点音乐卡片区域")
                if (waitForMusicForeground(2_500)) return true
            }
        }
        return false
    }

    private fun findRecentTaskTitle(page: OcrPage): OcrLine? {
        return page.lines.filter {
            // 兼容缩略图标题缺前缀（如“兑豪华绿钻权益”）或多字（“看视频兑换豪华绿钻”）。
            it.normalized.contains("兑豪华绿钻") ||
                it.normalized.contains("兑换豪华绿钻")
        }.maxByOrNull { it.bounds.width() * it.bounds.height() }
    }

    private fun findRecentMusicLabel(page: OcrPage): OcrLine? {
        return page.lines.firstOrNull {
            it.normalized == "音乐" || it.normalized == "小米音乐"
        } ?: page.lines.firstOrNull { it.normalized.contains("小米音乐") }
            ?: page.lines.firstOrNull {
                // 兼容实机出现的“6音乐”“[音乐”“0音乐”“音商”等 OCR 缺字/错字结果。
                val text = it.normalized
                text.length in 2..4 && !text.contains("绿钻") &&
                    (text.endsWith("乐") || text.startsWith("音"))
            }
    }

    private suspend fun clickRecentCardBody(label: OcrLine, page: OcrPage): Boolean {
        val x = label.bounds.exactCenterX().coerceIn(page.width * 0.08f, page.width * 0.92f)
        val spaceAbove = label.bounds.top.toFloat()
        val spaceBelow = (page.height - label.bounds.bottom).toFloat()
        val offset = page.height * 0.20f
        val rawY = if (spaceBelow >= spaceAbove) {
            label.bounds.bottom + minOf(offset, spaceBelow * 0.45f)
        } else {
            label.bounds.top - minOf(offset, spaceAbove * 0.45f)
        }
        val y = rawY.coerceIn(page.height * 0.08f, page.height * 0.92f)
        return clickAt(x, y)
    }

    private suspend fun waitForTaskPage(timeoutMs: Long): OcrPage? {
        val started = System.currentTimeMillis()
        var poll = 0
        while (System.currentTimeMillis() - started < timeoutMs) {
            currentCoroutineContext().ensureActive()
            if (clickNativeText("本次允许")) delay(800)
            // 最近任务中的缩略图也包含任务页文字，必须同时确认真实前台包名。
            val page = if (activePackage() == MUSIC_PACKAGE) captureOcrSafe() else null
            if (page != null && isTaskPage(page)) return page
            if (++poll % 5 == 0) {
                val sample = page?.fullText?.replace('\n', ' ')?.take(40)
                    ?: "（不在音乐或截图为空）"
                ClaimStatus.log("仍在等待任务页；前台：${activePackage().ifEmpty { "未知" }}，识别：$sample")
            }
            delay(900)
        }
        return null
    }

    private fun isTaskPage(page: OcrPage): Boolean {
        if (page.has("看视频兑豪华绿钻") || page.has("看视频兑换豪华绿钻") ||
            page.has("去浏览") || page.has("恭喜获得1天豪华绿钻")
        ) {
            return true
        }
        // 全部完成后“去浏览/未完成”会消失，只剩进度和领取按钮，同样要认出任务页。
        val progress = TaskProgressParser.parse(page.fullText) ?: return false
        return progress > 0 &&
            (page.has("未完成") || page.has("已完成") || page.has("立即领取"))
    }

    private suspend fun dismissKnownPopup(page: OcrPage): Boolean {
        val kind = when {
            page.has("今日将失去豪华绿钻全部权益") -> PopupKind.MEMBERSHIP_EXPIRY
            page.has("签到领福利") && page.has("立即签到") -> PopupKind.SIGN_IN
            page.has("提现焕新升级") && page.has("立即提现") -> PopupKind.CASH_PROMOTION
            else -> return false
        }

        ClaimStatus.log("关闭已识别弹窗：${kind.logName}")
        if (clickNativeClose(kind.closeX, kind.closeY)) return true
        return clickNormalized(kind.closeX, kind.closeY, page.width, page.height)
    }

    private suspend fun clickEarnTab(): Boolean {
        if (clickVisibleText("赚钱")) return true
        // “福利”必须精确匹配，避免误点首页上方的“领福利”。
        if (clickVisibleText("福利", exactOnly = true)) return true

        // 文字识别偶发失败时，只有确认是底部五栏首页才使用第四栏位置。
        val page = captureOcrSafe() ?: return false
        if (page.has("我的") && (page.has("发现") || page.has("听书"))) {
            ClaimStatus.log("未读到入口文字，按已确认的底部导航点击第四栏")
            return clickNormalized(0.70f, 0.94f, page.width, page.height)
        }
        return false
    }

    private suspend fun clickVisibleText(text: String, exactOnly: Boolean = false): Boolean {
        if (clickNativeText(text, exactOnly)) return true
        val page = captureOcrSafe() ?: return false
        val line = if (exactOnly) {
            val target = TextNormalization.normalize(text)
            page.lines.filter { it.normalized == target }.minByOrNull { it.bounds.top }
        } else {
            page.find(text)
        } ?: return false
        return clickOcrLine(line)
    }

    private fun clickNativeText(text: String, exactOnly: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = flatten(root).filter {
            val nodeText = TextNormalization.normalize(it.text?.toString().orEmpty())
            val description = TextNormalization.normalize(it.contentDescription?.toString().orEmpty())
            if (exactOnly) nodeText == text || description == text
            else nodeText.contains(text) || description.contains(text)
        }
        val exact = nodes.firstOrNull {
            TextNormalization.normalize(it.text?.toString().orEmpty()) == text ||
                TextNormalization.normalize(it.contentDescription?.toString().orEmpty()) == text
        }
        return clickNodeOrParent(exact ?: nodes.firstOrNull())
    }

    private fun clickNativeClose(expectedX: Float? = null, expectedY: Float? = null): Boolean {
        val root = rootInActiveWindow ?: return false
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val candidates = flatten(root).filter { node ->
            val text = node.text?.toString()?.trim().orEmpty()
            val description = node.contentDescription?.toString()?.trim().orEmpty()
            val id = node.viewIdResourceName.orEmpty().lowercase()
            val isClose = text in CLOSE_LABELS || description in CLOSE_LABELS ||
                CLOSE_ID_PARTS.any { id.contains(it) }
            if (!isClose) return@filter false

            if (expectedX != null && expectedY != null) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val nearExpectedPosition =
                    kotlin.math.abs(bounds.exactCenterX() / screenWidth - expectedX) < 0.14f &&
                        kotlin.math.abs(bounds.exactCenterY() / screenHeight - expectedY) < 0.10f
                if (!nearExpectedPosition) return@filter false
            }
            true
        }
        return clickNodeOrParent(candidates.firstOrNull())
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node ?: return false
        repeat(7) {
            if (current.isEnabled && current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent ?: return false
        }
        return false
    }

    private fun flatten(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            result += node
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let(::visit)
            }
        }
        visit(root)
        return result
    }

    private suspend fun captureOcrSafe(): OcrPage? {
        return try {
            val bitmap = captureScreen()
            try {
                ocr().recognize(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun ocr(): OcrHelper = ocrHelper ?: OcrHelper().also { ocrHelper = it }

    private suspend fun captureScreen(): Bitmap = suspendCancellableCoroutine { continuation ->
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                            result.hardwareBuffer,
                            result.colorSpace
                        )
                        val copy = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                        hardwareBitmap?.recycle()
                        result.hardwareBuffer.close()
                        if (copy != null) continuation.resume(copy)
                        else continuation.resumeWithException(IllegalStateException("截图为空"))
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    continuation.resumeWithException(
                        IllegalStateException("系统截图失败，错误码 $errorCode")
                    )
                }
            }
        )
    }

    private suspend fun clickOcrLine(line: OcrLine): Boolean {
        return clickAt(
            line.bounds.exactCenterX(),
            line.bounds.exactCenterY()
        )
    }

    private suspend fun clickNormalized(x: Float, y: Float, width: Int, height: Int): Boolean {
        return clickAt(x * width, y * height)
    }

    private suspend fun clickAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 90)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun swipeUp(page: OcrPage): Boolean {
        val x = page.width * 0.50f
        val path = Path().apply {
            moveTo(x, page.height * 0.78f)
            lineTo(x, page.height * 0.34f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 450)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun swipeToTop(): Boolean {
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val x = width * 0.50f
        val path = Path().apply {
            moveTo(x, height * 0.30f)
            lineTo(x, height * 0.80f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 450)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun swipeRecents(direction: Int): Boolean {
        // MIUI 最近任务是横向卡片流：向左滑翻到更早任务，向右滑反向回退。
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val y = height * 0.5f
        val path = Path().apply {
            if (direction < 0) {
                moveTo(width * 0.82f, y)
                lineTo(width * 0.18f, y)
            } else {
                moveTo(width * 0.18f, y)
                lineTo(width * 0.82f, y)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 420)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGesture(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { continuation ->
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        continuation.resume(false)
                    }
                },
                null
            )
        }

    private suspend fun waitForMusicForeground(timeoutMs: Long): Boolean {
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < timeoutMs) {
            currentCoroutineContext().ensureActive()
            if (rootInActiveWindow?.packageName?.toString() == MUSIC_PACKAGE) return true
            delay(250)
        }
        return rootInActiveWindow?.packageName?.toString() == MUSIC_PACKAGE
    }

    private fun activePackage(): String {
        return rootInActiveWindow?.packageName?.toString()
            ?.takeIf { it.isNotEmpty() }
            ?: lastPackageName
    }

    private fun launchMusic() {
        val intent = packageManager.getLaunchIntentForPackage(MUSIC_PACKAGE)
            ?: error("没有找到小米音乐（$MUSIC_PACKAGE）")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "任务状态",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    private fun notifyUser(title: String, message: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            ClaimStatus.log("系统未允许通知权限，请在应用内查看运行状态")
        }
    }

    private enum class AdDestination {
        EXTERNAL_APP,
        INTERNAL_PAGE
    }

    private enum class PopupKind(
        val logName: String,
        val closeX: Float,
        val closeY: Float
    ) {
        MEMBERSHIP_EXPIRY("会员到期提醒", 0.908f, 0.655f),
        SIGN_IN("签到领金币", 0.908f, 0.407f),
        CASH_PROMOTION("提现升级推广", 0.908f, 0.584f)
    }

    companion object {
        private const val MUSIC_PACKAGE = "com.miui.player"
        private const val SECURITY_PACKAGE = "com.miui.securitycenter"
        private const val REQUIRED_TASKS = 5

        // 最近任务翻页顺序：先向左 2 屏找更早任务，再向右 3 屏覆盖另一侧。
        private val RECENTS_SWEEP = listOf(-1, -1, 1, 1, 1)

        private const val CHANNEL_ID = "claim_status"
        private const val NOTIFICATION_ID = 1001
        private val CLOSE_LABELS = setOf("关闭", "Close", "close", "×", "✕", "X")
        private val CLOSE_ID_PARTS = listOf("close", "dismiss", "iv_del", "btn_del")

        @Volatile
        var instance: ClaimAccessibilityService? = null
            private set
    }
}
