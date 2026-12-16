package com.injeolmi.kakaobridge
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class Incoming(val id: Long, val room: String, val sender: String, val text: String, val timeMs: Long, val replyable: Boolean)

/** Reply target bound to exactly one notification (one messageId). No "most recent" fallback. */
class ReplyTarget(val messageId: Long, val room: String, val notificationKey: String, val expiresAtMs: Long, val send: (String) -> Boolean)

object BridgeState {
    val killSwitch = AtomicBoolean(false)
    private val seq = AtomicLong(0)

    // Memory only, never disk. Two views over the same Incoming objects:
    // - legacyQueue: drained by parameterless GET /messages (old behavior).
    // - retained: bounded log read by cursor consumers; a legacy drain or
    //   another consumer's poll never removes entries from it, so each
    //   consumer (e.g. 인절미, 우리) independently sees its own unread set.
    private val lock = Any()
    private val legacyQueue = java.util.ArrayDeque<Incoming>()
    private val retained = java.util.ArrayDeque<Incoming>()
    private var retainedChars = 0L
    /** Highest messageId evicted from [retained] (cap/TTL/clear); drives gap detection. */
    private var droppedUpToId = 0L

    private class ConsumerState(var cursor: Long, var lastSeenMs: Long)
    private val consumers = HashMap<String, ConsumerState>()

    private val replyTargets = ConcurrentHashMap<Long, ReplyTarget>()
    const val REPLY_TTL_MS = 12 * 60 * 60 * 1000L // 12h; PendingIntent may die earlier (Kakao cancel/reboot) -> SendFailed

    // Retention / expiry policy (all in-memory; process restart clears everything).
    const val MAX_LEGACY_QUEUE = 200 // unchanged legacy bound
    const val MAX_RETAINED_MESSAGES = 500
    const val MAX_RETAINED_CHARS = 1_000_000L // room+sender+text chars, approx. memory bound
    const val MESSAGE_TTL_MS = 12 * 60 * 60 * 1000L // 12h, aligned with reply TTL
    const val MAX_CONSUMERS = 32
    const val CONSUMER_IDLE_TTL_MS = 7 * 24 * 60 * 60 * 1000L // registry entry expires after 7 idle days
    const val DEFAULT_PAGE_LIMIT = 200
    const val MAX_PAGE_LIMIT = 500

    fun enqueue(room: String, sender: String, text: String, replyable: Boolean): Incoming {
        pruneExpired()
        val item = Incoming(seq.incrementAndGet(), room, sender, text, System.currentTimeMillis(), replyable)
        synchronized(lock) {
            pruneMessagesLocked(item.timeMs)
            retained.addLast(item); retainedChars += charCount(item)
            legacyQueue.addLast(item)
            while (legacyQueue.size > MAX_LEGACY_QUEUE) legacyQueue.pollFirst()
            enforceRetainedCapsLocked()
        }
        return item
    }

    private fun charCount(item: Incoming): Long =
        (item.room.length + item.sender.length + item.text.length).toLong()

    /** Evict oldest retained entries until count/char caps hold; always keep the newest. */
    private fun enforceRetainedCapsLocked() {
        while (retained.size > 1 &&
            (retained.size > MAX_RETAINED_MESSAGES || retainedChars > MAX_RETAINED_CHARS)) {
            val dropped = retained.pollFirst() ?: break
            retainedChars -= charCount(dropped)
            if (dropped.id > droppedUpToId) droppedUpToId = dropped.id
        }
    }

    /** TTL expiry for both queues plus idle-consumer expiry. Caller holds [lock]. */
    private fun pruneMessagesLocked(nowMs: Long) {
        val cutoff = nowMs - MESSAGE_TTL_MS
        while (true) {
            val head = retained.peekFirst() ?: break
            if (head.timeMs > cutoff) break
            retained.pollFirst(); retainedChars -= charCount(head)
            if (head.id > droppedUpToId) droppedUpToId = head.id
        }
        while (true) {
            val head = legacyQueue.peekFirst() ?: break
            if (head.timeMs > cutoff) break
            legacyQueue.pollFirst()
        }
        consumers.entries.removeIf { nowMs - it.value.lastSeenMs > CONSUMER_IDLE_TTL_MS }
    }

    data class CursorPage(
        val consumer: String?,
        val messages: List<Incoming>,
        val nextCursor: Long,
        val latestMessageId: Long,
        val oldestAvailableId: Long?,
        val gap: Boolean,
        val cursorReset: Boolean
    )
    sealed class CursorResult {
        data class Ok(val page: CursorPage) : CursorResult()
        object InvalidConsumer : CursorResult()
        object InvalidSince : CursorResult()
        object InvalidLimit : CursorResult()
    }

    private fun isValidConsumerName(name: String): Boolean =
        name.length in 1..64 && name.any { it.isLetterOrDigit() } &&
            name.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    /**
     * Cursor polling: returns retained messages with id > [since], oldest
     * first, at most [limit]. Reading never removes entries, so consumers
     * are fully independent of each other and of the legacy drain.
     *
     * Ack semantics: when [since] is supplied it is the client's
     * acknowledgement ("processed up to here"); the server stores exactly
     * that and does not advance past the delivered page, so a client that
     * crashes before processing re-reads the same page by re-sending its
     * old [since] (at-least-once). The client advances by sending
     * since=nextCursor from the previous response after processing it.
     * When [since] is omitted, the server-side cursor for [consumer] is
     * used and advanced to nextCursor on delivery (at-most-once); a new
     * consumer starts at 0, i.e. it receives the retained backlog.
     *
     * [CursorPage.gap] is true when messages after the cursor were already
     * evicted (cap/TTL/clear) before this consumer read them.
     * [CursorPage.cursorReset] is true when [since] is ahead of every id
     * this process has issued (e.g. the app restarted and ids restarted
     * from 1); the cursor is then treated as 0 and the retained backlog
     * is returned so the consumer is never stuck waiting for ids that
     * will not come.
     */
    fun poll(consumer: String?, since: Long?, limit: Int = DEFAULT_PAGE_LIMIT): CursorResult {
        if (limit < 1 || limit > MAX_PAGE_LIMIT) return CursorResult.InvalidLimit
        if (since != null && since < 0) return CursorResult.InvalidSince
        val name = consumer?.trim()?.ifEmpty { null }
        if (consumer != null && (name == null || !isValidConsumerName(name))) return CursorResult.InvalidConsumer
        synchronized(lock) {
            val now = System.currentTimeMillis()
            pruneMessagesLocked(now)
            val latest = seq.get()

            var state: ConsumerState? = null
            if (name != null) {
                val resolved = consumers[name] ?: run {
                    if (consumers.size >= MAX_CONSUMERS) {
                        // Bound the registry: evict the least recently seen consumer.
                        // An evicted consumer that polls with its own since simply
                        // re-registers; only omitted-since mode loses its place.
                        val lru = consumers.entries.minByOrNull { it.value.lastSeenMs }?.key
                        if (lru != null) consumers.remove(lru)
                    }
                    ConsumerState(0L, now).also { consumers[name] = it }
                }
                resolved.lastSeenMs = now
                state = resolved
            }

            var effective = since ?: state?.cursor ?: 0L
            var cursorReset = false
            if (effective > latest) { cursorReset = true; effective = 0L }
            val gap = cursorReset || effective < droppedUpToId

            val unread = retained.filter { it.id > effective }
            val pageMessages = unread.take(limit)
            val nextCursor = if (unread.size > pageMessages.size) pageMessages.last().id else latest

            // since supplied = client ack, store it as-is; omitted = server
            // cursor mode, advance on delivery.
            state?.let { it.cursor = if (since != null) effective else nextCursor }
            return CursorResult.Ok(CursorPage(
                consumer = name,
                messages = pageMessages,
                nextCursor = nextCursor,
                latestMessageId = latest,
                oldestAvailableId = retained.peekFirst()?.id,
                gap = gap,
                cursorReset = cursorReset
            ))
        }
    }

    fun latestMessageId(): Long = seq.get()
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

    /**
     * Legacy drain (parameterless GET /messages): returns and clears only
     * the legacy queue. The retained cursor log is untouched, so a legacy
     * poller can no longer steal messages from cursor consumers.
     */
    fun drain(): List<Incoming> = synchronized(lock) {
        pruneMessagesLocked(System.currentTimeMillis())
        val out = legacyQueue.toList()
        legacyQueue.clear()
        out
    }

    fun clearAll() {
        synchronized(lock) {
            if (seq.get() > droppedUpToId) droppedUpToId = seq.get()
            legacyQueue.clear(); retained.clear(); retainedChars = 0L; consumers.clear()
        }
        replyTargets.clear()
    }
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
