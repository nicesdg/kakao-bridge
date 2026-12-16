package com.injeolmi.kakaobridge

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Bundle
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
    /** KakaoTalk, Daangn, Volvo Cars. Keep in sync with the XML config. */
    val WHITELIST = setOf("com.kakao.talk", "com.towneers.www", "se.volvo.vcc")
    const val KAKAO = "com.kakao.talk"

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
