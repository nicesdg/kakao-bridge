package com.injeolmi.kakaobridge
import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * HTTP server bound to a specific host (Tailscale 100.x IP by default;
 * BridgeService refuses to start without one unless explicitly overridden).
 * Every request needs the Bearer token. 3 auth failures => 30-min
 * Kill-Switch-level lock (see AuthGuard), with progressive delay.
 */
class BridgeServer(
    private val ctx: Context,
    host: String?,
    port: Int = 8765,
    sslFactory: javax.net.ssl.SSLServerSocketFactory? = null
) : NanoHTTPD(host, port) {
    init {
        // HTTPS listener (imported publicly-trusted cert); HTTP listener passes null.
        if (sslFactory != null) makeSecure(sslFactory, null)
    }
    override fun serve(session: IHTTPSession): Response {
        if (AuthGuard.isLocked()) return json(503, JSONObject().put("error", "locked").put("retryAfterMs", AuthGuard.lockedRemainingMs()))
        if (BridgeState.killSwitch.get()) return json(503, JSONObject().put("error", "kill_switch_on"))
        val token = TokenStore.load(ctx)
        val auth = session.headers["authorization"] ?: ""
        val ok = !token.isNullOrEmpty() && MessageDigest.isEqual(auth.toByteArray(Charsets.UTF_8), "Bearer $token".toByteArray(Charsets.UTF_8))
        if (!ok) {
            val n = AuthGuard.recordFailure()
            // Progressive delay: 1s, 2s, then locked.
            try { Thread.sleep(1000L * n) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
            return if (AuthGuard.isLocked()) json(503, JSONObject().put("error", "locked").put("retryAfterMs", AuthGuard.lockedRemainingMs()))
                   else json(401, JSONObject().put("error", "unauthorized"))
        }
        AuthGuard.recordSuccess()
        return when {
            session.method == Method.GET && session.uri == "/health" -> json(200, JSONObject().put("ok", true))
            session.method == Method.GET && session.uri == "/messages" -> {
                val arr = JSONArray()
                BridgeState.drain().forEach { arr.put(JSONObject().put("messageId", it.id).put("room", it.room).put("sender", it.sender).put("text", it.text).put("timeMs", it.timeMs).put("replyable", it.replyable)) }
                json(200, JSONObject().put("messages", arr))
            }
            session.method == Method.POST && session.uri == "/reply" -> {
                val body = HashMap<String, String>(); session.parseBody(body)
                val obj = try { JSONObject(body["postData"] ?: "{}") } catch (e: Exception) { JSONObject() }
                val messageId = obj.optLong("messageId", -1L)
                val room = obj.optString("room").ifEmpty { null }
                val text = obj.optString("text")
                when {
                    messageId <= 0L -> json(400, JSONObject().put("error", "messageId_required"))
                    text.isEmpty() -> json(400, JSONObject().put("error", "text_required"))
                    else -> when (BridgeState.reply(messageId, room, text)) {
                        BridgeState.ReplyResult.Sent -> json(200, JSONObject().put("ok", true).put("messageId", messageId))
                        BridgeState.ReplyResult.UnknownOrExpired -> json(410, JSONObject().put("error", "unknown_or_expired_messageId"))
                        BridgeState.ReplyResult.RoomMismatch -> json(409, JSONObject().put("error", "room_mismatch"))
                        BridgeState.ReplyResult.SendFailed -> json(502, JSONObject().put("error", "send_failed"))
                    }
                }
            }
            session.method == Method.GET && session.uri == "/rooms" -> {
                val arr = JSONArray()
                BridgeState.rooms().forEach { (room, id) -> arr.put(JSONObject().put("room", room).put("messageId", id)) }
                json(200, JSONObject().put("rooms", arr))
            }
            session.method == Method.POST && session.uri == "/send" -> {
                val body = HashMap<String, String>(); session.parseBody(body)
                val obj = try { JSONObject(body["postData"] ?: "{}") } catch (e: Exception) { JSONObject() }
                val room = obj.optString("room"); val text = obj.optString("text")
                when {
                    room.isEmpty() -> json(400, JSONObject().put("error", "room_required"))
                    text.isEmpty() -> json(400, JSONObject().put("error", "text_required"))
                    else -> {
                        val (result, usedId) = BridgeState.sendToRoom(room, text)
                        when (result) {
                            BridgeState.ReplyResult.Sent -> json(200, JSONObject().put("ok", true).put("room", room).put("messageId", usedId))
                            BridgeState.ReplyResult.UnknownOrExpired -> json(410, JSONObject().put("error", "no_live_target_for_room"))
                            BridgeState.ReplyResult.RoomMismatch -> json(409, JSONObject().put("error", "room_mismatch"))
                            BridgeState.ReplyResult.SendFailed -> json(502, JSONObject().put("error", "send_failed"))
                        }
                    }
                }
            }
            else -> json(404, JSONObject().put("error", "not_found"))
        }
    }
    private fun json(code: Int, obj: JSONObject): Response =
        newFixedLengthResponse(Response.Status.lookup(code), "application/json", obj.toString())
}
