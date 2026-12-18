package com.brxdy22.zapp

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.*
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.content.pm.ResolveInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.text.InputType
import android.util.Log
import android.widget.EditText
import android.widget.LinearLayout
import org.json.JSONObject

/** Zapp TV: full-screen WebView locked to the paired Zapp server, pairing screen, launcher rows, settings. */
private const val HOLD_MS = 600L
private const val TAG = "Zapp"
// Launcher deep links (Rows.kt): exact shapes only, mapped to the web routes
// 0.9.5: zapp://live/<cid>/full = open that channel full screen at once (native player, no guide flash)
private val DEEP = Regex("^zapp://(?:vod/(movie|episode)/(\\d{1,15})/play|live(?:/(\\d{1,9})(/full)?)?)$")

/** Web route (#/...) of a launcher deep link, else null. */
fun routeOf(u: String?): String? {
    val m = DEEP.matchEntire(u ?: return null) ?: return null
    val (k, id, cid, full) = m.destructured
    return when { k.isNotEmpty() -> "#/vod/$k/$id/play"; cid.isNotEmpty() -> "#/live/$cid$full"; else -> "#/live" }
}

/** DOM key name for a remote media key the web page handles (forwarded by dispatchKeyEvent), else null. */
fun mediaKeyName(code: Int): String? = when (code) {
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "MediaPlayPause"
    KeyEvent.KEYCODE_MEDIA_PLAY -> "MediaPlay"
    KeyEvent.KEYCODE_MEDIA_PAUSE -> "MediaPause"
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "MediaFastForward"
    KeyEvent.KEYCODE_MEDIA_REWIND -> "MediaRewind"
    KeyEvent.KEYCODE_MEDIA_NEXT -> "MediaTrackNext"
    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "MediaTrackPrevious"
    else -> null
}

/** JS that sends one key event (keydown / keyup) to the focused element, bubbling like a real key. name: a mediaKeyName. */
fun keyJs(name: String, down: Boolean, repeat: Boolean): String =
    "(function(){var t=document.activeElement||document.body;t.dispatchEvent(new KeyboardEvent(" +
        "'${if (down) "keydown" else "keyup"}',{key:'$name',bubbles:true,cancelable:true,repeat:$repeat}))})()"

/**
 * Screen keep-on rule (FLAG_KEEP_SCREEN_ON). Until the page has spoken (an old server without ZappApp.awake, the
 * pairing / error screens, a page still loading) the screen stays on as before; once it has, only while the page
 * says something plays (live, VOD, trailer), so a paused player or an idle menu lets the TV dim / screensaver.
 */
class KeepAwake {
    private var spoke = false
    private var playing = false
    private var nativeOn = false
    /** The page's word (window.ZappApp.awake). */
    fun page(on: Boolean) { spoke = true; playing = on }
    /** 0.8.0: the native player plays (or buffers to play): screen stays on whatever the page said. */
    fun native(on: Boolean) { nativeOn = on }
    /** A new page starts loading: back to on until it speaks. */
    fun reset() { spoke = false; playing = false }
    val keepOn: Boolean get() = !spoke || playing || nativeOn
    /** 1.1 self-update: the page has said nothing plays and the native player is off (unknown = not idle). */
    val idle: Boolean get() = spoke && !playing && !nativeOn
}

class MainActivity : Activity() {
    @Volatile private var baseUa: String? = null
    private val capsCache = CapsCache { Caps.json(CapsProbe.facts(applicationContext, baseUa)) }
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var msg: TextView
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var failed = false
    private var errUrl: String? = null // main-frame URL that just got an HTTP 5xx
    private var retryUrl: String? = null // what OK on the error screen loads again (keeps a deep link's route)
    private var clearHist = false // a fresh load (server switch, unpair, retry): drop older history once it is in
    private var sslFail = false // the error screen shows a refused TLS certificate
    private lateinit var pair: PairView
    private val store by lazy { Store(this) }
    private val ui = Handler(Looper.getMainLooper())
    private val keep = KeepAwake()
    @Volatile private var pairGen = 0   // bump to cancel a running pairing loop
    private val recheck = object : Runnable {
        override fun run() { validate(); ui.postDelayed(this, 5 * 60_000L) }
    }

    // Back key: short press = one web step on the key up; held HOLD_MS = the "What do you want to do?" menu
    private var backDown = false
    private var backHeld = false
    private val backHold = Runnable { holdBack() }

    private val prefs by lazy { getSharedPreferences("zapp", MODE_PRIVATE) }
    private var pendingRoute: String? = null  // deep link waiting for the first page load
    private var dialog: AlertDialog? = null    // the one settings / confirm dialog on screen
    private val hdr = mapOf("X-Zapp-App" to Nav.appHeader(BuildConfig.VERSION_NAME))
    private var np: NativePlayer? = null // 0.8.0: created on the first native open, never at start
    private var resumed = false

    // Update from the Zapp server (SelfUpdate). 1.3: web-only trigger (requested + approved in Zapp), no TV-side
    // update UI. idle = resumed, nothing plays, no full-screen video, no dialog
    private val updHost = object : SelfUpdate.Host {
        override fun idle() = resumed && !isFinishing && keep.idle && customView == null && dialog?.isShowing != true
        override fun post(r: Runnable) { ui.post(r) }
    }
    private val updIdle = Runnable { if (updHost.idle() && SelfUpdate.waiting) SelfUpdate.kick(this, updHost) }

    /** Native player flag (per device; 0.8.2: unset = Native, the main player; an explicit Web / Native choice and the
     *  3-failures-in-24 h auto-off are kept) and an https hostname server. */
    // 1.5: engine from Zapp (/me tv_config, cached as cfg_engine) when known, else the old local choice; 3 failures
    // in 24 h = off until they age out (no permanent auto-off)
    private fun npWant(): Boolean = TvCfg.nativeWanted(prefs.getString("cfg_engine", null),
        if (prefs.contains("np")) prefs.getBoolean("np", true) else null, prefs.getBoolean("np_auto_off", false),
        prefs.getString("np_fails", null), System.currentTimeMillis())
    private fun npOn(): Boolean = npWant() && NpCore.baseOk(srv())

    /** One engine failure: true when this one turned native off (3 in 24 h; expires as they age out). */
    private fun npFailed(): Boolean {
        val now = System.currentTimeMillis()
        val s = NpFails.add(prefs.getString("np_fails", null), now)
        prefs.edit().putString("np_fails", s).apply()
        return NpFails.tripped(s, now)
    }

    private var npRectEarly: NpCore.Cmd.Rect? = null

    /** The one native player, built on first need (open or warm). Passthrough / AFR: Zapp's cfg cache, else local. */
    private fun npGet(): NativePlayer = np ?: NativePlayer(this, root, web, ::npEmit, { npFailed() },
        { on -> keep.native(on); applyAwake() }, Nav.appHeader(BuildConfig.VERSION_NAME),
        { NpCore.ptOff(prefs.getString("pt", null)) }, { prefs.getString("afr", null) ?: "vod" },
        cfgPt = { prefs.getString("cfg_pt", null) }, cfgAfr = { prefs.getString("cfg_afr", null) })
        .also { np = it; it.rect(npRectEarly); npRectEarly = null }

    /** 1.5: 3 s after a Zapp page finished, warm the native player (NativePlayer.warm skips Fire / lowRam). */
    private val npWarm = Runnable {
        if (!isFinishing && resumed && !failed && web.visibility == View.VISIBLE && npOn()) try { npGet().warm() }
            catch (e: Throwable) { Log.w(TAG, "warm skipped: ${e.javaClass.simpleName}") }
    }

    private fun npRun(c: NpCore.Cmd) {
        if (isFinishing) return
        if (c is NpCore.Cmd.Open) {
            val b = srv()
            if (!npOn() || b == null) { npEmit(NpEv.error(c.id, "disabled", 0, "", true, true, "")); return }
            npGet().open(c, b, store.token)
        } else if (c is NpCore.Cmd.Warm) { if (npOn()) npGet().warm() } // 1.5: web cmd warm (npVer 10)
        else if (c is NpCore.Cmd.Rect && np == null) npRectEarly = c // 1.4: rect before the first open ever
        else { if (c is NpCore.Cmd.Stop) npRectEarly = null; np?.run(c) }
    }

    /** ZappApp.np body (JavaBridge thread, or the UI thread for the test aid): check, then run on the UI thread. */
    private fun npCmd(json: String?): String {
        val c = NpCore.parse(json)
        if (c is NpCore.Cmd.Bad) return NpEv.reply(c.why)
        if (c is NpCore.Cmd.Open) {
            if (!npOn()) return NpEv.reply("disabled")
            if (NpCore.resolve(srv(), c.path) == null) return NpEv.reply("origin")
        }
        ui.post { npRun(c) }
        return NpEv.reply(null)
    }

    /**
     * 0.9.1 adb test aid (ZappTestReceiver, UI thread): state | eval | key | np | focus, each answer one
     * JSON line via [out]. Only runs when adb sends a broadcast; reads, or does what a remote / the page would.
     */
    /** 0.9.3 test aid: native prefs as stored (np null = unset = Native). */
    private fun npPrefs(): JSONObject = JSONObject()
        .put("np", if (prefs.contains("np")) prefs.getBoolean("np", true) else JSONObject.NULL)
        .put("np_auto_off", prefs.getBoolean("np_auto_off", false))
        .put("np_fails", prefs.getString("np_fails", null) ?: "")
        .put("cfg", JSONObject().put("engine", prefs.getString("cfg_engine", null) ?: JSONObject.NULL)
            .put("pt", prefs.getString("cfg_pt", null) ?: JSONObject.NULL)
            .put("afr", prefs.getString("cfg_afr", null) ?: JSONObject.NULL))
        .safe("npOn") { npOn() }

    internal fun testCmd(cmd: String, arg: String?, out: (String) -> Unit) {
        fun js(src: String) {
            if (web.url == null) { out(ZappTestCore.line(cmd, false, "err", "no page")); return }
            web.evaluateJavascript(src) { r -> out(ZappTestCore.line(cmd, true, "r", ZappTestCore.clip(r))) }
        }
        when (cmd) {
            // 0.9.2: each field on its own (a throw -> "<field>_err" with the top 3 frames, the rest still reported)
            "state" -> out(ZappTestCore.line(cmd, true, "s", JSONObject()
                .put("app", BuildConfig.VERSION_NAME).put("vc", BuildConfig.VERSION_CODE).put("npVer", NpCore.VER)
                .safe("npOn") { npOn() }.safe("route") { web.url?.substringAfter('#', "")?.take(200) }
                .safe("engine") { np?.let { if (it.playing) "native" else "idle" } ?: "none" }
                .safe("np") { np?.testState() }))
            "eval" -> js(arg ?: "")
            "focus" -> js("(function(){var e=document.activeElement;return e?e.outerHTML.slice(0,800):null})()")
            "np" -> out(ZappTestCore.line(cmd, true, "r", npCmd(arg)))
            // 0.9.3: native on|off|reset = the settings choice (np pref; np_fails + np_auto_off cleared); prefs = read them
            "native" -> {
                val v = ZappTestCore.nativeArg(arg)
                val e = prefs.edit().remove("np_fails").remove("np_auto_off")
                when (v) { "on" -> e.putBoolean("np", true); "off" -> e.putBoolean("np", false) }
                e.apply()
                if (v == "off") npKill("off")
                out(ZappTestCore.line(cmd, true, "r", npPrefs()))
            }
            "prefs" -> out(ZappTestCore.line(cmd, true, "r", npPrefs()))
            "key" -> {
                val n = ZappTestCore.keyName(arg)
                val code = when { n == null -> 0; n[0].isDigit() -> n.toInt(); else -> KeyEvent.keyCodeFromString(n) }
                if (code <= 0) { out(ZappTestCore.line(cmd, false, "err", "bad key")); return }
                val t = SystemClock.uptimeMillis()
                fun ev(a: Int) = KeyEvent(t, SystemClock.uptimeMillis(), a, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                    InputDevice.SOURCE_KEYBOARD)
                val d = dispatchKeyEvent(ev(KeyEvent.ACTION_DOWN))
                val u = dispatchKeyEvent(ev(KeyEvent.ACTION_UP))
                out(ZappTestCore.line(cmd, true, "r", JSONObject().put("key", n).put("code", code).put("down", d).put("up", u)))
            }
        }
    }

    private fun npEmit(json: String) {
        if (web.url != null) web.evaluateJavascript(NpEv.js(json), null)
    }

    /**
     * 0.8.1: final resume report on onStop (JS timers pause with the WebView). Position read here on the UI
     * thread; POST off the main thread, https Zapp origin only, 5 s timeouts, no retry, never throws.
     */
    private fun npResume() {
        val body = np?.resumeBody() ?: return
        val url = NpCore.resolve(srv(), NpCore.RESUME_PATH) ?: return
        val base = srv(); val t = store.token ?: return
        if (!NpCore.allowed(base, url)) return
        val app = Nav.appHeader(BuildConfig.VERSION_NAME)
        Thread {
            try {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                try {
                    c.requestMethod = "POST"; c.connectTimeout = 5000; c.readTimeout = 5000
                    c.instanceFollowRedirects = false; c.useCaches = false
                    c.setRequestProperty("Authorization", "Bearer $t")
                    c.setRequestProperty("X-Zapp-App", app); c.setRequestProperty("User-Agent", app)
                    c.setRequestProperty("Content-Type", "application/json")
                    c.doOutput = true
                    c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    c.responseCode
                } finally { c.disconnect() }
            } catch (_: Throwable) {}
        }.start()
    }

    /** App-side end of native play: page change, renderer gone, unpair, onStop, onDestroy. */
    private fun npKill(why: String?) { np?.release(why); keep.native(false) }

    /** Server base: saved in-app setting, else the build default; null = not set yet (first run asks). */
    private fun srv(): String? = Nav.effective(prefs.getString("url", null), BuildConfig.ZAPP_URL)

    /** Switch server (in-app setting or a confirmed intent): sign out of the old one, its rows go, load the new one. */
    private fun setServer(u: String) {
        if (u == srv()) { begin(); return }
        store.token = null; setCookie(null); cacheCfg(null)
        Thread { Rows.clearAll(applicationContext) }.start()
        prefs.edit().putString("url", u).apply()
        failed = false; sslFail = false; msg.visibility = View.GONE; retryUrl = null
        web.loadUrl("about:blank")
        begin()
    }

    /**
     * An intent / adb "url" extra never switches the server on its own: an in-app dialog asks first (another app
     * cannot point the WebView elsewhere). The same server as now: nothing to ask.
     */
    private fun askUrl(raw: String?) {
        val u = Nav.parseServer(raw)
        if (u == null) { Log.w(TAG, "url extra ignored: not an http(s) server address"); return }
        if (u == srv()) return
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("Use this Zapp server?")
            .setMessage("$u\n\n" + if (srv() == null) "Zapp TV will connect to this server." else "This TV signs out of ${srv()} and pairs with the new server.")
            .setPositiveButton("Use it") { d, _ -> d.dismiss(); dialog = null; setServer(u) }
            .setNegativeButton("Keep current") { d, _ -> d.dismiss(); dialog = null; begin() }
            .setOnCancelListener { dialog = null; begin() }
            .show()
            .also { it.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus() } // safe default: keep the current server
    }

    /**
     * In-app settings (1.5 slim): server address, "Unpair this TV" (paired only) and the version. Player, passthrough
     * and frame-rate match are managed from Zapp (Settings > TVs); old local prefs stay as the fallback.
     * first = no server yet (Back exits).
     */
    private fun showSettings(first: Boolean) {
        if (isFinishing) return
        dialog?.dismiss()
        val pad = (24 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val field = EditText(this).apply {
            setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://zapp.example.com"; setText(srv() ?: "https://")
            setSelection(text.length)
        }
        box.addView(TextView(this).apply { text = "Zapp server address" })
        box.addView(field)
        box.addView(TextView(this).apply {
            text = "Zapp TV ${BuildConfig.VERSION_NAME}  ·  managed from Zapp"
            setPadding(0, pad / 2, 0, 0)
        })
        val paired = !first && store.token != null
        val d = AlertDialog.Builder(this)
            .setTitle(if (first) "Set up Zapp TV" else "Server & pairing")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save", null)
            .setNegativeButton(if (first) "Exit" else "Cancel") { di, _ -> di.dismiss() }
            .apply { if (paired) setNeutralButton("Unpair this TV", null) }
            .setOnDismissListener { if (dialog === it) dialog = null }
            .setOnCancelListener { if (first) finish() }
            .create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { d.dismiss(); if (first) finish() }
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val u = Nav.parseServer(field.text.toString())
                if (u == null) { field.error = "Not a server address (example: https://zapp.example.com)"; return@setOnClickListener }
                d.dismiss()
                setServer(u)
            }
            if (paired) d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { d.dismiss(); askUnpair() }
        }
        dialog = d
        d.show()
    }

    /** 1.5: confirm, then unpair at once here; the server is told best effort (DELETE /api/device/me) in the back. */
    private fun askUnpair() {
        if (isFinishing) return
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("Unpair this TV?")
            .setMessage("This TV signs out of ${srv() ?: "Zapp"}. To use it again, pair it with a new code.")
            .setPositiveButton("Unpair") { di, _ ->
                di.dismiss(); dialog = null
                val b = srv(); val t = store.token
                if (b != null && t != null) Thread {
                    try { Api.forget(b, t) } catch (e: Exception) { Log.i(TAG, "unpair: server not told (${e.javaClass.simpleName})") }
                }.start()
                unpair()
            }
            .setNegativeButton("Cancel") { di, _ -> di.dismiss(); dialog = null }
            .setOnCancelListener { dialog = null }
            .show()
            .also { it.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus() } // safe default: stay paired
    }

    /** Update check-in off the main thread (app start / resume, at most every 10 min unless forced), then act. 1.3:
     *  acts only on an update Zapp requested and approved for this TV. */
    private fun updCheck(force: Boolean) {
        if (store.token == null) return
        val app = applicationContext
        Thread {
            SelfUpdate.check(app, force)
            ui.post { if (!isFinishing) SelfUpdate.kick(this, updHost) }
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (BuildConfig.DEBUG) ZappTestHook.act = java.lang.ref.WeakReference(this) // adb test aid, debug builds only (weak)
        applyAwake() // on until the page says nothing plays (KeepAwake)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            // No setLayerType(HARDWARE): Fire TV plays video on a SurfaceView under the window and the page
            // punches a see-through hole for it; an offscreen layer fills the hole (black picture, audio only).
            isFocusable = true
            requestFocus()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                baseUa = userAgentString
                userAgentString = "$baseUa ZappTV/${BuildConfig.VERSION_NAME}"
            }
            webViewClient = object : WebViewClient() {
                // Navigation lock: only the Zapp server's own origin loads in here (it holds the ZappApp bridge);
                // other web links open in another app, anything else (intent:, file:, javascript:) is blocked.
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    if (!r.isForMainFrame) return false
                    val u = r.url?.toString()
                    return when (Nav.decide(srv() ?: return true, u)) {
                        Nav.Go.STAY -> false
                        Nav.Go.EXTERNAL -> { openOutside(u!!); true }
                        Nav.Go.BLOCK -> { Log.w(TAG, "blocked navigation to a non-web link"); true }
                    }
                }
                // Proxy / server trouble on the page itself (502/503/504 while Zapp starts): our screen, not the raw page
                override fun onReceivedHttpError(v: WebView, r: WebResourceRequest, e: WebResourceResponse) {
                    if (r.isForMainFrame && e.statusCode >= 500) { errUrl = r.url?.toString(); showError(e.statusCode) }
                }
                // The HTTP error arrives with the headers, before onPageStarted of that same page: keep it failed
                override fun onPageStarted(v: WebView, u: String?, f: android.graphics.Bitmap?) {
                    if (u != errUrl) failed = false
                    errUrl = null
                    npKill(null) // a new page: no orphan native player under it
                    ui.removeCallbacks(npWarm)
                    keep.reset(); applyAwake()
                }
                override fun onPageFinished(v: WebView, u: String?) {
                    if (failed) return
                    msg.visibility = View.GONE
                    val b = srv()
                    if (b != null && Nav.sameOrigin(b, u)) {
                        retryUrl = null
                        // about:blank / the old server's pages stay behind a fresh load: Back must never reach them
                        if (clearHist) { clearHist = false; v.clearHistory() }
                        ui.removeCallbacks(npWarm); if (npOn()) ui.postDelayed(npWarm, 3_000L) // 1.5
                    }
                }
                // TLS certificate trouble: never proceed (cancel, as the default does); our error screen, not a blank page
                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(v: WebView, h: SslErrorHandler, e: android.net.http.SslError) {
                    h.cancel()
                    val b = srv()
                    if (b != null && Nav.sameOrigin(b, e.url)) { errUrl = e.url; showError(-1) }
                }
                // Renderer killed (low memory while the TV slept, a WebView update): this WebView is dead; without
                // this the whole app is killed. Start the activity again (fresh WebView, same URL and token).
                @android.annotation.TargetApi(26)
                override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean {
                    ui.post { npKill(null); if (!isFinishing) recreate() }
                    return true
                }
                override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                    if (r.isForMainFrame) showError(0)
                }
            }
            addJavascriptInterface(Bridge(), "ZappApp")
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(v: View, cb: CustomViewCallback) {
                    customView = v; customCb = cb
                    root.addView(v, ViewGroup.LayoutParams(-1, -1))
                    web.visibility = View.GONE
                }
                override fun onHideCustomView() {
                    customView?.let { root.removeView(it) }
                    customView = null
                    customCb?.onCustomViewHidden(); customCb = null
                    web.visibility = View.VISIBLE
                    web.requestFocus()
                }
            }
        }
        msg = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 28f; gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#111418")) // covers the raw error page underneath
            setPadding(96, 48, 96, 48)
            visibility = View.GONE
        }
        root.addView(web, ViewGroup.LayoutParams(-1, -1))
        root.addView(msg, ViewGroup.LayoutParams(-1, -1))
        pair = PairView(this).apply { visibility = View.GONE }
        root.addView(pair, ViewGroup.LayoutParams(-1, -1))
        setContentView(root)
        hideBars()
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG) // chrome://inspect in debug builds only
        pendingRoute = routeOf(intent?.dataString)
        CookieManager.getInstance().setAcceptCookie(true)
        // No begin() here: onResume (always next) runs it once (cold start = one page load / one pair/start)
        intent?.getStringExtra("url")?.let { askUrl(it) }
        val app = applicationContext
        Thread { RowsWorker.schedule(app); SelfUpdate.reportInstalledIfPending(app) }.start()
    }

    /** Server error screen: code 0 = unreachable / offline, -1 = TLS certificate refused, else the HTTP status. OK retries. */
    private fun showError(code: Int) {
        // the load error that follows a refused certificate keeps the certificate text
        if (code == 0 && failed && sslFail && msg.visibility == View.VISIBLE) return
        failed = true
        sslFail = code == -1
        val off = try {
            (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetworkInfo?.isConnected != true
        } catch (e: Exception) { false }
        msg.text = when {
            off -> "This TV is offline\n\nCheck the network connection.\n\nOK = retry"
            code == -1 -> "Secure connection to Zapp failed\n${srv() ?: ""}\n\nThe server's certificate is not valid " +
                "(expired, wrong name or not trusted).\n\nOK = retry"
            code == 0 -> "Cannot reach Zapp\n${srv() ?: ""}\n\nIs the server running?\n\nOK = retry"
            else -> "Zapp server is starting or unavailable\n(HTTP $code)\n${srv() ?: ""}\n\nOK = retry"
        }
        msg.visibility = View.VISIBLE
    }

    /** OK on the error screen (or wake): load again what failed; a deep link pressed meanwhile keeps its route. */
    private fun retry() {
        val b = srv() ?: return
        msg.text = "Connecting..."
        errUrl = null; sslFail = false
        pendingRoute?.let { pendingRoute = null; retryUrl = "$b/$it" }
        clearHist = true
        web.loadUrl(retryUrl ?: b, hdr)
    }

    /** A web link to another host: open it in another app (browser), never inside Zapp. */
    private fun openOutside(u: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (e: Exception) { Toast.makeText(this, "No app can open this link", Toast.LENGTH_LONG).show() }
    }

    /** No server: settings (first run). No token: pairing screen. Else the web UI. */
    private fun begin() {
        val b = srv()
        if (b == null) {
            web.visibility = View.GONE; pair.visibility = View.GONE
            if (dialog?.isShowing != true) showSettings(true)
            return
        }
        val t = store.token
        if (t == null) { showPair(); return }
        setCookie(t)
        pair.visibility = View.GONE
        web.visibility = View.VISIBLE
        web.requestFocus()
        if (failed && msg.visibility == View.VISIBLE) {
            // error screen up: OK / wake runs retry(), which takes a waiting deep link along
        } else if (web.url == null || web.url == "about:blank") {
            clearHist = true
            web.loadUrl(b + (pendingRoute?.let { "/$it" } ?: ""), hdr)
            pendingRoute = null
        } else pendingRoute?.let { pendingRoute = null; go(it) }
        ui.removeCallbacks(recheck); ui.postDelayed(recheck, 5_000L)
    }

    /** Cookie the Zapp server reads for WebView (images, video, API all carry it). null = clear. */
    private fun setCookie(t: String?) {
        val b = srv() ?: return
        val secure = if (b.startsWith("https")) "; Secure" else ""
        val cm = CookieManager.getInstance()
        cm.setCookie(b, if (t == null) "zapp_dt=; Max-Age=0; Path=/$secure"
            else "zapp_dt=$t; Max-Age=31536000; Path=/; HttpOnly; SameSite=Lax$secure")
        cm.flush()
    }

    /** Revoked token (401) -> forget it, pair again. Network errors keep the token. */
    private fun validate() {
        val t = store.token ?: return
        val b = srv() ?: return
        Thread {
            val r = try { Api.me(b, t) } catch (e: Exception) {
                Log.i(TAG, "token check skipped (network): ${e.javaClass.simpleName}"); null
            }
            if (r?.status == 401) { ui.post { unpair() }; return@Thread }
            // /me may carry app_update (requested / approved in Zapp shows up within 5 min while the app is open)
            if (r != null && r.status == 200) {
                SelfUpdate.noteMe(applicationContext, r.body)
                cacheCfg(TvCfg.fromMe(r.body))
                ui.post { if (!isFinishing) SelfUpdate.kick(this, updHost) }
            }
        }.start()
    }

    /** 1.5: keep Zapp's tv_config (engine / pt / afr) for the native player; none (old server) = local prefs rule. */
    private fun cacheCfg(c: TvCfg.Cfg?) {
        val e = prefs.edit()
        fun put(k: String, v: String?) { if (v == null) e.remove(k) else e.putString(k, v) }
        put("cfg_engine", c?.engine); put("cfg_pt", c?.pt); put("cfg_afr", c?.afr)
        e.apply()
    }

    /** Open a web route in the loaded page (launcher deep link while Zapp runs). */
    private fun go(route: String) {
        customView?.let { web.webChromeClient?.onHideCustomView() }
        web.evaluateJavascript("location.hash=${JSONObject.quote(route)}", null)
    }

    private fun unpair() {
        npKill(null)
        store.token = null; setCookie(null); cacheCfg(null)
        Thread { Rows.clearAll(applicationContext) }.start()
        ui.removeCallbacks(recheck)
        failed = false; sslFail = false; retryUrl = null; pendingRoute = null
        web.loadUrl("about:blank")
        showPair()
    }

    private fun showPair() {
        web.visibility = View.GONE
        msg.visibility = View.GONE
        pair.visibility = View.VISIBLE
        val gen = ++pairGen
        Thread { pairLoop(gen) }.start()
    }

    private fun pairLoop(gen: Int) {
        val b = srv() ?: return
        while (gen == pairGen) {
            try {
                val p = Api.start(b)
                ui.post { if (gen == pairGen) pair.show(p.code, p.approveUrl) }
                val end = System.currentTimeMillis() + p.expiresIn * 1000L
                while (gen == pairGen && System.currentTimeMillis() < end) {
                    Thread.sleep(p.interval * 1000L)
                    if (gen != pairGen) return
                    when (val r = Api.poll(b, p.pollId)) {
                        is Api.Poll.Approved -> {
                            ui.post { if (gen == pairGen) { pairGen++; store.token = r.token; begin() } }
                            return
                        }
                        Api.Poll.Expired -> break
                        Api.Poll.Pending -> {}
                    }
                }
            } catch (e: Api.RateLimited) {
                ui.post { pair.clearCode(); pair.setStatus("Too many tries. Waiting...") }
                try { Thread.sleep(maxOf(e.wait, 5) * 1000L) } catch (_: InterruptedException) { return }
            } catch (e: Exception) {
                Log.i(TAG, "pairing: ${e.javaClass.simpleName}")
                ui.post { pair.clearCode(); pair.setStatus("Cannot reach Zapp\n$b\nRetrying...") }
                try { Thread.sleep(5000) } catch (_: InterruptedException) { return }
            }
        }
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (i.hasExtra("url")) { askUrl(i.getStringExtra("url")); return }
        routeOf(i.dataString)?.let { r ->
            if (store.token == null || srv() == null) return
            when {
                // error screen: onResume (always next after onNewIntent) runs retry(), which loads this route
                failed -> pendingRoute = r
                web.url == null || web.url == "about:blank" -> { pendingRoute = r; begin() }
                else -> go(r)
            }
        }
    }

    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        if (has) hideBars()
    }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    // Remote media keys (Play/Pause, FF, Rew, Next, Previous): sent to the page as DOM keys (the WebView does not
    // pass them on reliably; Media Session may never see them). Only on the Zapp page, not pairing / fullscreen.
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // Error screen: OK / Enter retries (the WebView under it never gets the key)
        if (failed && msg.visibility == View.VISIBLE && (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (e.action == KeyEvent.ACTION_UP) retry()
            return true
        }
        val name = mediaKeyName(e.keyCode)
        if (name != null && customView == null && web.visibility == View.VISIBLE && web.url != null &&
            (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP)) {
            web.evaluateJavascript(keyJs(name, e.action == KeyEvent.ACTION_DOWN, e.repeatCount > 0), null)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_BACK) {
            // Repeats (held key) never step; the timer (or a late repeat, if the timer was late) opens the menu
            if (e.repeatCount == 0) {
                backDown = true; backHeld = false
                ui.removeCallbacks(backHold); ui.postDelayed(backHold, HOLD_MS)
            } else if (backDown && !backHeld && e.eventTime - e.downTime >= HOLD_MS) holdBack()
            return true
        }
        return super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_BACK) {
            ui.removeCallbacks(backHold)
            val short = backDown && !backHeld && !e.isCanceled
            backDown = false; backHeld = false
            if (short) shortBack()
            return true
        }
        return super.onKeyUp(k, e)
    }

    private fun shortBack() {
        when {
            customView != null -> web.webChromeClient?.onHideCustomView()
            web.visibility == View.VISIBLE && web.url != null -> webBack()
            else -> finish()
        }
    }

    /** Held Back: the web menu (TV page, focusable), else a native one (pairing screen, fullscreen video, old server). */
    private fun holdBack() {
        if (!backDown || backHeld) return
        backHeld = true
        ui.removeCallbacks(backHold)
        if (customView == null && web.visibility == View.VISIBLE && web.url != null) {
            web.evaluateJavascript("(function(){try{return !!(window.zappTV&&window.zappTV.backHold&&window.zappTV.backHold())}catch(e){return false}})()") { r ->
                if (r != "true") nativeMenu()
            }
        } else nativeMenu()
    }

    /** A Zapp page is up (not the error, pairing or first-run screen). */
    private fun webLoaded(): Boolean = !failed && web.visibility == View.VISIBLE && pair.visibility != View.VISIBLE &&
        web.url.let { it != null && it != "about:blank" }

    /** 1.5: Exit / Reload, plus "Server & pairing" only while no Zapp page is loaded (Back closes the menu). */
    private fun nativeMenu() {
        if (isFinishing) return
        val items = TvMenu.menuItems(webLoaded())
        AlertDialog.Builder(this)
            .setTitle("What do you want to do?")
            .setItems(items.map { it.label }.toTypedArray()) { d, i ->
                d.dismiss()
                when (items.getOrNull(i)) {
                    TvMenu.Item.EXIT -> finish()
                    TvMenu.Item.RELOAD -> reloadAny()
                    TvMenu.Item.SERVER -> showSettings(false)
                    null -> {}
                }
            }
            .show()
    }

    /** Reload: the error screen retries, the pairing screen starts a fresh code, a Zapp page reloads. */
    private fun reloadAny() {
        when {
            srv() == null -> showSettings(true)
            store.token == null -> showPair()
            failed -> retry()
            web.url.let { it == null || it == "about:blank" } -> begin()
            else -> web.reload()
        }
    }

    /** window.ZappApp for the web menu: exit() closes the app, reload() reloads the page. */
    private inner class Bridge {
        @JavascriptInterface fun exit() { ui.post { finish() } }
        @JavascriptInterface fun reload() { ui.post { web.reload() } }
        /** 0.4.0: hand a signed direct-play link (POST /api/tv/handoff) to an external player app. */
        @JavascriptInterface fun openExternal(url: String, title: String, posMs: Long) { ui.post { external(url, title, posMs) } }
        /** 0.6.0: the web hold-Back menu entry; 1.5: opens the slim "Server & pairing" dialog (server address, unpair). */
        @JavascriptInterface fun settings() { ui.post { showSettings(false) } }
        /** Web page (tvawake.js): true while something plays, false when idle; keeps the screen on only then. */
        @JavascriptInterface fun awake(on: Boolean) { ui.post { keep.page(on); applyAwake() } }
        /** 0.7.3: device caps JSON; lazy on the JavaBridge thread, cached. */
        @JavascriptInterface fun caps(): String = capsCache.get()
        /**
         * 0.8.0: native player command, JSON. Parsed here (JavaBridge
         * thread), run on the UI thread. Returns {"ok":true} or {"ok":false,"err":...} at once; results come as events.
         */
        @JavascriptInterface fun np(json: String?): String = npCmd(json)
        /** 0.8.0: true when this TV may use the native player now (flag on, not auto-off, https hostname server). */
        @JavascriptInterface fun npEnabled(): Boolean = npOn()
        /** 0.8.1: native bridge version (2 = audio/text tracks, open.rep, tracks event; 3 = stats; 4 = night/avdelay; 5 = afr; 6 = hout; 7 = live). Missing on 0.8.0 = 1. */
        @JavascriptInterface fun npVer(): Int = NpCore.VER
        @JavascriptInterface fun toast(m: String) { ui.post { Toast.makeText(this@MainActivity, m.take(200), Toast.LENGTH_LONG).show() } }
    }

    private fun applyAwake() {
        if (keep.keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        SelfUpdate.notePlay(applicationContext, !keep.idle) // a background update run never installs while this plays
        // a waiting (approved) update goes on once nothing has played for 10 s (not between two channels)
        if (SelfUpdate.waiting) { ui.removeCallbacks(updIdle); if (keep.idle) ui.postDelayed(updIdle, 10_000L) }
    }

    /** VIEW intent (any video type) with title + resume extras. One player: straight in; several: a D-pad list. */
    private fun external(url: String, title: String, posMs: Long) {
        if (isFinishing) return
        // only our own signed play links (never a token, never another host)
        val b = srv() ?: return
        if (!url.startsWith("$b/api/vod/") || !url.contains("/play?") || !url.contains("st=")) return
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), "video/*")
        val acts = packageManager.queryIntentActivities(view, 0).filter { it.activityInfo.packageName != packageName }
        if (acts.isEmpty()) {
            Toast.makeText(this, "No video player app found (VLC, MX Player or mpv)", Toast.LENGTH_LONG).show(); return
        }
        fun launch(ri: ResolveInfo) {
            val pk = ri.activityInfo.packageName
            val i = Intent(view).setClassName(pk, ri.activityInfo.name).putExtra("title", title)
            if (pk.startsWith("org.videolan")) { i.putExtra("position", posMs); i.putExtra("from_start", posMs <= 0) }
            else if (posMs > 0) i.putExtra("position", posMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) // MX, mpv: int ms
            try { startActivity(i) } catch (e: Exception) { Toast.makeText(this, "Cannot open the player", Toast.LENGTH_LONG).show() }
        }
        if (acts.size == 1) { launch(acts[0]); return }
        AlertDialog.Builder(this).setTitle("Open with")
            .setItems(acts.map { it.loadLabel(packageManager).toString() }.toTypedArray()) { d, n -> d.dismiss(); launch(acts[n]) }
            .show()
    }


    /** Ask the web UI first (menus, dialogs, player). "true" = handled. Else history back, else exit. */
    private fun webBack() {
        web.evaluateJavascript("(function(){try{return !!(window.zappTV&&window.zappTV.back())}catch(e){return false}})()") { r ->
            if (r == "true") return@evaluateJavascript
            // only back to the Zapp origin: never to about:blank (black screen) or an old server's page (goBack skips
            // the navigation lock); else exit like the root page does
            val h = web.copyBackForwardList()
            val prev = if (h.currentIndex > 0) h.getItemAtIndex(h.currentIndex - 1)?.url else null
            if (Nav.backOk(srv(), prev)) web.goBack() else finish()
        }
    }

    private var pausedAt = 0L
    override fun onPause() { super.onPause(); if (store.token != null) Thread { RowsWorker.soon(applicationContext) }.start(); pausedAt = System.currentTimeMillis(); resumed = false; SelfUpdate.front(this, updHost, false); ui.removeCallbacks(updIdle); ui.removeCallbacks(backHold); backDown = false; backHeld = false; web.onPause(); pairGen++; ui.removeCallbacks(recheck) }
    override fun onResume() {
        super.onResume(); web.onResume()
        val away = if (pausedAt > 0) System.currentTimeMillis() - pausedAt else 0L
        pausedAt = 0L
        begin() // the one begin() of a cold start (onCreate leaves it to here)
        resumed = true
        if (srv() == null || store.token == null) return
        validate()
        // update check-in on start / resume (10 min gap; the 5-min /me check sees requests in between). 1.3: no
        // TV-side periodic check; a request waiting for approval asks /me every 5 s only while the app is in front
        SelfUpdate.front(this, updHost, true)
        updCheck(false)
        if (failed) { retry(); return } // error screen before sleep: try again on wake
        // After sleep: tell the page (live tiles restart when stale, guide reloads); the page also sees visibilitychange
        if (away > 30_000L) web.evaluateJavascript("window.dispatchEvent(new CustomEvent('zappwake',{detail:$away}))", null)
    }
    // 1.5: memory pressure drops an idle warm player (playback untouched)
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level); np?.trim(level) }
    override fun onLowMemory() { super.onLowMemory(); np?.trim(80) }
    override fun onStart() { super.onStart(); SelfUpdate.ui(this, true) }
    override fun onStop() { ui.removeCallbacks(npWarm); npResume(); npKill("app"); applyAwake(); SelfUpdate.notePlay(applicationContext, !keep.idle, force = true); SelfUpdate.ui(this, false); super.onStop() }
    override fun onDestroy() { if (ZappTestHook.act?.get() === this) ZappTestHook.act = null; npKill(null); pairGen++; ui.removeCallbacksAndMessages(null); root.removeAllViews(); web.destroy(); super.onDestroy() }
}
