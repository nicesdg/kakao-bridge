package com.injeolmi.kakaobridge
import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Clean-room: NotificationListenerService only. No AccessibilityService.
 * Whitelist: com.kakao.talk only.
 * Each notification gets a unique messageId; its RemoteInput action is
 * stored under that id only. Replies must present that messageId.
 */
class KakaoNotificationListener : NotificationListenerService() {
    companion object { const val KAKAO = "com.kakao.talk" }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (BridgeState.killSwitch.get() || AuthGuard.isLocked()) return
        if (sbn.packageName != KAKAO) return
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return
        val room = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: title
        val action = sbn.notification.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true }
        // Channel/bank ad notifications have no RemoteInput reply action.
        // Default: drop them so only personal/group chats are relayed.
        // The in-app toggle can turn this off to receive everything again.
        val replyableOnly = getSharedPreferences("bridge", MODE_PRIVATE)
            .getBoolean("replyableOnly", true)
        if (replyableOnly && action == null) return
        val item = BridgeState.enqueue(room = room, sender = title, text = text, replyable = action != null)
        if (action != null) {
            val capturedAction = action
            BridgeState.registerReplyTarget(ReplyTarget(
                messageId = item.id,
                room = room,
                notificationKey = sbn.key,
                expiresAtMs = System.currentTimeMillis() + BridgeState.REPLY_TTL_MS
            ) { replyText ->
                try {
                    val remoteInput = capturedAction.remoteInputs.first()
                    val intent = Intent()
                    val bundle = Bundle().apply { putCharSequence(remoteInput.resultKey, replyText) }
                    RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, bundle)
                    capturedAction.actionIntent.send(this, 0, intent)
                    true
                } catch (e: Exception) { false }
            })
        }
    }
    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == KAKAO) BridgeState.noteNotificationRemoved(sbn.key)
    }
}
