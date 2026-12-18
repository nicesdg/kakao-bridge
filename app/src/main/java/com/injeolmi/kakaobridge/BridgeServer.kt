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
            session.method == Method.GET && session.uri == "/health" -> json(200, JSONObject().put("ok", true)
                .put("flavor", BuildConfig.FLAVOR)
                .put("accessibilityBuiltIn", BuildConfig.ENABLE_ACCESSIBILITY))
            session.method == Method.GET && session.uri == "/messages" -> {
                val params = session.parameters
                val consumer = params["consumer"]?.firstOrNull()
                val sinceRaw = params["since"]?.firstOrNull()
                val limitRaw = params["limit"]?.firstOrNull()
                if (consumer == null && sinceRaw == null && limitRaw == null) {
                    // Legacy drain, unchanged shape (latestMessageId is additive):
                    // clears only the legacy queue, never the cursor log.
                    val arr = JSONArray()
                    BridgeState.drain().forEach { arr.put(messageJson(it)) }
                    json(200, JSONObject().put("messages", arr)
                        .put("latestMessageId", BridgeState.latestMessageId()))
                } else {
                    // Cursor polling: /messages?consumer=<이름>&since=<messageId>[&limit=<n>]
                    // Each consumer independently reads its own unread messages;
                    // see BridgeState.poll for ack/gap/reset semantics.
                    val since = sinceRaw?.toLongOrNull()
                    val limit = limitRaw?.toIntOrNull()
                    when {
                        sinceRaw != null && since == null ->
                            json(400, JSONObject().put("error", "invalid_since"))
                        limitRaw != null && limit == null ->
                            json(400, JSONObject().put("error", "invalid_limit"))
                        else -> when (val result = BridgeState.poll(
                            consumer, since, limit ?: BridgeState.DEFAULT_PAGE_LIMIT)) {
                            is BridgeState.CursorResult.Ok -> {
                                val page = result.page
                                val arr = JSONArray()
                                page.messages.forEach { arr.put(messageJson(it)) }
                                json(200, JSONObject()
                                    .put("consumer", page.consumer ?: JSONObject.NULL)
                                    .put("messages", arr)
                                    .put("nextCursor", page.nextCursor)
                                    .put("latestMessageId", page.latestMessageId)
                                    .put("oldestAvailableId", page.oldestAvailableId ?: JSONObject.NULL)
                                    .put("gap", page.gap)
                                    .put("cursorReset", page.cursorReset))
                            }
                            BridgeState.CursorResult.InvalidConsumer ->
                                json(400, JSONObject().put("error", "invalid_consumer"))
                            BridgeState.CursorResult.InvalidSince ->
                                json(400, JSONObject().put("error", "invalid_since"))
                            BridgeState.CursorResult.InvalidLimit ->
                                json(400, JSONObject().put("error", "invalid_limit"))
                        }
                    }
                }
            }
            session.method == Method.POST && session.uri == "/reply" -> {
                val obj = readJsonBody(session)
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
                val obj = readJsonBody(session)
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
            // --- Accessibility direct control (whitelist apps only) ---
            // Same auth gate as everything above: Tailnet binding + Bearer
            // + 3-failure lock. Screen text is returned only on request.
            session.method == Method.GET && session.uri == "/accessibility/status" ->
                json(200, JSONObject()
                    .put("builtIn", BuildConfig.ENABLE_ACCESSIBILITY)
                    .put("enabled", AccessibilityControl.isEnabled())
                    .put("foregroundPackage", AccessibilityControl.foregroundPackage ?: JSONObject.NULL)
                    .put("whitelist", JSONArray(AccessibilityControl.WHITELIST.toList())))
            session.method == Method.POST && session.uri == "/screen" -> {
                val obj = readJsonBody(session)
                val pkg = obj.optString("package").ifEmpty { null }
                if (obj.optBoolean("launch") && pkg != null) {
                    val launched = AccessibilityControl.launch(pkg)
                    if (launched is AccessibilityControl.Result.Err) return json(launched.http, JSONObject().put("error", launched.code))
                }
                val (result, texts) = AccessibilityControl.screenTexts(pkg)
                when (result) {
                    is AccessibilityControl.Result.Ok -> {
                        val (_, nodes) = AccessibilityControl.screenNodes(pkg)
                        val nodeArr = JSONArray()
                        nodes.forEach { n -> nodeArr.put(JSONObject()
                            .put("text", n.text).put("desc", n.desc).put("class", n.cls)
                            .put("bounds", n.bounds).put("clickable", n.clickable)
                            .put("editable", n.editable).put("scrollable", n.scrollable)) }
                        json(200, JSONObject().put("package", result.detail)
                            .put("texts", JSONArray(texts)).put("nodes", nodeArr))
                    }
                    is AccessibilityControl.Result.Err ->
                        json(result.http, JSONObject().put("error", result.code))
                }
            }
            session.method == Method.POST && session.uri == "/app/launch" -> {
                val pkg = readJsonBody(session).optString("package")
                if (pkg.isEmpty()) json(400, JSONObject().put("error", "package_required"))
                else controlResult(AccessibilityControl.launch(pkg))
            }
            session.method == Method.POST && session.uri == "/app/click" -> {
                val obj = readJsonBody(session)
                val pkg = obj.optString("package"); val text = obj.optString("text")
                if (pkg.isEmpty() || text.isEmpty()) json(400, JSONObject().put("error", "package_and_text_required"))
                else if (obj.optBoolean("contains")) controlResult(AccessibilityControl.clickContains(pkg, text))
                else controlResult(AccessibilityControl.clickText(pkg, text))
            }
            session.method == Method.POST && session.uri == "/app/scroll" -> {
                val obj = readJsonBody(session)
                val pkg = obj.optString("package")
                val direction = obj.optString("direction").ifEmpty { "down" }
                if (pkg.isEmpty()) json(400, JSONObject().put("error", "package_required"))
                else controlResult(AccessibilityControl.scroll(pkg, direction))
            }
            session.method == Method.POST && session.uri == "/app/tap" -> {
                val obj = readJsonBody(session)
                val pkg = obj.optString("package")
                if (pkg.isEmpty() || !obj.has("x") || !obj.has("y"))
                    json(400, JSONObject().put("error", "package_x_y_required"))
                else controlResult(AccessibilityControl.tap(pkg, obj.optDouble("x"), obj.optDouble("y")))
            }
            session.method == Method.POST && session.uri == "/app/input" -> {
                val obj = readJsonBody(session)
                val pkg = obj.optString("package"); val text = obj.optString("text")
                if (pkg.isEmpty()) json(400, JSONObject().put("error", "package_required"))
                else controlResult(AccessibilityControl.inputText(pkg, text,
                    obj.optString("hint").ifEmpty { null },
                    obj.optInt("index", -1), obj.optBoolean("append")))
            }
            session.method == Method.POST && session.uri == "/app/back" ->
                controlResult(AccessibilityControl.back())
            session.method == Method.POST && session.uri == "/kakao/open" -> {
                val room = readJsonBody(session).optString("room")
                if (room.isEmpty()) json(400, JSONObject().put("error", "room_required"))
                else controlResult(AccessibilityControl.kakaoOpenRoom(room))
            }
            session.method == Method.POST && session.uri == "/kakao/send" -> {
                val obj = readJsonBody(session)
                val room = obj.optString("room"); val text = obj.optString("text")
                if (room.isEmpty() || text.isEmpty()) json(400, JSONObject().put("error", "room_and_text_required"))
                else controlResult(AccessibilityControl.kakaoSend(room, text))
            }
            else -> json(404, JSONObject().put("error", "not_found"))
        }
    }
    /**
     * Read the request body as UTF-8 directly, bypassing NanoHTTPD.parseBody:
     * parseBody decodes postData with the charset from Content-Type and falls
     * back to US-ASCII when the client sends "application/json" without a
     * charset, which mangles Korean text into replacement characters.
     */
    private fun readJsonBody(session: IHTTPSession): JSONObject {
        return try {
            val chunked = session.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val bytes: ByteArray = if (chunked) {
                // NanoHTTPD de-chunks the stream; read to end of the chunked body.
                val out = java.io.ByteArrayOutputStream()
                val tmp = ByteArray(8192)
                while (true) {
                    val read = session.inputStream.read(tmp)
                    if (read < 0) break
                    out.write(tmp, 0, read)
                    if (out.size() > MAX_BODY_BYTES) return JSONObject()
                }
                out.toByteArray()
            } else {
                val len = session.headers["content-length"]?.toIntOrNull() ?: 0
                if (len <= 0 || len > MAX_BODY_BYTES) return JSONObject()
                val buf = ByteArray(len)
                var offset = 0
                while (offset < len) {
                    val read = session.inputStream.read(buf, offset, len - offset)
                    if (read < 0) break
                    offset += read
                }
                buf.copyOf(offset)
            }
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private fun messageJson(it: Incoming): JSONObject = JSONObject()
        .put("messageId", it.id).put("room", it.room).put("sender", it.sender)
        .put("text", it.text).put("timeMs", it.timeMs).put("replyable", it.replyable)

    private fun controlResult(result: AccessibilityControl.Result): Response = when (result) {
        is AccessibilityControl.Result.Ok -> json(200, JSONObject().put("ok", true).put("detail", result.detail))
        is AccessibilityControl.Result.Err -> json(result.http, JSONObject().put("error", result.code))
    }

    private fun json(code: Int, obj: JSONObject): Response =
        newFixedLengthResponse(Response.Status.lookup(code), "application/json; charset=utf-8", obj.toString())

    companion object {
        private const val MAX_BODY_BYTES = 256 * 1024
    }
}
