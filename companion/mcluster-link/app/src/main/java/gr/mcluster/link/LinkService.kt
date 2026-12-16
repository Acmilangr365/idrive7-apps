package gr.mcluster.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.ContentApi
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.protocol.types.Image
import com.spotify.protocol.types.ImageUri
import com.spotify.protocol.types.ListItem
import com.spotify.protocol.types.ListItems
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The link: a small web server on port 8766. The car (M Cluster), joined to this phone's hotspot, calls it:
 * /ping, /browse (Spotify's lists: the top sections, then playlists, albums, Liked Songs), /img (a row's picture,
 * small JPEG) and /play. It does them with the Spotify app through Spotify's App Remote SDK. Every call must carry
 * the 4-digit code the iDrive shows. Runs in the foreground (a notification) so it keeps going with the screen off.
 */
class LinkService : Service() {
    companion object {
        const val REDIRECT = "mcluster-link://callback"
        const val PORT = 8766
        @Volatile var status: String = "Stopped"
        @Volatile var spotifyError: String? = null
    }

    @Volatile private var running = false
    @Volatile private var remote: SpotifyAppRemote? = null
    @Volatile private var ctxUri = ""
    @Volatile private var ctxTitle = ""
    @Volatile private var ctxSub = ""
    @Volatile private var ctxType = ""
    @Volatile private var connecting = false
    @Volatile private var lastCar = 0L
    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = notification("Starting")
        // with the location permission given, the service may read where the phone is (the weather) with the screen off
        val loc = hasLocation()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or (if (loc) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0))
            else startForeground(1, n)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(1, n)
        }
        if (!running) {
            running = true
            Thread { serve() }.start()
            Thread { watch() }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        try { server?.close() } catch (e: Exception) { }
        remote?.let { SpotifyAppRemote.disconnect(it) }
        remote = null
        status = "Stopped"
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences("link", MODE_PRIVATE)

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("link", "M Cluster Link", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "link")
            .setContentTitle("M Cluster Link")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun setStatus(t: String) {
        if (t == status) return
        status = t
        try { getSystemService(NotificationManager::class.java).notify(1, notification(t)) } catch (e: Exception) { }
    }

    private fun spotifyOk() = remote?.isConnected == true

    private fun connectSpotify() {
        if (spotifyOk() || connecting) return
        val id = prefs().getString("clientId", "") ?: ""
        if (id.isEmpty()) { spotifyError = "no Client ID"; return }
        connecting = true
        val params = ConnectionParams.Builder(id).setRedirectUri(REDIRECT).showAuthView(false).build()
        main.post {
            SpotifyAppRemote.connect(this, params, object : Connector.ConnectionListener {
                override fun onConnected(r: SpotifyAppRemote) {
                    remote = r; connecting = false; spotifyError = null
                    // the list the song plays from (a playlist, an album): for the iDrive's list to open there
                    try {
                        r.playerApi.subscribeToPlayerContext().setEventCallback { c ->
                            ctxUri = c.uri ?: ""; ctxTitle = c.title ?: ""; ctxSub = c.subtitle ?: ""; ctxType = c.type ?: ""
                        }
                    } catch (e: Exception) { }
                }
                override fun onFailure(t: Throwable) { remote = null; connecting = false; spotifyError = t.javaClass.simpleName + ": " + (t.message ?: "") }
            })
        }
    }

    /** Keeps Spotify connected and the status line current. */
    private fun watch() {
        var lastTry = 0L
        while (running) {
            if (!spotifyOk() && System.currentTimeMillis() - lastTry > 10000) { lastTry = System.currentTimeMillis(); connectSpotify() }
            val car = System.currentTimeMillis() - lastCar < 10000
            setStatus((if (car) "Car linked" else "Waiting for the car (hotspot on, iDrive joined to it)") +
                "; Spotify " + (if (spotifyOk()) "connected" else "not connected"))
            try { Thread.sleep(1000) } catch (e: Exception) { }
        }
    }

    private fun serve() {
        while (running) {
            try {
                ServerSocket(PORT).use { ss ->
                    server = ss
                    while (running) {
                        val s = ss.accept()
                        pool.execute { handle(s) }
                    }
                }
            } catch (e: Exception) {
                if (running) { setStatus("Server: " + (e.message ?: e.javaClass.simpleName)); try { Thread.sleep(2000) } catch (x: Exception) { } }
            }
        }
    }

    private fun handle(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 10000
                val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                val line = reader.readLine() ?: return
                while (true) { val h = reader.readLine() ?: break; if (h.isEmpty()) break }   // the headers: not needed
                val target = line.split(" ").getOrElse(1) { "/" }
                val path = target.substringBefore('?')
                val q = HashMap<String, String>()
                target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach {
                    q[URLDecoder.decode(it.substringBefore('='), "UTF-8")] = URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                }
                val out = sock.getOutputStream()
                if (q["k"] != (prefs().getString("code", "") ?: "")) { reply(out, 403, "application/json", "{\"error\":\"code\"}".toByteArray()); return }
                lastCar = System.currentTimeMillis()
                when (path) {
                    "/ping" -> json(out, JSONObject().put("ok", true).put("spotify", spotifyOk()).put("error", spotifyError ?: ""))
                    "/browse" -> json(out, browse(q["key"] ?: "root", (q["offset"] ?: "0").toIntOrNull() ?: 0, q["item"] ?: ""))
                    "/play" -> json(out, play(q["item"] ?: "", q["ctx"] ?: "", (q["index"] ?: "").toIntOrNull() ?: -1))
                    "/weather" -> json(out, weather())
                    "/status" -> json(out, phoneStatus())
                    "/calendar" -> json(out, calendar())
                    "/markets" -> json(out, markets())
                    "/context" -> json(out, JSONObject().put("uri", ctxUri).put("title", ctxTitle).put("subtitle", ctxSub).put("type", ctxType))
                    "/gps" -> json(out, gpsNow())
                    "/news" -> json(out, news())
                    "/mail" -> json(out, MailListener.snapshot(this))
                    "/tile" -> {
                        // one map tile (MapTiler raster, 512 px PNG, kept in memory): the car lays them out itself
                        val key = (prefs().getString("maptiler", "") ?: "").trim()
                        val st = (q["st"] ?: "streets-v2").replace(Regex("[^a-z0-9-]"), "")
                        val b = if (key.isEmpty()) null else try { tileBytes(key, st, (q["z"] ?: "0").toInt(), (q["x"] ?: "0").toInt(), (q["y"] ?: "0").toInt()) } catch (e: Exception) { null }
                        if (b == null) reply(out, if (key.isEmpty()) 403 else 502, "text/plain", (if (key.isEmpty()) "no key" else "tile").toByteArray()) else reply(out, 200, "image/png", b)
                    }
                    "/map" -> json(out, map((q["w"] ?: "").toIntOrNull() ?: 768, (q["h"] ?: "").toIntOrNull() ?: 500, (q["spd"] ?: "").toIntOrNull() ?: 0))
                    "/lyrics" -> json(out, lyrics(q["track"] ?: "", q["artist"] ?: "", q["album"] ?: "", (q["dur"] ?: "").toIntOrNull() ?: 0))
                    "/next" -> json(out, skip(true))
                    "/prev" -> json(out, skip(false))
                    "/img" -> {
                        val b = picture(q["key"] ?: "")
                        if (b == null) reply(out, 404, "text/plain", "no picture".toByteArray()) else reply(out, 200, "image/jpeg", b)
                    }
                    else -> reply(out, 404, "text/plain", "?".toByteArray())
                }
            } catch (e: Exception) { }
        }
    }

    private fun reply(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $code OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun json(out: OutputStream, j: JSONObject) = reply(out, 200, "application/json; charset=utf-8", j.toString().toByteArray(Charsets.UTF_8))

    private fun toItem(j: JSONObject) = ListItem(
        j.optString("id"), j.optString("uri"), ImageUri(j.optString("img")),
        j.optString("title"), j.optString("subtitle"), j.optBoolean("playable"), j.optBoolean("hasChildren"),
    )

    /** Waits (up to 10 s) for a Spotify call made on the main thread: start(ok, fail) starts it. */
    private fun <T> await(start: (ok: (T) -> Unit, fail: (Throwable) -> Unit) -> Unit): Pair<T?, String?> {
        val got = AtomicReference<T?>(null)
        val err = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        main.post {
            try { start({ got.set(it); latch.countDown() }, { err.set(it.message ?: it.javaClass.simpleName); latch.countDown() }) }
            catch (e: Exception) { err.set(e.message ?: e.javaClass.simpleName); latch.countDown() }
        }
        if (!latch.await(10, TimeUnit.SECONDS)) return Pair(null, "Spotify did not answer")
        return Pair(got.get(), err.get())
    }

    private fun browse(key: String, offset: Int, itemJson: String): JSONObject {
        val res = JSONObject().put("key", key).put("offset", offset)
        val r = remote
        if (r == null || !r.isConnected) return res.put("items", JSONArray()).put("error", "Spotify not connected on the phone" + (spotifyError?.let { " ($it)" } ?: ""))
        val item = if (itemJson.isEmpty()) null else toItem(JSONObject(itemJson))
        val (items, e) = await<ListItems> { ok, fail ->
            val call = if (item == null) r.contentApi.getRecommendedContentItems(ContentApi.ContentType.DEFAULT)
            else r.contentApi.getChildrenOfItem(item, 50, offset)
            call.setResultCallback { ok(it) }.setErrorCallback { fail(it) }
        }
        if (items == null) return res.put("items", JSONArray()).put("error", e ?: "error")
        val arr = JSONArray()
        for (it in items.items) {
            arr.put(JSONObject()
                .put("id", it.id).put("uri", it.uri)
                .put("title", it.title ?: "").put("subtitle", it.subtitle ?: "")
                .put("img", it.imageUri?.raw ?: "")
                .put("playable", it.playable).put("hasChildren", it.hasChildren))
        }
        return res.put("total", items.total).put("items", arr)
    }

    /** Plays an item; with ctx (its list's uri) and index, the song at that place of the list, so next / previous follow the list. */
    private fun play(itemJson: String, ctx: String, index: Int): JSONObject {
        val r = remote
        if (r == null || !r.isConnected || itemJson.isEmpty()) return JSONObject().put("ok", false)
        val li = toItem(JSONObject(itemJson))
        main.post {
            if (ctx.isNotEmpty() && index >= 0) {
                r.playerApi.skipToIndex(ctx, index).setErrorCallback {
                    // the list could not be played from there: the song alone
                    if (li.playable) r.contentApi.playContentItem(li) else r.playerApi.play(li.uri)
                }
            } else if (li.playable) r.contentApi.playContentItem(li) else r.playerApi.play(li.uri)
        }
        return JSONObject().put("ok", true)
    }

    /** Next (true) or previous song, in Spotify itself. */
    private fun skip(next: Boolean): JSONObject {
        val r = remote
        if (r == null || !r.isConnected) return JSONObject().put("ok", false)
        main.post { if (next) r.playerApi.skipNext() else r.playerApi.skipPrevious() }
        return JSONObject().put("ok", true)
    }

    /** A row's picture: Spotify's thumbnail, made 96 px, as JPEG. */
    private fun hasLocation() = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Where the phone is: the newest fix any provider kept (no waiting for a new one). */
    private fun lastLocation(): Location? {
        if (!hasLocation()) return null
        val lm = getSystemService(LocationManager::class.java) ?: return null
        var best: Location? = null
        for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                @Suppress("MissingPermission")
                val l = lm.getLastKnownLocation(p)
                if (l != null && (best == null || l.time > best.time)) best = l
            } catch (e: Exception) { }
        }
        return best
    }

    @Volatile private var wxCache: JSONObject? = null
    private val lyrCache = object : LinkedHashMap<String, JSONObject>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, JSONObject>?) = size > 30
    }

    private fun lrclib(path: String): String? {
        val cn = URL("https://lrclib.net/api/" + path).openConnection() as HttpURLConnection
        cn.connectTimeout = 8000; cn.readTimeout = 8000
        cn.setRequestProperty("User-Agent", "MClusterLink/1.0 (personal car display)")
        return try {
            if (cn.responseCode == 404) null else cn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally { cn.disconnect() }
    }

    /**
     * The song's lyrics from LRCLIB (free, open, no key): the exact match by title, artist, album and length first, else
     * the best of a search. { synced: [[ms, line], ...] or none, plain: [line, ...], instrumental } or { none: true }.
     */
    private fun lyrics(track: String, artist: String, album: String, dur: Int): JSONObject {
        if (track.isBlank()) return JSONObject().put("none", true)
        val key = "$artist|$track|$dur"
        synchronized(lyrCache) {
            lyrCache[key]?.let { c ->
                // a found song stays; "none" is asked again after 10 minutes (LRCLIB may have had a bad moment)
                if (!c.optBoolean("none") || System.currentTimeMillis() - c.optLong("at") < 10 * 60000) return c
            }
        }
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        val why = StringBuilder()
        return try {
            var hit: JSONObject? = null
            // 1. the exact match (title, artist, album, length)
            val q = "track_name=" + enc(track) + "&artist_name=" + enc(artist) + (if (album.isNotBlank()) "&album_name=" + enc(album) else "") + (if (dur > 0) "&duration=$dur" else "")
            lrclib("get?$q").let { if (it != null) hit = JSONObject(it) else why.append("get 404") }
            // 2. a search by title and artist, then 3. one by any words; the nearest length wins, synced lines preferred
            fun pick(arr: JSONArray?, tag: String): JSONObject? {
                if (arr == null) { why.append(", $tag -"); return null }
                var best: JSONObject? = null; var bestS = 1e9
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val d = if (dur > 0) Math.abs(o.optDouble("duration", 0.0) - dur) else 0.0
                    if (d > 20) continue
                    val sc = d - (if (o.optString("syncedLyrics", "").let { it.isNotEmpty() && it != "null" }) 6 else 0)
                    if (sc < bestS) { best = o; bestS = sc }
                }
                why.append(", $tag ").append(arr.length()).append(if (best == null) " (none near ${dur}s)" else " ok")
                return best
            }
            if (hit == null) hit = pick(lrclib("search?track_name=" + enc(track) + "&artist_name=" + enc(artist))?.let { JSONArray(it) }, "search")
            if (hit == null) hit = pick(lrclib("search?q=" + enc("$artist $track"))?.let { JSONArray(it) }, "q")
            val h = hit
            val out = JSONObject()
            if (h == null) out.put("none", true)
            else {
                out.put("instrumental", h.optBoolean("instrumental", false))
                val syn = h.optString("syncedLyrics", "")
                if (syn.isNotEmpty() && syn != "null") {
                    val a = JSONArray()
                    val re = Regex("""^\[(\d+):(\d+(?:\.\d+)?)\]\s?(.*)$""")
                    syn.lines().forEach { ln ->
                        val m = re.find(ln.trim()) ?: return@forEach
                        val ms = (m.groupValues[1].toInt() * 60000 + m.groupValues[2].toDouble() * 1000).toLong()
                        a.put(JSONArray().put(ms).put(m.groupValues[3]))
                    }
                    out.put("synced", a)
                }
                val pl = h.optString("plainLyrics", "")
                if (pl.isNotEmpty() && pl != "null") out.put("plain", JSONArray(pl.lines()))
                if (!out.has("synced") && !out.has("plain") && !out.optBoolean("instrumental")) out.put("none", true)
            }
            out.put("why", why.toString().trimStart(',', ' ')).put("at", System.currentTimeMillis())
            synchronized(lyrCache) { lyrCache[key] = out }
            out
        } catch (e: Exception) {
            JSONObject().put("error", "lyrics: " + (e.message ?: e.javaClass.simpleName)).put("why", why.toString())
        }
    }

    @Volatile private var wxAt = 0L

    /**
     * The weather where the phone is: now and 7 days, from Open-Meteo (free, no key), the place's name from the
     * phone's geocoder in Greek. Kept 20 minutes. { place, current: { t, code, wind, dir }, daily: [ { d, code, max, min, rain } ] }
     */
    /** The phone itself: battery (level, charging, how), the mobile signal (0..4), the network type, the operator. */
    private fun phoneStatus(): JSONObject {
        val o = JSONObject()
        try {
            val bi = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (bi != null) {
                val lv = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1); val sc = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                val st = bi.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1); val pl = bi.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)
                if (lv >= 0 && sc > 0) o.put("bat", Math.round(lv * 100f / sc))
                o.put("chg", st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL)
                o.put("plug", when (pl) { android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; android.os.BatteryManager.BATTERY_PLUGGED_USB -> "usb"; android.os.BatteryManager.BATTERY_PLUGGED_AC -> "ac"; else -> "" })
            }
        } catch (e: Exception) { }
        try {
            val tm = getSystemService(TELEPHONY_SERVICE) as android.telephony.TelephonyManager
            if (Build.VERSION.SDK_INT >= 28) tm.signalStrength?.let { o.put("bars", it.level) }
            o.put("op", tm.networkOperatorName ?: "")
            if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                @Suppress("DEPRECATION")
                val nt = tm.dataNetworkType
                o.put("net", when (nt) {
                    android.telephony.TelephonyManager.NETWORK_TYPE_NR -> "5G"
                    android.telephony.TelephonyManager.NETWORK_TYPE_LTE -> "4G"
                    android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP, android.telephony.TelephonyManager.NETWORK_TYPE_HSPA,
                    android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA, android.telephony.TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
                    android.telephony.TelephonyManager.NETWORK_TYPE_EDGE, android.telephony.TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
                    else -> "" })
            }
        } catch (e: Exception) { }
        return o
    }

    /** The calendar's next 7 days (read only): [{ t0, t1, all, title, where, col }] by start. */
    private fun calendar(): JSONObject {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return JSONObject().put("error", "no calendar permission")
        val now = System.currentTimeMillis()
        val until = now + 7L * 24 * 3600 * 1000
        val uri = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            android.content.ContentUris.appendId(it, now - 12L * 3600 * 1000); android.content.ContentUris.appendId(it, until) }.build()
        val cols = arrayOf("begin", "end", "allDay", "title", "eventLocation", "displayColor")
        val arr = JSONArray()
        return try {
            contentResolver.query(uri, cols, null, null, "begin ASC")?.use { c ->
                while (c.moveToNext() && arr.length() < 40) {
                    val end = c.getLong(1)
                    if (end < now) continue
                    arr.put(JSONObject().put("t0", c.getLong(0)).put("t1", end).put("all", c.getInt(2) == 1)
                        .put("title", c.getString(3) ?: "").put("where", c.getString(4) ?: "").put("col", c.getInt(5)))
                }
            }
            JSONObject().put("events", arr).put("tz", java.util.TimeZone.getDefault().getOffset(now) / 60000)
        } catch (e: Exception) { JSONObject().put("error", "calendar: " + (e.message ?: "")) }
    }

    @Volatile private var mkCache: JSONObject? = null
    @Volatile private var mkAt = 0L
    /** One symbol's day from Yahoo's chart data (15-minute points); throws when it has none. */
    private fun yahoo(sym: String): JSONObject {
        val cn = URL("https://query1.finance.yahoo.com/v8/finance/chart/" + java.net.URLEncoder.encode(sym, "UTF-8") + "?range=1d&interval=15m").openConnection() as HttpURLConnection
        cn.connectTimeout = 8000; cn.readTimeout = 8000
        cn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) MClusterLink")
        val body = cn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val r = JSONObject(body).getJSONObject("chart").getJSONArray("result").getJSONObject(0)
        if (r.getJSONObject("meta").optDouble("regularMarketPrice").isNaN()) throw IllegalStateException("no price for $sym")
        return r
    }

    /** Brent's front month as ICE trades it: month M ends on the last London business day of M-2 (February's on the
     *  one before). Yahoo's name for it: BZ + month letter + year + .NYM (NYMEX's copy of the same contract). */
    private fun brentFront(): String {
        val tz = java.util.TimeZone.getTimeZone("Europe/London")
        val now = java.util.Calendar.getInstance(tz)
        fun lastDay(y: Int, m0: Int, second: Boolean): Int {   // m0: 0..11, the month the contract ends in
            val c = java.util.Calendar.getInstance(tz); c.clear(); c.set(y, m0, 1); c.set(java.util.Calendar.DAY_OF_MONTH, c.getActualMaximum(java.util.Calendar.DAY_OF_MONTH))
            var n = if (second) 2 else 1
            while (true) {
                val dw = c.get(java.util.Calendar.DAY_OF_WEEK)
                if (dw != java.util.Calendar.SATURDAY && dw != java.util.Calendar.SUNDAY) { n--; if (n == 0) break }
                c.add(java.util.Calendar.DAY_OF_MONTH, -1)
            }
            return c.get(java.util.Calendar.DAY_OF_MONTH)
        }
        var y = now.get(java.util.Calendar.YEAR); var m = now.get(java.util.Calendar.MONTH) + 2   // contract month, 0-based, may pass 11
        val ey = y; val em = now.get(java.util.Calendar.MONTH)
        if (now.get(java.util.Calendar.DAY_OF_MONTH) > lastDay(ey, em, m % 12 == 1)) m += 1   // this month's contract ended: the next
        y += m / 12; m %= 12
        return "BZ" + "FGHJKMNQUVXZ"[m] + String.format("%02d", y % 100) + ".NYM"
    }

    /** Prices (Yahoo's public chart data, delayed): Brent, gold, EUR/USD, natural gas; the day's points for Brent. */
    private fun markets(): JSONObject {
        mkCache?.let { if (System.currentTimeMillis() - mkAt < 5 * 60000) return it }
        val list = JSONArray()
        for ((sym0, name) in listOf("BZ=F" to "brent", "GC=F" to "gold", "EURUSD=X" to "eurusd", "NG=F" to "gas")) {
            try {
                // Brent: the contract the news and Investing quote (ICE's front month), not Yahoo's BZ=F, which moves on
                // to the next month weeks early (a dollar or two apart when the curve is steep); BZ=F if that one fails
                val sym = if (name == "brent") brentFront() else sym0
                val cn = try { yahoo(sym) } catch (e: Exception) { if (sym != sym0) yahoo(sym0) else throw e }
                val r = cn
                val m = r.getJSONObject("meta")
                val o = JSONObject().put("id", name).put("price", m.optDouble("regularMarketPrice")).put("prev", m.optDouble("chartPreviousClose", m.optDouble("previousClose")))
                    .put("cur", m.optString("currency", "")).put("t", m.optLong("regularMarketTime") * 1000)
                if (name == "brent") {
                    o.put("sym", r.getJSONObject("meta").optString("symbol", sym))
                    val cl = r.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0)?.optJSONArray("close")
                    val pts = JSONArray()
                    if (cl != null) for (i in 0 until cl.length()) if (!cl.isNull(i)) pts.put(cl.getDouble(i))
                    o.put("day", pts)
                }
                list.put(o)
            } catch (e: Exception) { list.put(JSONObject().put("id", name).put("error", e.message ?: "")) }
        }
        val out = JSONObject().put("items", list)
        mkCache = out; mkAt = System.currentTimeMillis()
        return out
    }

    // ---- the map page: MapTiler's static map around the phone (its key typed in the app), turned heading up, the car
    // a little below the middle. One picture from MapTiler serves while the car stays inside it: a new one only after
    // ~200 m (in town) or when the zoom changes with the speed.
    @Volatile private var gpsFix: Location? = null
    @Volatile private var gpsAsked = 0L
    @Volatile private var gpsListener: android.location.LocationListener? = null
    private fun gpsOn() {
        gpsAsked = System.currentTimeMillis()
        if (gpsListener != null || !hasLocation()) return
        main.post {
            if (gpsListener == null) {
                val lm = getSystemService(LocationManager::class.java)
                if (lm != null) {
                    val l = android.location.LocationListener { loc -> gpsFix = loc }
                    try {
                        @Suppress("MissingPermission")
                        val asked = lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, l, Looper.getMainLooper())
                        gpsListener = l
                        // off again a minute after the car stopped asking (the map page closed)
                        val stop = object : Runnable {
                            override fun run() {
                                if (System.currentTimeMillis() - gpsAsked > 60000) {
                                    try { lm.removeUpdates(l) } catch (e: Exception) { }
                                    gpsListener = null
                                    gpsFix = null
                                } else main.postDelayed(this, 15000)
                            }
                        }
                        main.postDelayed(stop, 15000)
                    } catch (e: Exception) { }
                }
            }
        }
    }

    private val mapLock = Any()
    @Volatile private var mapStyle: String? = null
    @Volatile private var mapErr: String? = null
    private var mapRaw: Bitmap? = null
    private var mapLat = 0.0
    private var mapLon = 0.0
    private var mapZ = 0.0
    private var mapBrg = 0f
    private var geoAt = 0L
    private var geoLat = 0.0
    private var geoLon = 0.0
    private var geoStreet = ""
    private var geoArea = ""

    private fun map(w0: Int, h0: Int, spd: Int): JSONObject {
        synchronized(mapLock) {
            return try { mapNow(w0, h0, spd) } catch (e: Exception) { JSONObject().put("error", "map: " + (e.message ?: e.javaClass.simpleName)) }
        }
    }

    private fun mapNow(w0: Int, h0: Int, spd: Int): JSONObject {
        gpsOn()
        val key = (prefs().getString("maptiler", "") ?: "").trim()
        if (key.isEmpty()) return JSONObject().put("error", "no key")
        val loc = gpsFix ?: lastLocation() ?: return JSONObject().put("error", if (hasLocation()) "no location yet" else "no location permission")
        val w = w0.coerceIn(200, 1000)
        val h = h0.coerceIn(200, 1000)
        val z = when { spd < 35 -> 16.0; spd < 70 -> 15.0; spd < 100 -> 14.0; else -> 13.0 }
        if (loc.hasBearing() && loc.speed > 2f) mapBrg = loc.bearing
        val brg = mapBrg
        val lat = loc.latitude
        val lon = loc.longitude
        val cosl = Math.cos(Math.toRadians(lat))
        val mpp = 78271.517 * cosl / Math.pow(2.0, z)
        val ahead = h * 0.12
        val diag = Math.sqrt((w * w + h * h).toDouble())
        val margin = 220
        val side = Math.min(2048, (diag + 2 * margin).toInt())
        var raw = mapRaw
        var dx = 0.0
        var dy = 0.0
        if (raw != null && mapZ == z) {
            dx = (lon - mapLon) * 111320.0 * cosl / mpp
            dy = -(lat - mapLat) * 111320.0 / mpp
        }
        if (raw == null || mapZ != z || Math.hypot(dx, dy) > margin - ahead - 10) {
            val got = fetchMap(key, lon, lat, z, side) ?: return JSONObject().put("error", mapErr ?: "map")
            raw = got
            mapRaw = got; mapLat = lat; mapLon = lon; mapZ = z
            dx = 0.0; dy = 0.0
        }
        val bm: Bitmap = raw ?: return JSONObject().put("error", "map")
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = android.graphics.Canvas(out)
        cv.drawColor(android.graphics.Color.rgb(22, 26, 33))
        val r = Math.toRadians(brg.toDouble())
        val tx = dx + Math.sin(r) * ahead
        val ty = dy - Math.cos(r) * ahead
        cv.translate(w / 2f, h / 2f)
        cv.rotate(-brg)
        cv.translate((-bm.width / 2.0 - tx).toFloat(), (-bm.height / 2.0 - ty).toFloat())
        cv.drawBitmap(bm, 0f, 0f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        val bo = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 82, bo)
        out.recycle()
        // the street's name, again after ~40 m
        val moved = FloatArray(1)
        Location.distanceBetween(geoLat, geoLon, lat, lon, moved)
        if (System.currentTimeMillis() - geoAt > 8000 && (moved[0] > 40f || geoStreet.isEmpty())) {
            geoAt = System.currentTimeMillis(); geoLat = lat; geoLon = lon
            try {
                @Suppress("DEPRECATION")
                val a = Geocoder(this, Locale("el")).getFromLocation(lat, lon, 1)
                if (a != null && a.isNotEmpty()) {
                    geoStreet = a[0].thoroughfare ?: ""
                    geoArea = a[0].locality ?: a[0].subAdminArea ?: ""
                }
            } catch (e: Exception) { }
        }
        return JSONObject()
            .put("img", android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP))
            .put("street", geoStreet).put("area", geoArea)
            .put("brg", brg.toDouble()).put("carY", (h / 2.0 + ahead) / h).put("mpp", mpp).put("z", z)
            .put("gps", gpsFix != null)
    }

    /** The map around (lon, lat), side x side px, north up, put together from MapTiler's raster tiles (512 px, the free
     * plan has them; its static maps need a paid plan). Tiles kept in memory (as PNG bytes), so a drive over the same
     * streets or a few hundred metres on asks only for the new edge. The first dark style that answers is kept. */
    private val tileCache = object : java.util.LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 400
    }
    /** Where the phone is (its GPS), for the car's map: the place, the heading, the speed, the street (again after ~40 m). */
    /** The news: newsbomb.gr's RSS (all of its news), the newest first, read again at most every 5 minutes.
     *  Each item: t (ms), title, desc (the feed's own short summary, as plain text). */
    @Volatile private var newsCache: JSONObject? = null
    @Volatile private var newsAt = 0L
    private fun news(): JSONObject {
        val c0 = newsCache
        if (c0 != null && System.currentTimeMillis() - newsAt < 5 * 60000L) return c0
        return try {
            var u = URL("https://www.newsbomb.gr/oles-oi-eidhseis?format=feed&type=rss")
            var cn = u.openConnection() as HttpURLConnection
            for (hop in 0 until 3) {
                cn.connectTimeout = 8000; cn.readTimeout = 10000; cn.instanceFollowRedirects = false
                cn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) MClusterLink")
                val rc = cn.responseCode
                if (rc in 300..399) { u = URL(u, cn.getHeaderField("Location") ?: break); cn.disconnect(); cn = u.openConnection() as HttpURLConnection; continue }
                break
            }
            if (cn.responseCode != 200) throw IllegalStateException("http " + cn.responseCode)
            val items = JSONArray()
            cn.inputStream.use { ins ->
                val xp = android.util.Xml.newPullParser()
                xp.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                xp.setInput(ins, null)
                val df = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US)
                var inItem = false; var tag = ""; var title = ""; var desc = ""; var date = ""
                var ev = xp.eventType
                while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && items.length() < 20) {
                    when (ev) {
                        org.xmlpull.v1.XmlPullParser.START_TAG -> { tag = xp.name; if (tag == "item") { inItem = true; title = ""; desc = ""; date = "" } }
                        org.xmlpull.v1.XmlPullParser.TEXT -> if (inItem) when (tag) {
                            "title" -> title += xp.text ?: ""
                            "description" -> desc += xp.text ?: ""
                            "pubDate" -> date += xp.text ?: ""
                        }
                        org.xmlpull.v1.XmlPullParser.END_TAG -> {
                            if (xp.name == "item" && inItem) {
                                inItem = false
                                fun plain(h: String) = android.text.Html.fromHtml(h, android.text.Html.FROM_HTML_MODE_LEGACY).toString()
                                    .replace('\uFFFC', ' ').replace(Regex("\\s+"), " ").trim()
                                val t = try { df.parse(date.trim())?.time ?: 0L } catch (x: Exception) { 0L }
                                var d = plain(desc); if (d.length > 300) d = d.substring(0, 300)
                                if (title.isNotBlank()) items.put(JSONObject().put("t", t).put("title", plain(title)).put("desc", d))
                            }
                            tag = ""
                        }
                    }
                    ev = xp.next()   // (CDATA and entities come merged into TEXT)
                }
            }
            cn.disconnect()
            val j = JSONObject().put("items", items)
            newsCache = j; newsAt = System.currentTimeMillis(); j
        } catch (x: Exception) {
            c0 ?: JSONObject().put("error", x.message ?: "news").put("items", JSONArray())
        }
    }

    private fun gpsNow(): JSONObject {
        gpsOn()
        val loc = gpsFix ?: lastLocation() ?: return JSONObject().put("error", if (hasLocation()) "no location yet" else "no location permission")
        if (loc.hasBearing() && loc.speed > 1.5f) mapBrg = loc.bearing
        val moved = FloatArray(1)
        Location.distanceBetween(geoLat, geoLon, loc.latitude, loc.longitude, moved)
        if (System.currentTimeMillis() - geoAt > 8000 && (moved[0] > 40f || geoStreet.isEmpty())) {
            geoAt = System.currentTimeMillis(); geoLat = loc.latitude; geoLon = loc.longitude
            try {
                @Suppress("DEPRECATION")
                val a = Geocoder(this, Locale("el")).getFromLocation(loc.latitude, loc.longitude, 1)
                if (a != null && a.isNotEmpty()) { geoStreet = a[0].thoroughfare ?: ""; geoArea = a[0].locality ?: a[0].subAdminArea ?: "" }
            } catch (e: Exception) { }
        }
        return JSONObject().put("lat", loc.latitude).put("lon", loc.longitude).put("brg", mapBrg.toDouble())
            .put("spd", if (loc.hasSpeed()) loc.speed.toDouble() else 0.0).put("acc", if (loc.hasAccuracy()) loc.accuracy.toDouble() else 0.0)
            .put("age", (System.currentTimeMillis() - loc.time).coerceAtLeast(0L)).put("fix", gpsFix != null)
            .put("street", geoStreet).put("area", geoArea)
    }

    /** One tile's PNG bytes, from the memory or MapTiler. */
    private fun tileBytes(key: String, st: String, z: Int, x: Int, y: Int): ByteArray? {
        val n = 1 shl z
        if (z < 0 || z > 20 || y < 0 || y >= n) return null
        val xx = ((x % n) + n) % n
        val ck = "$st/$z/$xx/$y"
        synchronized(tileCache) { tileCache[ck] }?.let { return it }
        val cn = URL("https://api.maptiler.com/maps/$st/$z/$xx/$y.png?key=" + java.net.URLEncoder.encode(key, "UTF-8")).openConnection() as HttpURLConnection
        cn.connectTimeout = 8000
        cn.readTimeout = 12000
        cn.setRequestProperty("User-Agent", "MClusterLink/1.0 (personal car display)")
        if (cn.responseCode != 200) { cn.disconnect(); return null }
        val got = cn.inputStream.use { it.readBytes() }
        cn.disconnect()
        synchronized(tileCache) { tileCache[ck] = got }
        return got
    }

    private fun tile(key: String, st: String, z: Int, x: Int, y: Int): Bitmap? {
        val n = 1 shl z
        if (y < 0 || y >= n) return null
        val xx = ((x % n) + n) % n
        val ck = "$st/$z/$xx/$y"
        val kept: ByteArray? = synchronized(tileCache) { tileCache[ck] }
        val bytes: ByteArray = kept ?: run {
            val cn = URL("https://api.maptiler.com/maps/$st/$z/$xx/$y.png?key=" + java.net.URLEncoder.encode(key, "UTF-8")).openConnection() as HttpURLConnection
            cn.connectTimeout = 8000
            cn.readTimeout = 12000
            cn.setRequestProperty("User-Agent", "MClusterLink/1.0 (personal car display)")
            val code = cn.responseCode
            if (code != 200) { cn.disconnect(); throw java.io.IOException("MapTiler $code") }
            val got = cn.inputStream.use { it.readBytes() }
            cn.disconnect()
            synchronized(tileCache) { tileCache[ck] = got }
            got
        }
        return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun fetchMap(key: String, lon: Double, lat: Double, z: Double, side: Int): Bitmap? {
        val zi = z.toInt()
        val world = 512.0 * (1 shl zi)
        val latR = Math.toRadians(lat)
        val px = (lon + 180.0) / 360.0 * world
        val py = (1.0 - Math.log(Math.tan(latR) + 1.0 / Math.cos(latR)) / Math.PI) / 2.0 * world
        val x0 = px - side / 2.0
        val y0 = py - side / 2.0
        val styles = mapStyle?.let { listOf(it) } ?: listOf("streets-v2-dark", "streets-v4-dark", "dataviz-dark", "basic-v2-dark", "streets-v2")
        for (st in styles) {
            try {
                val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                val cv = android.graphics.Canvas(out)
                cv.drawColor(android.graphics.Color.rgb(22, 26, 33))
                val tx0 = Math.floor(x0 / 512.0).toInt()
                val ty0 = Math.floor(y0 / 512.0).toInt()
                val tx1 = Math.floor((x0 + side) / 512.0).toInt()
                val ty1 = Math.floor((y0 + side) / 512.0).toInt()
                for (ty in ty0..ty1) for (tx in tx0..tx1) {
                    val b = tile(key, st, zi, tx, ty) ?: continue
                    cv.drawBitmap(b, (tx * 512.0 - x0).toFloat(), (ty * 512.0 - y0).toFloat(), null)
                    b.recycle()
                }
                mapStyle = st
                mapErr = null
                return out
            } catch (e: Exception) {
                mapErr = if ((e.message ?: "").startsWith("MapTiler")) e.message else "MapTiler: " + (e.message ?: e.javaClass.simpleName)
            }
        }
        return null
    }

    private fun weather(): JSONObject {
        val c = wxCache
        if (c != null && System.currentTimeMillis() - wxAt < 20 * 60000) return c
        val loc = lastLocation() ?: return JSONObject().put("error", if (hasLocation()) "no location yet" else "no location permission")
        return try {
            val u = URL("https://api.open-meteo.com/v1/forecast?latitude=" + "%.3f".format(Locale.US, loc.latitude) +
                "&longitude=" + "%.3f".format(Locale.US, loc.longitude) +
                "&current=temperature_2m,weather_code,wind_speed_10m,wind_direction_10m" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&hourly=temperature_2m,weather_code,precipitation_probability,wind_speed_10m,wind_direction_10m&timezone=auto&forecast_days=7")
            val cn = u.openConnection() as HttpURLConnection
            cn.connectTimeout = 8000; cn.readTimeout = 8000
            val body = cn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val j = JSONObject(body)
            val cur = j.getJSONObject("current"); val d = j.getJSONObject("daily")
            val days = JSONArray()
            val n = d.getJSONArray("time").length()
            for (i in 0 until n) {
                days.put(JSONObject()
                    .put("d", d.getJSONArray("time").getString(i))
                    .put("code", d.getJSONArray("weather_code").optInt(i))
                    .put("max", d.getJSONArray("temperature_2m_max").optDouble(i))
                    .put("min", d.getJSONArray("temperature_2m_min").optDouble(i))
                    .put("rain", d.getJSONArray("precipitation_probability_max").optInt(i))
                    .put("parts", parts(j.optJSONObject("hourly"), i)))
            }
            var place = ""
            try {
                @Suppress("DEPRECATION")
                val a = Geocoder(this, Locale("el")).getFromLocation(loc.latitude, loc.longitude, 1)
                if (a != null && a.isNotEmpty()) place = a[0].locality ?: a[0].subAdminArea ?: a[0].adminArea ?: ""
            } catch (e: Exception) { }
            val out = JSONObject().put("place", place).put("daily", days).put("current", JSONObject()
                .put("t", cur.optDouble("temperature_2m")).put("code", cur.optInt("weather_code"))
                .put("wind", cur.optDouble("wind_speed_10m")).put("dir", cur.optDouble("wind_direction_10m")))
            wxCache = out; wxAt = System.currentTimeMillis()
            out
        } catch (e: Exception) {
            c ?: JSONObject().put("error", "weather: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** Day i's morning, noon, afternoon and night (09, 13, 17, 21 o'clock) from Open-Meteo's hourly figures. */
    private fun parts(h: JSONObject?, i: Int): JSONArray {
        val out = JSONArray()
        if (h == null) return out
        val t = h.optJSONArray("temperature_2m"); val co = h.optJSONArray("weather_code"); val pr = h.optJSONArray("precipitation_probability")
        val ws = h.optJSONArray("wind_speed_10m"); val wd = h.optJSONArray("wind_direction_10m")
        for (hr in intArrayOf(9, 13, 17, 21)) {
            val k = i * 24 + hr
            if (t == null || k >= t.length()) break
            out.put(JSONObject().put("t", t.optDouble(k)).put("code", co?.optInt(k) ?: 0).put("rain", pr?.optInt(k) ?: 0)
                .put("wind", ws?.optDouble(k) ?: 0.0).put("dir", wd?.optDouble(k) ?: 0.0))
        }
        return out
    }

    private fun picture(raw: String): ByteArray? {
        val r = remote ?: return null
        if (raw.isEmpty() || !r.isConnected) return null
        val (bmp, _) = await<Bitmap> { ok, fail ->
            r.imagesApi.getImage(ImageUri(raw), Image.Dimension.THUMBNAIL).setResultCallback { ok(it) }.setErrorCallback { fail(it) }
        }
        if (bmp == null) return null
        val s = Bitmap.createScaledBitmap(bmp, 96, 96, true)
        val o = ByteArrayOutputStream()
        s.compress(Bitmap.CompressFormat.JPEG, 80, o)
        return o.toByteArray()
    }
}


/**
 * The mail: the notifications of Outlook (and Gmail, if it is there) on the phone, kept while the app runs.
 * Each: t (ms), from (the sender), subject, text (the start of the message, as much as the notification has),
 * unread (true while the notification is still on the phone). Needs "Notification access" for M Cluster Link
 * (Settings > Notifications > Device & app notifications); without it /mail answers error "access".
 * Declared in AndroidManifest.xml (inside <application>):
 *   <service android:name=".MailListener" android:exported="true"
 *       android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
 *     <intent-filter><action android:name="android.service.notification.NotificationListenerService" /></intent-filter>
 *   </service>
 */
class MailListener : android.service.notification.NotificationListenerService() {
    companion object {
        private val APPS = setOf("com.microsoft.office.outlook", "com.google.android.gm")
        private val items = java.util.ArrayList<JSONObject>()     // the newest first, at most 30
        @Volatile var connected = false

        fun snapshot(ctx: android.content.Context): JSONObject {
            val ok = (android.provider.Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: "").contains(ctx.packageName)
            val arr = JSONArray()
            synchronized(items) { items.take(20).forEach { arr.put(it) } }
            val j = JSONObject().put("items", arr)
            if (!ok) j.put("error", "access")
            return j
        }
        private fun put(key: String, t: Long, from: String, subject: String, text: String) {
            synchronized(items) {
                val i = items.indexOfFirst { it.optString("key") == key }
                val o = JSONObject().put("key", key).put("t", t).put("from", from).put("subject", subject).put("text", text).put("unread", true)
                if (i >= 0) items.removeAt(i)
                items.add(0, o)
                while (items.size > 30) items.removeAt(items.size - 1)
            }
        }
        private fun read(key: String) { synchronized(items) { items.filter { it.optString("key") == key }.forEach { it.put("unread", false) } } }
    }

    override fun onListenerConnected() {
        connected = true
        try { activeNotifications?.forEach { onNotificationPosted(it) } } catch (e: Exception) { /* none */ }
    }
    override fun onListenerDisconnected() { connected = false }

    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification?) {
        if (sbn == null || sbn.packageName !in APPS) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return       // the "3 new emails" summary: the single ones come too
        val x = n.extras ?: return
        val from = x.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: return
        val subject = x.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        var text = x.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
        if (text.startsWith(subject)) text = text.substring(subject.length).trim()     // the big text is the subject, then the start of the mail
        if (text.length > 1200) text = text.substring(0, 1200)
        put(sbn.key, if (sbn.postTime > 0) sbn.postTime else System.currentTimeMillis(), from, subject, text)
    }

    override fun onNotificationRemoved(sbn: android.service.notification.StatusBarNotification?) {
        if (sbn != null && sbn.packageName in APPS) read(sbn.key)
    }
}
