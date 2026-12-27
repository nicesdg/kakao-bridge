package com.injeolmi.kakaobridge

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.accessibilityservice.GestureDescription
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Direct-control layer (opt-in: user must enable in Android Settings).
 *
 * Security model:
 * - Package whitelist enforced twice: in accessibility_service_config.xml
 *   (Android never delivers other apps' events) and again in code here.
 * - Screen content is read ONLY when an authenticated API request asks for
 *   it; nothing is cached, logged, or written to disk. Events only record
 *   the foreground package name.
 * - All API entry points sit behind the same Tailnet binding + Bearer
 *   token + 3-failure lock as the rest of BridgeServer.
 * - Kakao send verifies the exact room name is on screen before typing,
 *   and aborts otherwise (wrong-room protection).
 */
class BridgeAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { if (instance === this) instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg in AccessibilityControl.WHITELIST) AccessibilityControl.foregroundPackage = pkg
    }

    override fun onInterrupt() { /* no ongoing feedback to interrupt */ }

    companion object { @Volatile var instance: BridgeAccessibilityService? = null }
}

object AccessibilityControl {
    /** KakaoTalk, Daangn, Volvo Cars, JaDE HR. Keep in sync with the XML config. */
    val WHITELIST = setOf("com.kakao.talk", "com.towneers.www", "se.volvo.vcc", "com.ehcg.app", "com.skt.tmap.ku", "kr.co.quicket")
    const val KAKAO = "com.kakao.talk"
    const val JADE_HR = "com.ehcg.app"

    @Volatile var foregroundPackage: String? = null

    fun isEnabled(): Boolean = BridgeAccessibilityService.instance != null

    sealed class Result {
        data class Ok(val detail: String = "") : Result()
        data class Err(val code: String, val http: Int = 409) : Result()
    }

    private fun service(): BridgeAccessibilityService? =
        if (BridgeState.killSwitch.get()) null else BridgeAccessibilityService.instance

    private fun root(): AccessibilityNodeInfo? = service()?.rootInActiveWindow

    /** Launch a whitelisted app. Non-whitelisted packages are refused. */
    fun launch(pkg: String): Result {
        if (pkg !in WHITELIST) return Result.Err("package_not_whitelisted", 403)
        val svc = service() ?: return Result.Err("accessibility_not_enabled", 503)
        val intent = svc.packageManager.getLaunchIntentForPackage(pkg)
            ?: return Result.Err("app_not_installed", 404)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        svc.startActivity(intent)
        return if (waitForPackage(pkg, 8000)) Result.Ok(pkg) else Result.Err("launch_timeout")
    }

    private fun waitForPackage(pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (root()?.packageName?.toString() == pkg) return true
            Thread.sleep(250)
        }
        return root()?.packageName?.toString() == pkg
    }

    /**
     * Snapshot visible text/content-descriptions of the foreground
     * whitelisted app. Read on demand only; caller returns it in the HTTP
     * response and it is not stored anywhere.
     */
    /** Detailed node snapshot for generic apps (e.g. JaDE HR WebView):
     *  text/desc, class, bounds, clickable/editable/scrollable flags. */
    data class NodeInfo(val text: String, val desc: String, val cls: String,
                        val bounds: String, val clickable: Boolean,
                        val editable: Boolean, val scrollable: Boolean)
    fun screenNodes(expectedPackage: String?): Pair<Result, List<NodeInfo>> {
        val r = root() ?: return Result.Err("no_active_window", 503) to emptyList()
        val pkg = r.packageName?.toString()
        if (pkg == null || pkg !in WHITELIST) return Result.Err("foreground_not_whitelisted") to emptyList()
        if (!expectedPackage.isNullOrEmpty() && expectedPackage != pkg)
            return Result.Err("foreground_mismatch:$pkg") to emptyList()
        val out = mutableListOf<NodeInfo>()
        collectNodes(r, out)
        return Result.Ok(pkg) to out.take(400)
    }
    private fun collectNodes(node: AccessibilityNodeInfo, out: MutableList<NodeInfo>) {
        if (out.size >= 600) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() || desc.isNotEmpty() || node.isEditable || node.isScrollable) {
            val b = Rect(); node.getBoundsInScreen(b)
            out.add(NodeInfo(text.take(500), desc.take(500),
                node.className?.toString().orEmpty(),
                "${b.left},${b.top},${b.right},${b.bottom}",
                node.isClickable, node.isEditable, node.isScrollable))
        }
        for (i in 0 until node.childCount) node.getChild(i)?.let { collectNodes(it, out) }
    }

    fun screenTexts(expectedPackage: String?): Pair<Result, List<String>> {
        val r = root() ?: return Result.Err("no_active_window", 503) to emptyList()
        val pkg = r.packageName?.toString()
        if (pkg == null || pkg !in WHITELIST) return Result.Err("foreground_not_whitelisted") to emptyList()
        if (!expectedPackage.isNullOrEmpty() && expectedPackage != pkg)
            return Result.Err("foreground_mismatch:$pkg") to emptyList()
        val out = mutableListOf<String>()
        collectTexts(r, out)
        return Result.Ok(pkg) to out.distinct().take(300)
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>) {
        if (out.size >= 500) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it.take(500)) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it.take(500)) }
        for (i in 0 until node.childCount) node.getChild(i)?.let { collectTexts(it, out) }
    }

    private fun findByExactText(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        // findAccessibilityNodeInfosByText is substring-based; verify exact.
        val candidates = root.findAccessibilityNodeInfosByText(text) ?: emptyList()
        return candidates.firstOrNull {
            it.text?.toString()?.trim() == text || it.contentDescription?.toString()?.trim() == text
        }
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
        }
        return false
    }

    /** Click an exact-text element in a whitelisted foreground app. */
    fun clickText(pkg: String, text: String): Result {
        if (pkg !in WHITELIST) return Result.Err("package_not_whitelisted", 403)
        val r = root() ?: return Result.Err("no_active_window", 503)
        if (r.packageName?.toString() != pkg) return Result.Err("foreground_mismatch")
        val node = findByExactText(r, text) ?: return Result.Err("text_not_found", 404)
        return if (clickNode(node)) Result.Ok(text) else Result.Err("click_failed")
    }


    private fun checkForeground(pkg: String): Pair<Result?, AccessibilityNodeInfo?> {
        if (pkg !in WHITELIST) return Result.Err("package_not_whitelisted", 403) to null
        val r = root() ?: return Result.Err("no_active_window", 503) to null
        if (r.packageName?.toString() != pkg) return Result.Err("foreground_mismatch") to null
        return null to r
    }

    /** Click first element whose text/desc contains [text] (for WebView UIs). */
    fun clickContains(pkg: String, text: String): Result {
        val (err, r) = checkForeground(pkg); if (err != null) return err
        val candidates = r!!.findAccessibilityNodeInfosByText(text) ?: emptyList()
        val node = candidates.firstOrNull {
            it.text?.toString()?.contains(text) == true ||
            it.contentDescription?.toString()?.contains(text) == true
        } ?: return Result.Err("text_not_found", 404)
        return if (clickNode(node)) Result.Ok(text) else Result.Err("click_failed")
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findScrollable(it)?.let { f -> return f } }
        }
        return null
    }

    /** Scroll down/up. Tries ACTION_SCROLL on a scrollable node first,
     *  falls back to a swipe gesture (needed for WebView screens). */
    fun scroll(pkg: String, direction: String): Result {
        val (err, r) = checkForeground(pkg); if (err != null) return err
        val down = direction.lowercase() in listOf("down", "forward", "next")
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                     else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val scrollable = findScrollable(r!!)
        if (scrollable != null && scrollable.performAction(action)) return Result.Ok(direction)
        // Gesture fallback: swipe up to reveal content below (down), vice versa.
        val b = Rect(); r.getBoundsInScreen(b)
        val cx = (b.left + b.right) / 2f
        val y1 = if (down) b.top + b.height() * 0.75f else b.top + b.height() * 0.25f
        val y2 = if (down) b.top + b.height() * 0.25f else b.top + b.height() * 0.75f
        return if (gesture(Path().apply { moveTo(cx, y1); lineTo(cx, y2) }, 350))
            Result.Ok("$direction:gesture") else Result.Err("scroll_failed")
    }

    /** Tap at normalized coordinates (0..1000) of the app window. */
    fun tap(pkg: String, xRatio: Double, yRatio: Double): Result {
        val (err, r) = checkForeground(pkg); if (err != null) return err
        if (xRatio !in 0.0..1000.0 || yRatio !in 0.0..1000.0)
            return Result.Err("coords_out_of_range", 400)
        val b = Rect(); r!!.getBoundsInScreen(b)
        val x = b.left + b.width() * (xRatio / 1000.0).toFloat()
        val y = b.top + b.height() * (yRatio / 1000.0).toFloat()
        return if (gesture(Path().apply { moveTo(x, y) }, 80))
            Result.Ok("$xRatio,$yRatio") else Result.Err("tap_failed")
    }

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val svc = service() ?: return false
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        val dispatched = svc.dispatchGesture(gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(g: GestureDescription?) { latch.countDown() }
            }, null)
        if (!dispatched) return false
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return ok
    }

    private fun collectEditTexts(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isEditable || node.className?.toString()?.contains("EditText") == true) out.add(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { collectEditTexts(it, out) }
    }

    /** Set text into an editable field. Selection order: [hint] match
     *  (hint/text/desc contains), else [index]-th editable, else focused,
     *  else first editable. Appends instead of replacing if [append]. */
    fun inputText(pkg: String, text: String, hint: String?, index: Int, append: Boolean): Result {
        val (err, r) = checkForeground(pkg); if (err != null) return err
        val edits = mutableListOf<AccessibilityNodeInfo>(); collectEditTexts(r!!, edits)
        if (edits.isEmpty()) return Result.Err("input_not_found", 404)
        val target = when {
            !hint.isNullOrEmpty() -> edits.firstOrNull {
                listOf(it.hintText, it.text, it.contentDescription)
                    .any { v -> v?.toString()?.contains(hint) == true }
            } ?: return Result.Err("input_hint_not_found", 404)
            index in edits.indices -> edits[index]
            else -> edits.firstOrNull { it.isFocused } ?: edits.first()
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val newText = if (append) (target.text?.toString().orEmpty() + text) else text
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        return if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            Result.Ok("input") else Result.Err("set_text_failed")
    }

    fun back(): Result {
        val svc = service() ?: return Result.Err("accessibility_not_enabled", 503)
        val pkg = root()?.packageName?.toString()
        if (pkg == null || pkg !in WHITELIST) return Result.Err("foreground_not_whitelisted")
        return if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) Result.Ok() else Result.Err("back_failed")
    }

    /**
     * Open a Kakao chat room by exact name from the chat list.
     * If the room is not visible, fails instead of guessing/scrolling
     * blindly — caller can ask the user to pin/open it once.
     */
    fun kakaoOpenRoom(room: String): Result {
        val launched = launch(KAKAO)
        if (launched is Result.Err && launched.code != "launch_timeout") return launched
        // Already inside this room? Title text present + input field present.
        if (isInRoom(room)) return Result.Ok(room)
        val deadline = System.currentTimeMillis() + 6000
        while (System.currentTimeMillis() < deadline) {
            val r = root()
            if (r != null && r.packageName?.toString() == KAKAO) {
                val node = findByExactText(r, room)
                if (node != null && clickNode(node)) {
                    Thread.sleep(800)
                    return if (isInRoom(room)) Result.Ok(room) else Result.Err("room_verify_failed")
                }
            }
            Thread.sleep(400)
        }
        return Result.Err("room_not_visible", 404)
    }

    private fun findEditText(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable || node.className?.toString()?.contains("EditText") == true) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findEditText(it)?.let { found -> return found } }
        }
        return null
    }

    private fun isInRoom(room: String): Boolean {
        val r = root() ?: return false
        if (r.packageName?.toString() != KAKAO) return false
        if (findEditText(r) == null) return false
        val texts = mutableListOf<String>(); collectTexts(r, texts)
        return texts.any { it.trim() == room }
    }

    /**
     * Proactive Kakao send via UI automation: open exact room, verify the
     * room name is on screen, set input text, tap send. Any verification
     * failure aborts before typing — never sends to a guessed room.
     */
    fun kakaoSend(room: String, text: String): Result {
        val opened = kakaoOpenRoom(room)
        if (opened is Result.Err) return opened
        if (!isInRoom(room)) return Result.Err("room_verify_failed")
        val r = root() ?: return Result.Err("no_active_window", 503)
        val edit = findEditText(r) ?: return Result.Err("input_not_found", 404)
        edit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            return Result.Err("set_text_failed")
        Thread.sleep(400)
        // Re-verify room + find the send button (label varies by locale).
        if (!isInRoom(room)) return Result.Err("room_verify_failed_after_typing")
        val r2 = root() ?: return Result.Err("no_active_window", 503)
        for (label in listOf("전송", "보내기", "Send")) {
            val btn = findByExactText(r2, label)
            if (btn != null && clickNode(btn)) return Result.Ok(room)
        }
        return Result.Err("send_button_not_found", 404)
    }
}
