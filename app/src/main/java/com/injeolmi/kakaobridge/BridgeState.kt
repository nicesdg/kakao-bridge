package com.injeolmi.kakaobridge
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class Incoming(val id: Long, val room: String, val sender: String, val text: String, val timeMs: Long, val replyable: Boolean)

/** Reply target bound to exactly one notification (one messageId). No "most recent" fallback. */
class ReplyTarget(val messageId: Long, val room: String, val notificationKey: String, val expiresAtMs: Long, val send: (String) -> Boolean)

object BridgeState {
    val killSwitch = AtomicBoolean(false)
    private val seq = AtomicLong(0)
    val queue = ConcurrentLinkedQueue<Incoming>() // memory only, never disk
    private val replyTargets = ConcurrentHashMap<Long, ReplyTarget>()
    const val REPLY_TTL_MS = 12 * 60 * 60 * 1000L // 12h; PendingIntent may die earlier (Kakao cancel/reboot) -> SendFailed

    fun enqueue(room: String, sender: String, text: String, replyable: Boolean): Incoming {
        pruneExpired()
        val item = Incoming(seq.incrementAndGet(), room, sender, text, System.currentTimeMillis(), replyable)
        queue.add(item)
        while (queue.size > 200) { queue.poll() ?: break } // reply targets governed by TTL, not queue
        return item
    }
    fun registerReplyTarget(t: ReplyTarget) {
        pruneExpired()
        // Keep only the newest target per room: bounds memory, avoids stale-room ambiguity.
        replyTargets.entries.removeIf { it.value.room == t.room && it.key != t.messageId }
        replyTargets[t.messageId] = t
    }
    // Notification dismissal does NOT invalidate: the captured RemoteInput
    // PendingIntent often remains sendable after the shade entry is gone.
    // Targets live until TTL / successful-send failure / kill switch.
    fun noteNotificationRemoved(key: String) { /* keep target */ }

    sealed class ReplyResult { object Sent: ReplyResult(); object UnknownOrExpired: ReplyResult(); object RoomMismatch: ReplyResult(); object SendFailed: ReplyResult() }

    /**
     * Target is bound to exactly one notification/room; wrong room can never
     * be reached. Reusable until TTL so follow-ups work after the shade
     * entry is dismissed; removed only on expiry or a failed send
     * (PendingIntent cancelled by Kakao).
     */
    fun reply(messageId: Long, expectedRoom: String?, text: String): ReplyResult {
        pruneExpired()
        val target = replyTargets[messageId] ?: return ReplyResult.UnknownOrExpired
        if (!expectedRoom.isNullOrEmpty() && expectedRoom != target.room) return ReplyResult.RoomMismatch
        return if (target.send(text)) ReplyResult.Sent
               else { replyTargets.remove(messageId); ReplyResult.SendFailed }
    }

    /** Rooms with a live reply target, latest messageId per exact room name. */
    fun rooms(): List<Pair<String, Long>> {
        pruneExpired()
        return replyTargets.values.groupBy { it.room }
            .map { (room, ts) -> room to ts.maxOf { it.messageId } }
            .sortedBy { it.first }
    }

    /**
     * Proactive send to a room that has notified before: exact room-name
     * match only, uses that room's latest live target. No fallback to any
     * other room; unknown room -> UnknownOrExpired.
     */
    fun sendToRoom(room: String, text: String): Pair<ReplyResult, Long?> {
        pruneExpired()
        val target = replyTargets.values.filter { it.room == room }
            .maxByOrNull { it.messageId } ?: return ReplyResult.UnknownOrExpired to null
        return reply(target.messageId, room, text) to target.messageId
    }
    private fun pruneExpired() { val now = System.currentTimeMillis(); replyTargets.entries.removeIf { now > it.value.expiresAtMs } }
    fun drain(): List<Incoming> { val out = mutableListOf<Incoming>(); while (true) { out.add(queue.poll() ?: break) }; return out }
    fun clearAll() { queue.clear(); replyTargets.clear() }
}

/** 3 auth failures => Kill-Switch-level lock for 30 min. Manual recovery only (Kill Switch off in app). */
object AuthGuard {
    const val MAX_FAILURES = 3
    const val LOCK_MS = 30 * 60 * 1000L
    private val failures = AtomicInteger(0)
    @Volatile private var lockedUntilMs = 0L
    fun isLocked() = System.currentTimeMillis() < lockedUntilMs
    fun lockedRemainingMs() = (lockedUntilMs - System.currentTimeMillis()).coerceAtLeast(0)
    fun recordFailure(): Int {
        val n = failures.incrementAndGet()
        if (n >= MAX_FAILURES) {
            lockedUntilMs = System.currentTimeMillis() + LOCK_MS
            BridgeState.killSwitch.set(true)
            BridgeState.clearAll()
        }
        return n
    }
    fun recordSuccess() { failures.set(0) }
    fun reset() { failures.set(0); lockedUntilMs = 0L }
}
