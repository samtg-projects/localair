package com.localair.airplay.dial

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import kotlin.concurrent.thread

/**
 * The receiver (screen) side of YouTube's Lounge API — undocumented, no
 * Google cert needed (see ticket #1019). Protocol verified by hand against
 * the real servers before writing this: pairing/generate_screen_id,
 * pairing/get_lounge_token_batch, bc/bind connect (POST, returns a
 * length-prefixed chunked body carrying "c" (SID) and "S" (gsessionid)
 * events), then bc/bind subscribe (GET, TYPE=xmlhttp) — which is a
 * long-lived STREAMING response, not a single request/response; it must be
 * read incrementally or commands are never seen.
 *
 * A setPlaylist command from a sender arrives on our subscribe stream as a
 * "playlistModified" event carrying videoId — not literally "setPlaylist".
 *
 * Status goes back the same way a remote's commands come in: a bc/bind POST
 * carrying "nowPlaying" / "onStateChange" (reportPlayback), so the sender's
 * cast bar follows position and play/pause. The state itself is read from
 * the YouTube TV app's media session (YouTubeAppControl.watch).
 *
 * Screen id secret (Dec 2026, ticket #1399): YouTube now refuses every
 * LOUNGE_SCREEN bind without one — 403 "Invalid or missing screen id
 * secret." for a new screen, 404 for a screen made the old way. The secret
 * comes from generate_screen_id?enable_screen_id_secret_generation=true
 * (JSON {screenId, screenIdSecret}) and goes on every bind and on
 * register_pairing_code, with enforce_screen_id_secret_validation=true.
 * A bind the server rejects (4xx) drops the screen and makes a fresh one,
 * and the lounge token is refreshed when YouTube says it is due.
 */
class LoungeClient(
    private val deviceName: String,
    private val onPlayVideo: (videoId: String, startSeconds: Double?) -> Unit,
    private val onControl: (LoungeControl) -> Unit = {},
    /** Latest playback state, for a sender's getNowPlaying; null when nothing is playing. */
    private val currentPlayback: () -> Playback? = { null },
    /** YouTube's Lounge API; a test points it at a fake server. */
    private val apiBase: String = API_BASE,
) {
    private val deviceId = UUID.randomUUID().toString()
    @Volatile private var screenId: String? = null
    @Volatile private var screenSecret: String? = null
    @Volatile private var loungeToken: String? = null
    @Volatile private var tokenRefreshAt: Long = 0L
    @Volatile private var sid: String? = null
    @Volatile private var gsession: String? = null
    private var lastEventId: Int = 0
    private var commandOffset = 1
    private var rid = 1
    @Volatile private var videoId: String? = null
    @Volatile private var running = false
    private val sendLock = Any()

    /** Non-blocking — null until ensureScreen()/startIfNeeded() has actually run once. */
    fun screenIdOrNull(): String? = screenId

    /** Registers our own screen_id (for a sender that reads it straight off the DIAL status XML, bypassing pairing codes) and gets us a token — call once at startup, independent of any particular cast attempt. */
    @Synchronized
    fun ensureScreen(): String {
        screenId?.let { id ->
            if (System.currentTimeMillis() >= tokenRefreshAt) refreshToken(id)
            return id
        }
        val raw = get("$apiBase/pairing/generate_screen_id?enable_screen_id_secret_generation=true").trim()
        val (id, secret) = parseScreenId(raw)
        screenId = id
        screenSecret = secret
        refreshToken(id)
        Log.i(TAG, "screen ready: $id (secret ${if (secret != null) "yes" else "none"})")
        return id
    }

    /** Forgets the screen after YouTube rejected it; the next ensureScreen() makes a new one. */
    @Synchronized
    private fun dropScreen(reason: String) {
        Log.w(TAG, "dropping screen $screenId: $reason")
        screenId = null; screenSecret = null; loungeToken = null; tokenRefreshAt = 0L
        sid = null; gsession = null
    }

    private fun refreshToken(id: String) {
        val screen = fetchLoungeToken(id)
        loungeToken = screen.getString("loungeToken")
        val interval = screen.optLong("refreshIntervalInMillis", screen.optLong("refreshIntervalMs", DEFAULT_TOKEN_REFRESH_MS))
        tokenRefreshAt = System.currentTimeMillis() + interval.coerceIn(60_000L, DEFAULT_TOKEN_REFRESH_MS)
    }

    /** The new reply is JSON; a plain quoted id (the old reply) still works, without a secret. */
    private fun parseScreenId(raw: String): Pair<String, String?> =
        if (raw.startsWith("{")) {
            val o = JSONObject(raw)
            o.getString("screenId") to o.optString("screenIdSecret").ifEmpty { null }
        } else raw.trim('"') to null

    /** Query-string suffix that proves we own the screen; empty for a screen without a secret. */
    private fun secretParams(): String = screenSecret?.let {
        "&screenIdSecret=${URLEncoder.encode(it, "UTF-8")}&enforce_screen_id_secret_validation=true"
    } ?: ""

    /** Links a DIAL launch's pairingCode to our screen_id, so the real YouTube app (which only knows the code, not our screen_id) can find us via pairing/get_screen. */
    fun registerPairingCode(pairingCode: String) {
        val id = ensureScreen()
        val form = linkedMapOf(
            "access_type" to "permanent",
            "app" to "lb-v4",
            "screen_id" to id,
            "screen_name" to deviceName,
            "pairing_code" to pairingCode,
            "device_id" to deviceId,
        )
        screenSecret?.let {
            form["screenId"] = id
            form["screenIdSecret"] = it
            form["enforce_screen_id_secret_validation"] = "true"
        }
        post("$apiBase/pairing/register_pairing_code", form)
        Log.i(TAG, "registered pairing code for screen $id")
        startIfNeeded()
    }

    fun startIfNeeded() {
        if (running) return
        running = true
        // runLoop() makes the screen itself and retries it: a failure here used to kill the thread for good.
        thread(name = TAG, isDaemon = true) { runLoop() }
    }

    fun stop() {
        running = false
    }

    private var failures = 0
    /** Binds in a row that came back without a session: YouTube can answer a refused token with a 200 (#1520). */
    private var connectFailures = 0

    private fun runLoop() {
        while (running) Thread.sleep(runOnce())
    }

    /** One pass of the loop: make sure of a screen, bind, then hold the subscribe stream. Returns how long to wait. */
    internal fun runOnce(): Long {
        try {
            ensureScreen()
            if (!connect()) {
                // A bind with no session is a failure like any other, so it backs off. A few in a row usually mean
                // the token was refused, so fetch a fresh one rather than resend it until it's due (up to 13 days).
                failures++
                if (++connectFailures >= CONNECT_FAILURES_BEFORE_NEW_TOKEN) {
                    Log.w(TAG, "$connectFailures binds without a session: fetching a new lounge token")
                    tokenRefreshAt = 0L; connectFailures = 0
                }
                return backoff()
            }
            failures = 0; connectFailures = 0
            subscribeStream()
        } catch (e: LoungeHttpException) {
            failures++
            Log.w(TAG, "lounge ${e.code} from ${e.path}: ${e.message}")
            // The screen itself was refused (no/stale secret, revoked id, dead token): make a new one.
            // A 4xx on the subscribe stream is only a stale SID; the next connect() replaces it.
            if (e.code in 400..404 && e.path != SUBSCRIBE) dropScreen("HTTP ${e.code} on ${e.path}")
        } catch (e: Exception) {
            failures++
            Log.w(TAG, "lounge loop error, retrying: $e")
        }
        return backoff()
    }

    /** Back off when it keeps failing, so a dead network doesn't spin (and flood logcat). */
    private fun backoff(): Long = if (failures <= 1) 2000L else minOf(60_000L, 2000L shl minOf(failures - 1, 5))

    private fun connect(): Boolean {
        // Only this bind's answer counts: a session left from before a drop must not make a refused bind look good.
        sid = null; gsession = null
        val body = formEncode(
            mapOf(
                "app" to "web",
                "mdx-version" to "3",
                "name" to deviceName,
                "id" to deviceId,
                "device" to "LOUNGE_SCREEN",
                "capabilities" to "",
                "magnaKey" to "cloudPairedDevice",
                "ui" to "",
                "deviceContext" to "user_agent=dunno&window_width_points=&window_height_points=&os_name=android&ms=",
                "theme" to "cl",
                "loungeIdToken" to (loungeToken ?: return false),
            )
        )
        val text = post("$apiBase/bc/bind?RID=1&VER=8&CVER=1&auth_failure_option=send_error${secretParams()}", body)
        synchronized(sendLock) { rid = 1; commandOffset = 1 }
        processChunks(text)
        return sid != null && gsession != null
    }

    private fun subscribeStream() {
        val url = URL("$apiBase/bc/bind?${commonParams()}&RID=rpc&CI=0&TYPE=xmlhttp")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 65_000
        }
        checkStatus(conn, SUBSCRIBE)
        conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            readChunksStreaming(reader) { events -> processEventArray(events) }
        }
    }

    private fun readChunksStreaming(reader: BufferedReader, onChunk: (JSONArray) -> Unit) {
        while (running) {
            val lengthLine = reader.readLine() ?: break
            if (lengthLine.isBlank()) continue
            val length = lengthLine.trim().toIntOrNull() ?: continue
            val sb = StringBuilder()
            while (sb.length < length) {
                val line = reader.readLine() ?: break
                sb.append(line).append('\n')
            }
            val chunk = sb.toString().take(length)
            runCatching { JSONArray(chunk) }.onSuccess(onChunk)
        }
    }

    private fun processChunks(text: String) {
        val reader = text.reader().buffered()
        readChunksStreaming(reader) { events -> processEventArray(events) }
    }

    private fun processEventArray(events: JSONArray) {
        for (i in 0 until events.length()) {
            val event = events.getJSONArray(i)
            lastEventId = event.getInt(0)
            val payload = event.getJSONArray(1)
            val type = payload.getString(0)
            when (type) {
                "c" -> sid = payload.getString(1)
                "S" -> gsession = payload.getString(1)
                "playlistModified", "setPlaylist" -> {
                    val data = payload.optJSONObject(1)
                    val videoId = data?.optString("videoId")
                    Log.i(TAG, "$type payload: $data")
                    if (!videoId.isNullOrEmpty()) {
                        val startSeconds = data?.optString("currentTime")?.toDoubleOrNull()
                        this.videoId = videoId
                        onPlayVideo(videoId, startSeconds)
                    } else {
                        Log.w(TAG, "$type with no videoId: $payload")
                    }
                }
                "play" -> onControl(LoungeControl.Play)
                "pause" -> onControl(LoungeControl.Pause)
                "stopVideo" -> onControl(LoungeControl.Stop)
                "seekTo" -> payload.optJSONObject(1)?.optString("newTime")?.toDoubleOrNull()
                    ?.let { onControl(LoungeControl.Seek(it)) }
                "next" -> onControl(LoungeControl.Next)
                "previous" -> onControl(LoungeControl.Previous)
                "setVolume" -> payload.optJSONObject(1)?.optString("volume")?.toIntOrNull()
                    ?.let { onControl(LoungeControl.SetVolume(it.coerceIn(0, 100))) }
                "getNowPlaying" -> thread(name = "$TAG-np", isDaemon = true) {
                    reportPlayback(currentPlayback() ?: Playback.IDLE, nowPlaying = true)
                }
                "noop", "onAutoplayModeChanged", "onPlaylistModeChanged", "loungeStatus",
                "remoteConnected", "getSubtitlesTrack", "getVolume",
                "getPartyGamesMode", "getDiscoveryDeviceId" -> Unit
                else -> Log.d(TAG, "unhandled event: $type ($payload)")
            }
        }
    }

    /**
     * Tells connected senders where playback is. onStateChange moves their
     * scrubber and play/pause button; nowPlaying (also the answer to
     * getNowPlaying) names the video too. Blocking network call: call it off
     * the main thread. Silently skipped until the bind session exists.
     */
    fun reportPlayback(p: Playback, nowPlaying: Boolean = false) {
        if (sid == null || gsession == null) return
        val fields = linkedMapOf(
            "currentTime" to "%.3f".format(java.util.Locale.US, p.positionSeconds),
            "duration" to "%.3f".format(java.util.Locale.US, p.durationSeconds),
            "state" to p.state.code.toString(),
            "loadedTime" to "%.3f".format(java.util.Locale.US, p.positionSeconds),
            "seekableStartTime" to "0",
            "seekableEndTime" to "%.3f".format(java.util.Locale.US, p.durationSeconds),
            "cpn" to cpn,
        )
        if (nowPlaying) videoId?.let { fields["videoId"] = it }
        send(if (nowPlaying) "nowPlaying" else "onStateChange", fields)
    }

    private fun send(command: String, fields: Map<String, String>) = synchronized(sendLock) {
        rid++
        val body = buildMap {
            put("count", "1")
            put("ofs", (commandOffset++).toString())
            put("req0__sc", command)
            fields.forEach { (k, v) -> put("req0_$k", v) }
        }
        runCatching { post("$apiBase/bc/bind?${commonParams()}&RID=$rid", body) }
            .onSuccess { Log.d(TAG, "sent $command $fields") }
            .onFailure { Log.w(TAG, "send $command failed: ${it.message}") }
    }

    /** Client playback nonce: senders expect one per screen session; any opaque token works. */
    private val cpn = UUID.randomUUID().toString().replace("-", "").take(16)

    private fun commonParams(): String = listOf(
        "name" to deviceName,
        "loungeIdToken" to (loungeToken ?: ""),
        "SID" to (sid ?: ""),
        "AID" to lastEventId.toString(),
        "gsessionid" to (gsession ?: ""),
        "device" to "LOUNGE_SCREEN",
        "app" to "youtube-desktop",
        "VER" to "8",
        "v" to "2",
    ).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" } + secretParams()

    private fun fetchLoungeToken(screenId: String): JSONObject {
        val text = post("$apiBase/pairing/get_lounge_token_batch", mapOf("screen_ids" to screenId))
        return JSONObject(text).getJSONArray("screens").getJSONObject(0)
    }

    private fun checkStatus(conn: HttpURLConnection, what: String) {
        val code = conn.responseCode
        if (code >= 400) {
            val msg = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
                ?.let { Regex("<TITLE>(.*?)</TITLE>", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) ?: it.take(120) }
            throw LoungeHttpException(code, what, msg ?: "")
        }
    }

    private fun formEncode(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }

    private fun get(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 15_000; readTimeout = 20_000
        }
        checkStatus(conn, URL(urlString).path.substringAfterLast("/lounge/"))
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun post(urlString: String, params: Map<String, String>): String = post(urlString, formEncode(params))

    private fun post(urlString: String, body: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connectTimeout = 15_000
            readTimeout = 20_000
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        checkStatus(conn, URL(urlString).path.substringAfterLast("/lounge/"))
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    companion object {
        private const val TAG = "LoungeClient"
        private const val API_BASE = "https://www.youtube.com/api/lounge"
        private const val SUBSCRIBE = "bc/bind subscribe"
        private const val DEFAULT_TOKEN_REFRESH_MS = 13L * 24 * 3600 * 1000
        internal const val CONNECT_FAILURES_BEFORE_NEW_TOKEN = 3
    }
}

/** An HTTP error from the Lounge API, with the endpoint it came from. */
class LoungeHttpException(val code: Int, val path: String, message: String) :
    java.io.IOException("HTTP $code: $message")

/** Transport commands a sender can send after playback has started. */
sealed class LoungeControl {
    object Play : LoungeControl() { override fun toString() = "play" }
    object Pause : LoungeControl() { override fun toString() = "pause" }
    object Stop : LoungeControl() { override fun toString() = "stop" }
    data class Seek(val seconds: Double) : LoungeControl()
    object Next : LoungeControl() { override fun toString() = "next" }
    object Previous : LoungeControl() { override fun toString() = "previous" }
    /** 0-100, the sender's scale. */
    data class SetVolume(val percent: Int) : LoungeControl()
}

/** What the sender's cast bar shows. Lounge state codes are YouTube player states. */
data class Playback(val state: State, val positionSeconds: Double, val durationSeconds: Double) {
    enum class State(val code: Int) { UNSTARTED(-1), ENDED(0), PLAYING(1), PAUSED(2), BUFFERING(3) }

    companion object { val IDLE = Playback(State.UNSTARTED, 0.0, 0.0) }
}
