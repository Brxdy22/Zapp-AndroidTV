package com.brxdy22.zapp

import org.json.JSONObject
import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView

/** A URL outside the https Zapp origin: never fetched (no Bearer to another host). */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class OriginRefused : DataSourceException("zapp: origin refused", null, PlaybackException.ERROR_CODE_IO_NO_PERMISSION)

/**
 * Origin lock: every request (playlists, segments, Range reads) must be on the https Zapp origin; only then it
 * gets Authorization: Bearer + X-Zapp-App. Anything else is refused before a connection is made.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class ZappDataSource(
    private val inner: HttpDataSource,
    private val base: () -> String?,
    private val headers: () -> Map<String, String>,
    private val got: () -> Unit = {}, // 0.9.3: bytes arrived (auto-off: a failure with no data never counts)
) : DataSource {
    override fun addTransferListener(l: TransferListener) = inner.addTransferListener(l)
    override fun open(spec: DataSpec): Long {
        if (!NpCore.allowed(base(), spec.uri.toString())) throw OriginRefused()
        return inner.open(spec.withAdditionalHeaders(headers()))
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        inner.read(buffer, offset, length).also { if (it > 0) got() }
    override fun getUri(): Uri? = inner.uri
    override fun getResponseHeaders(): Map<String, List<String>> = inner.responseHeaders
    override fun close() = inner.close()
}

/**
 * 0.9.0: one LoadControl, sizes per item. VOD = the RAM-class DefaultLoadControl unchanged (NpBuf hi/lo);
 * while the current item is live ([live], set at open before prepare) the load / start decisions use the live plan
 * (NpBuf.forItem: 10/15 s, 24/16 MB) on the same allocator. Back buffer 0 for both (DefaultLoadControl default).
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class NpLoadControl(private val vod: NpBuf.Plan) : LoadControl {
    private val inner = DefaultLoadControl.Builder()
        .setBufferDurationsMs(vod.minMs, vod.maxMs, vod.playMs, vod.rebufMs)
        .setTargetBufferBytes(vod.bytes)
        .setPrioritizeTimeOverSizeThresholds(false)
        .build()
    private val baseLive = NpBuf.forItem(vod, true)
    @Volatile var adapt: NpAdapt? = null // 1.5.1: extra live buffer after stalls
    private val livePlan get() = adapt?.plan(baseLive) ?: baseLive
    @Volatile var live = false
    @Volatile private var alloc: Allocator? = null
    private var loading = false // live isLoading (playback thread only)

    override fun getAllocator(id: PlayerId): Allocator = inner.getAllocator(id).also { alloc = it }
    override fun onPrepared(id: PlayerId) { loading = false; inner.onPrepared(id) }
    override fun onTracksSelected(p: LoadControl.Parameters, g: TrackGroupArray, s: Array<out ExoTrackSelection?>) =
        inner.onTracksSelected(p, g, s)
    override fun onStopped(id: PlayerId) { loading = false; inner.onStopped(id) }
    override fun onReleased(id: PlayerId) { loading = false; inner.onReleased(id) }
    override fun getBackBufferDurationUs(id: PlayerId): Long = inner.getBackBufferDurationUs(id)
    override fun retainBackBufferFromKeyframe(id: PlayerId): Boolean = inner.retainBackBufferFromKeyframe(id)
    override fun shouldContinuePreloading(id: PlayerId, t: Timeline, m: MediaSource.MediaPeriodId, us: Long): Boolean =
        inner.shouldContinuePreloading(id, t, m, us)

    private fun bytes(): Int = alloc?.totalBytesAllocated ?: 0

    /** 0.9.1 test aid: plan in use + allocated bytes. */
    fun testInfo(): JSONObject {
        val p = NpBuf.forItem(vod, live)
        return JSONObject().put("live", live).put("cls", p.cls).put("minMs", p.minMs).put("maxMs", p.maxMs)
            .put("playMs", p.playMs).put("rebufMs", p.rebufMs).put("targetBytes", p.bytes).put("allocBytes", bytes())
    }

    override fun shouldContinueLoading(p: LoadControl.Parameters): Boolean {
        if (!live) return inner.shouldContinueLoading(p)
        loading = NpBuf.keepLoading(livePlan, p.bufferedDurationUs, p.playbackSpeed, bytes(), loading)
        return loading
    }

    override fun shouldStartPlayback(p: LoadControl.Parameters): Boolean =
        if (!live) inner.shouldStartPlayback(p)
        else NpBuf.startPlay(livePlan, p.bufferedDurationUs, p.playbackSpeed, p.rebuffering, p.targetLiveOffsetUs, bytes())
}

/**
 * 0.9.6 (zap): load error policy. While a live item starts ([fast] = live and no first frame yet; read on loader
 * threads) retries come sooner (NpRetry: 0 / 250 / 500 / 1000 ms, 5 retries, about the same total patience);
 * otherwise Media3 default. Non-retriable errors stay fatal (super decides).
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class NpErrPolicy(private val fast: () -> Boolean) : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val d = super.getRetryDelayMsFor(info)
        return if (d == C.TIME_UNSET || !fast()) d else NpRetry.startDelayMs(info.errorCount)
    }
    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (fast()) maxOf(NpRetry.START_RETRIES, super.getMinimumLoadableRetryCount(dataType)) else super.getMinimumLoadableRetryCount(dataType)
}

/**
 * Native engine: Media3 ExoPlayer on a SurfaceView UNDER the (then transparent) WebView. The web page keeps
 * every control and drives this through ZappApp.np(json); events go back as window.zappNP.ev(json).
 * Created on the first open only (never at app start); one warm instance, released after 60 s idle / onStop.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class NativePlayer(
    private val ctx: Context,
    private val root: FrameLayout,
    private val web: WebView,
    private val emit: (String) -> Unit,
    private val failed: (String) -> Boolean,   // engine failure code -> true when native is now off (3 in 24 h)
    private val awake: (Boolean) -> Unit,
    private val appHeader: String,
    private val ptOff: () -> Boolean = { false }, // 0.8.3: setting Audio passthrough = Off (decode), read at open
    private val afrSet: () -> String = { "vod" }, // 0.8.4: setting Frame-rate match off|vod|all, read at open
    // 1.5: server tv_config (/me cache) pt auto|off and afr off|vod|all; null = not set. open.pt / open.afr win over these,
    // these win over the local settings above (NpCore.ptOffFor / afrFor)
    private val cfgPt: () -> String? = { null },
    private val cfgAfr: () -> String? = { null },
) {
    private val ui = Handler(Looper.getMainLooper())
    private var surface: SurfaceView? = null
    private var subs: SubtitleView? = null
    private var player: ExoPlayer? = null
    @Volatile private var base: String? = null
    @Volatile private var token: String? = null
    private var id = 0L
    private var live = false
    private var active = false
    private var readySent = false
    private var firstFrame = false
    private var seeking = false
    private var audioMode = ""
    private var lastState = ""
    // 0.8.1: tracks, picks from open, decoder names, final resume report
    private var openAudio: Int? = null
    private var openText: Int? = null
    private var picksApplied = false
    private var rep: NpCore.Rep? = null
    private var aList: List<NpCore.Trk> = emptyList()
    private var tList: List<NpCore.Trk> = emptyList()
    private var lastTracks = ""
    private var lastMode = ""
    private var vdec = ""
    private var adec = ""
    // 0.8.2: buffer size per RAM class (chosen once per player) + per-play stall metrics (`stats` event)
    private var buf = NpBuf.LO
    private var adaptive: NpAdapt? = null // 1.5.1: lives with the player (kept across opens, decays when stable)
    private val stats = NpStats()
    // 0.8.3: night + A/V delay on PCM; passthrough refused when they need PCM (see NpCore.forcePcm)
    private val fx = NpFx()
    @Volatile private var fxWant = false
    @Volatile private var pcmLatch = false
    @Volatile private var ptOffNow = false
    private var repcm = false
    // 0.8.4: frame-rate match. afr made at the first open (no app-start work); hold = playback waits for the TV
    private var afr: NpAfrCtl? = null
    private var afrOn = false       // setting allows this play (else Media3 default frame-rate strategy)
    private var afrLate = false     // fps unknown at open: decide on the video input format (Format.frameRate)
    private var afrFps: Float? = null
    private var afrSetNow = "vod"   // 1.5: setting for this open (open.afr > server cfg > local), reused by late decide
    private var hold = false
    private var holdPlay = true
    // 0.9.0: live. lc = per-item sizes; win reused by pos (no allocation per tick); recoveries per open
    private var lc: NpLoadControl? = null
    private val win = Timeline.Window()
    private var behindAt: Long? = null  // last behind-live-window self recovery (elapsedRealtime)
    private var recoverAt: Long? = null // last silent codec-change re-prepare
    private var reFrame = false         // after that re-prepare: re-send size + mode at the next first frame
    private var meter: Meter? = null    // live fps measuring (only live + setting all + fps unknown)
    // 0.9.4 (bug 2): picture shape. The SurfaceView is sized per NpAspect and centred in root; recomputed on mode,
    // video size (pixel ratio incl.) and root size changes (display mode switch, window change)
    private var aspect = "fit"
    private var vW = 0
    private var vH = 0
    private var vPar = 1f
    private val rootLayout = View.OnLayoutChangeListener { _, l, t, r, b, l0, t0, r0, b0 ->
        if (r - l != r0 - l0 || b - t != b0 - t0) ui.post { applyAspect() } // never relayout inside a layout pass
    }
    // 1.4 (npVer 9): picture box from cmd rect (mini player); null = full screen. Kept in page units and turned
    // into root px on every apply (WebView / root size changes follow). Survives open (zap in the mini box);
    // cleared by stop / release (web closed the player).
    private var rect: NpCore.Cmd.Rect? = null
    private var box: IntArray? = null
    // 0.9.4 (bug 3): bounded audio event log (test aid state + stats.au), no URLs / messages
    private val audioLog = NpAudioLog()

    private var srcBad = false          // 0.9.3: a load failed on this item (server / network): failures never count
    @Volatile private var gotData = false // 0.9.3: any bytes read on this item (loader thread); false = server sent no data
    private var lastErr = ""            // 0.9.1 test aid: last engine error (code, Media3 name, http)
    // 0.9.6 (zap): start timeline per open (test aid + logcat ZappZap); fast start retries until the first live frame
    private val zap = NpZap()
    @Volatile private var startFast = false
    // 0.9.2: live stuck watch (frozen position while it should play): checked every 2 s on live only
    private val stuck = NpStuck()
    private var stuckAt: Long? = null   // last stuck self recovery (elapsedRealtime), test aid
    private val stuckCheck = object : Runnable {
        override fun run() { watchStuck(); if (active && live) ui.postDelayed(this, NpStuck.EVERY_MS) }
    }

    /**
     * 0.9.1 adb test aid: full player state, UI thread, read only. 0.9.2: every field read on its own
     * (JSONObject.safe): one bad read gives "<field>_err" (class, message, top 3 frames), never a failed line.
     */
    fun testState(): JSONObject {
        val now = SystemClock.elapsedRealtime()
        val o = JSONObject().safe("id") { id }.safe("active") { active }.safe("live") { live }.safe("readySent") { readySent }
            .safe("firstFrame") { firstFrame }.safe("seeking") { seeking }.safe("lastState") { lastState }.safe("lastErr") { lastErr }.safe("srcBad") { srcBad }.safe("gotData") { gotData }
            .safe("audioMode") { audioMode }.safe("vdec") { vdec }.safe("adec") { adec }.safe("afr") { afrText() }.safe("afrFps") { afrFps }
            .safe("hold") { hold }.safe("fx") { fxWant }.safe("buf") { buf.cls }
            .safe("aspect") { aspect }.safe("surf") { surface?.let { "${it.width}x${it.height}" } }.safe("box") { "${root.width}x${root.height}" }
            .safe("rect") { box?.joinToString(",") ?: "full" }
            .safe("vsize") { "${vW}x${vH} par=$vPar" }.safe("audioLog") { audioLog.toJson() }
            .safe("stats") { JSONObject().safe("stalls") { stats.n }.safe("stalledMs") { stats.stalledMs(now) }.safe("ff") { stats.ff } }
            .safe("behindAt") { behindAt }.safe("recoverAt") { recoverAt }.safe("stuckAt") { stuckAt }.safe("now") { now }
            .safe("audio") { aList.size }.safe("text") { tList.size }
            .safe("aSel") { aList.indexOfFirst { it.sel } }.safe("tSel") { tList.indexOfFirst { it.sel } }
            .safe("lc") { lc?.testInfo() }
            .safe("zap") { JSONObject(zap.json()) }
            .safe("mode") { if (lastMode.isEmpty()) null else try { JSONObject(lastMode) } catch (_: Exception) { lastMode.take(1000) } }
        val p = player ?: return o.put("player", JSONObject.NULL)
        fun t(v: Long) = if (v == C.TIME_UNSET || v < 0) -1L else v
        val w = try { if (live) liveWin() else null } catch (_: Throwable) { null }
        return o.safe("player") {
            JSONObject().safe("playWhenReady") { p.playWhenReady }
                .safe("state") { when (p.playbackState) { Player.STATE_IDLE -> "idle"; Player.STATE_BUFFERING -> "buffering"
                    Player.STATE_READY -> "ready"; Player.STATE_ENDED -> "ended"; else -> "?" } }
                .safe("isPlaying") { p.isPlaying }.safe("pos") { p.currentPosition }
                .safe("dur") { if (live) -1L else t(p.duration) }.safe("seekStart") { 0 }
                .safe("seekEnd") { if (live) w?.first ?: -1L else t(p.duration) }.safe("edge") { if (live) w?.second ?: -1L else -1L }
                .safe("buffered") { t(p.bufferedPosition) }.safe("bufferedAhead") { p.totalBufferedDuration }
                .safe("liveOffset") { if (live) t(p.currentLiveOffset) else -1L }.safe("isLive") { p.isCurrentMediaItemLive }
                .safe("speed") { p.playbackParameters.speed.toDouble() }
                .safe("w") { p.videoSize.width }.safe("h") { p.videoSize.height }
                .safe("err") { p.playerError?.errorCodeName }.safe("volume") { p.volume.toDouble() }
        }
    }

    private val tick = object : Runnable {
        override fun run() { pos(); if (live) adaptive?.onStable(SystemClock.elapsedRealtime()); if (player?.isPlaying == true) ui.postDelayed(this, 500) }
    }
    // 1.5: hi class keeps the stopped player warm (no media) instead of the 60 s idle release (NpWarm)
    private val idleRelease = Runnable { if (!warmOk()) release() }

    /** Free RAM state now (null = no ActivityManager). */
    private fun mem(): Pair<ActivityManager, ActivityManager.MemoryInfo>? =
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.let { am ->
            am to ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        }

    private fun warmOk(): Boolean {
        val (am, mi) = mem() ?: return false
        return NpWarm.ok(NpBuf.plan(mi.totalMem, am.isLowRamDevice).cls, am.isLowRamDevice, mi.availMem, mi.lowMemory)
    }

    /**
     * 1.5 (npVer 10): build the SurfaceView, SubtitleView and ExoPlayer now, with no media, so the first open only
     * prepares. Hi class only (NpWarm.ok); lo class (Fire, lowRam) never. true = a player is ready (built now or before).
     */
    fun warm(): Boolean {
        if (player != null) return true
        if (!warmOk()) return false
        ensure()
        return true
    }

    /** 1.5: memory pressure (onTrimMemory level; onLowMemory = 80): drop the warm player when idle. Playback untouched. */
    fun trim(level: Int) {
        if (!active && player != null && NpWarm.dropOnTrim(level)) release()
    }

    val playing: Boolean get() = active

    private fun ensure(): ExoPlayer {
        ui.removeCallbacks(idleRelease)
        if (surface == null) {
            val sv = SurfaceView(ctx).apply { isFocusable = false; isFocusableInTouchMode = false; visibility = View.GONE }
            val st = SubtitleView(ctx).apply {
                isFocusable = false; isFocusableInTouchMode = false; visibility = View.GONE
                setApplyEmbeddedStyles(true); setApplyEmbeddedFontSizes(true)
            }
            subStyle(st, null) // 1.5: today's look until an open says otherwise (per open: subStyle)
            root.addView(sv, 0, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            root.addOnLayoutChangeListener(rootLayout)
            root.addView(st, 1, FrameLayout.LayoutParams(-1, -1))
            surface = sv; subs = st
        }
        player?.let { return it }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(appHeader)
            .setConnectTimeoutMs(8_000).setReadTimeoutMs(8_000)
            .setAllowCrossProtocolRedirects(false)
        val ds = DataSource.Factory {
            ZappDataSource(http.createDataSource(), { base }, {
                val t = token
                if (t == null) mapOf("X-Zapp-App" to appHeader) else mapOf("Authorization" to "Bearer $t", "X-Zapp-App" to appHeader)
            }, { if (!gotData) gotData = true })
        }
        // 0.8.2: sizes per RAM class (NpBuf): Sony/onn 45/60 s 64 MB, Fire / lowRam 20/30 s 48 MB
        buf = mem()?.let { (am, mi) -> NpBuf.plan(mi.totalMem, am.isLowRamDevice) } ?: NpBuf.LO
        if (adaptive == null) adaptive = NpAdapt.forCls(buf.cls)
        val lc = NpLoadControl(buf).also { this.lc = it; it.adapt = adaptive } // 0.9.0: VOD sizes as before, live sizes per item
        val rf = NpRenderers(ctx, fx) { f -> NpCore.forcePcm(pcmLatch, fxWant, ptOffNow, NpAudio.decodable(f)) }
        val p = ExoPlayer.Builder(ctx, rf.setEnableDecoderFallback(true))
            .setLoadControl(lc)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ds).setLoadErrorHandlingPolicy(NpErrPolicy { startFast }))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .build()
        p.setVideoSurfaceView(surface)
        p.addListener(listener)
        p.addAnalyticsListener(analytics)
        player = p
        return p
    }

    /** 1.5: subtitle size + box (NpSub); sub null / missing fields = today's look. Cheap: no relayout when unchanged. */
    private var lastSub: NpSub.Sub? = NpSub.Sub("?", true)
    private fun subStyle(st: SubtitleView, sub: NpSub.Sub?) {
        if (sub == lastSub) return
        lastSub = sub
        val y = NpSub.style(sub?.bg)
        st.setStyle(CaptionStyleCompat(y.fg, y.bg, y.window, y.edge, y.edgeColor, null))
        st.setFractionalTextSize(NpSub.fraction(sub?.size))
    }

    fun open(c: NpCore.Cmd.Open, base: String, token: String?) {
        val url = NpCore.resolve(base, c.path)
        if (url == null) { emit(NpEv.error(c.id, "origin", 0, "", true, false, "")); return }
        this.base = base; this.token = token
        val p = ensure()
        stopMeter(); ui.removeCallbacks(tick)
        // 0.9.6 (zap): live -> live on a prepared player: drop the old item WITHOUT stop(). stop() resets the renderers
        // (MediaCodec released + created again, AudioTrack too); clearMediaItems only disables them, so a channel with
        // the same codec / size / colour reuses the decoder (Media3 canReuseCodec; any change = new codec as before).
        // active = false meanwhile: no events of the old item go to the web under the new id.
        val keep = NpLive.keepDecoders(c.live, live, active, p.playbackState == Player.STATE_IDLE, p.playerError != null)
        if (keep) { active = false; p.clearMediaItems() } else { p.stop(); p.clearMediaItems() }
        zap.open(SystemClock.elapsedRealtime(), keep)
        startFast = c.live
        id = c.id; live = c.live; active = true
        lc?.live = c.live // before prepare: the load control picks live / VOD sizes for this item
        readySent = false; firstFrame = false; seeking = false; audioMode = ""; lastState = ""
        behindAt = null; recoverAt = null; reFrame = false; stuckAt = null
        srcBad = false; gotData = false
        stuck.open(); ui.removeCallbacks(stuckCheck)
        if (c.live) ui.postDelayed(stuckCheck, NpStuck.EVERY_MS)
        openAudio = c.audio; openText = c.text; picksApplied = false; rep = if (c.live) null else c.rep // live: no resume report
        aList = emptyList(); tList = emptyList(); lastTracks = ""; lastMode = ""
        if (!keep) { vdec = ""; adec = "" } // 0.9.6: kept decoders keep their names (a new codec re-reports anyway)
        stats.open(SystemClock.elapsedRealtime())
        audioLog.open(c.id, SystemClock.elapsedRealtime())
        aspect = c.aspect; applyAspect() // last video size kept until the new one comes (no jump before the first frame)
        fx.dsp.wantPreset = c.night; fx.dsp.wantMs = c.avMs
        fxWant = c.night != "off" || c.avMs > 0; pcmLatch = fxWant; repcm = false
        ptOffNow = NpCore.ptOffFor(c.pt, cfgPt(), ptOff()) // 1.5: open > server cfg > local
        subs?.let { subStyle(it, c.sub) }
        web.setBackgroundColor(Color.TRANSPARENT)
        surface?.visibility = View.VISIBLE; subs?.visibility = View.VISIBLE; subs?.setCues(emptyList())
        val b = MediaItem.Builder().setUri(url)
        if (c.fmt == "hls") b.setMimeType(MimeTypes.APPLICATION_M3U8)
        if (c.live) {
            // 0.9.0: speed fixed 1.0 (no catch-up, like hls.js maxLiveSyncPlaybackRate 1); target / max offset from open
            val lb = MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f)
            val ex = adaptive?.extraMs ?: 0L // 1.5.1: grown after stalls, 0 when stable (start stays fast)
            c.latencyMs?.let { lb.setTargetOffsetMs(it + ex) }
            c.latencyMaxMs?.let { lb.setMaxOffsetMs(it + ex) }
            b.setLiveConfiguration(lb.build())
        }
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO).clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, c.text == null)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
            .build()
        if (c.live) p.setMediaItem(b.build()) else p.setMediaItem(b.build(), c.startMs)
        // 0.8.4: mode change first (HDMI blank), buffering runs meanwhile; play after the TV switched or 3 s
        val set = NpCore.afrFor(c.afr, cfgAfr(), afrSet()) // 1.5: open > server cfg > local
        afrSetNow = set
        afrOn = NpAfr.on(set, c.live); afrFps = c.fps; hold = false; holdPlay = true
        p.videoChangeFrameRateStrategy = if (afrOn) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        afrLate = afrOn && c.fps == null
        if (!afrLate) afrStart(c.fps, set)
        p.playWhenReady = !hold
        p.prepare()
        awake(true)
    }

    /** Ask the TV for a fitting mode; true = playback held until it switched (or 3 s). */
    private fun afrStart(fps: Float?, set: String) {
        val a = afr ?: (ctx as? android.app.Activity)?.let { NpAfrCtl(it, ui) }?.also { afr = it } ?: return
        val my = id
        hold = a.start(fps, set, live) {
            if (!active || id != my || !hold) return@start
            hold = false
            val p = player ?: return@start
            p.playWhenReady = holdPlay
            if (!holdPlay && readySent) state("paused")
            if (firstFrame) { afr?.vote(surface?.holder?.surface); mode() } // 0.9.0: live mid-play switch votes here
        }
    }

    /** fps unknown at open: the first video format decides (before the first frame); playback paused while the TV switches. */
    private fun afrLateStart(f: Format) {
        if (!afrLate || !active || meter != null) return
        afrFps = NpAfr.fps(null, f.frameRate)
        if (afrFps == null && live) { startMeter(); return } // 0.9.0: live without a rate: measure ~30 frames first
        afrLate = false
        afrDecide()
    }

    /** Run the frame-rate chooser now with afrFps; when the TV switches, playback is held until it is there (mid-play on live). */
    private fun afrDecide() {
        val p = player ?: return
        val was = p.playWhenReady
        afrStart(afrFps, afrSetNow)
        if (hold) { holdPlay = was; p.playWhenReady = false }
    }

    /**
     * 0.9.0: frame timestamps of the next NpAfr.MEASURE_N rendered frames (playback thread, fixed array, no allocation
     * per frame), then one post to the UI thread. Attached only for live + setting all + fps unknown; removed after.
     */
    private inner class Meter(val my: Long) : VideoFrameMetadataListener {
        private val ts = LongArray(NpAfr.MEASURE_N)
        private var n = 0
        override fun onVideoFrameAboutToBeRendered(us: Long, releaseNs: Long, f: Format, mf: MediaFormat?) {
            if (n >= ts.size) return
            ts[n++] = us
            if (n == ts.size) { val fps = NpAfr.measure(ts); ui.post { measured(this, my, fps) } }
        }
    }

    private fun startMeter() {
        val p = player ?: return
        val m = Meter(id)
        meter = m
        p.setVideoFrameMetadataListener(m)
    }

    private fun stopMeter() {
        val m = meter ?: return
        meter = null
        try { player?.clearVideoFrameMetadataListener(m) } catch (_: Exception) {}
    }

    private fun measured(m: Meter, my: Long, fps: Float?) {
        if (meter !== m) return
        stopMeter()
        if (!active || id != my || !afrLate) return
        afrLate = false
        afrFps = fps
        afrDecide()
        if (firstFrame && !hold) mode() // keep / none / nofps: mode.afr now known (a switch re-sends at its end)
    }

    /**
     * 1.4 (npVer 9): move / size the picture to the page's box, or back to full screen (full / null). Only the
     * SurfaceView + SubtitleView layout changes: same player, same surface (resized, never destroyed), no stop,
     * no re-prepare, no AFR restore. Taken while idle too (stored, used by the next open).
     */
    fun rect(c: NpCore.Cmd.Rect?) {
        rect = c?.takeUnless { it.full }
        applyAspect()
    }

    fun run(c: NpCore.Cmd) {
        if (c is NpCore.Cmd.Rect) { rect(c); return }
        if (c is NpCore.Cmd.Warm) { warm(); return } // 1.5: no player needed first
        val p = player ?: return
        if (!active && c !is NpCore.Cmd.Stop) return
        when (c) {
            NpCore.Cmd.Play -> if (hold) holdPlay = true else { if (p.playbackState == Player.STATE_ENDED) p.seekTo(0); p.play() }
            NpCore.Cmd.Pause -> if (hold) holdPlay = false else p.pause()
            is NpCore.Cmd.Seek -> {
                seeking = true; stall(false, true)
                // 0.9.2: live upper bound = the live point (edge), not the window end (nothing to buffer past it)
                val to = if (live) liveWin().let { (end, edge) -> NpLive.clampSeek(c.ms, end, edge) } else c.ms
                p.seekTo(to); stuck.reset(SystemClock.elapsedRealtime(), to)
            }
            NpCore.Cmd.Live -> if (live) { // VOD: ignored
                seeking = true; stall(false, true); p.seekToDefaultPosition()
                stuck.reset(SystemClock.elapsedRealtime(), p.currentPosition)
                if (p.playbackState == Player.STATE_IDLE) p.prepare() // 0.9.2: never left idle (no-op otherwise)
            }
            NpCore.Cmd.Stop -> stop()
            is NpCore.Cmd.Video -> p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, c.off).build()
            is NpCore.Cmd.Audio -> pick(C.TRACK_TYPE_AUDIO, aList.getOrNull(c.i))
            is NpCore.Cmd.Text -> if (c.i == null) textOff() else pick(C.TRACK_TYPE_TEXT, tList.getOrNull(c.i))
            is NpCore.Cmd.Night -> { fx.dsp.wantPreset = c.preset; fxChanged() }
            is NpCore.Cmd.AvDelay -> { fx.dsp.wantMs = c.ms; fxChanged() }
            is NpCore.Cmd.Aspect -> { aspect = c.m; applyAspect() } // 0.9.4: at once, no reload
            is NpCore.Cmd.Rect -> rect(c) // 1.4: normally taken before the active gate (see rect)
            else -> {}
        }
    }

    /**
     * 0.8.3: night / delay changed live. On while the audio is a decodable bitstream -> re-prepare the same item at the
     * current spot with passthrough refused (looks like a seek to the web). Else just re-send `mode` (fx).
     */
    private fun fxChanged() {
        val want = fx.dsp.wantPreset != "off" || fx.dsp.wantMs > 0
        fxWant = want
        if (want) pcmLatch = true
        if (needRepcm()) doRepcm() else if (firstFrame) mode()
    }

    /** PCM wanted but the sink plays a bitstream the TV can decode (once per open, so no loop). */
    private fun needRepcm(): Boolean {
        val p = player ?: return false
        return active && !repcm && pcmLatch && audioMode.startsWith("pass:") && p.currentMediaItem != null &&
            NpAudio.decodable(p.audioFormat)
    }

    private fun doRepcm() {
        val p = player ?: return
        val item = p.currentMediaItem ?: return
        repcm = true
        if (readySent) { seeking = true; stall(false, true) }
        if (live) p.setMediaItem(item) else p.setMediaItem(item, p.currentPosition)
        p.prepare()
    }

    /** Select one flattened track (null = out of range: ignored). Local switch, no reload. */
    private fun pick(type: Int, t: NpCore.Trk?) {
        val p = player ?: return
        if (t == null) return
        val g = p.currentTracks.groups.getOrNull(t.group) ?: return
        if (g.type != type || t.track >= g.length) return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, t.track))
            .build()
    }

    private fun textOff() {
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        subs?.setCues(emptyList())
    }

    /**
     * 0.9.0: live restart at the live point after an error (player is idle). behind = seek-like (`seeked` + `pos`);
     * codec = silent (`waiting` -> `playing`, size + mode re-sent at the next first frame).
     */
    private fun liveRestart(codec: Boolean) {
        val p = player ?: return
        if (codec) { reFrame = true; lastMode = "" } else { seeking = true; stall(false, true) }
        p.seekToDefaultPosition()
        p.prepare()
        stuck.reset(SystemClock.elapsedRealtime(), p.currentPosition)
    }

    /**
     * 0.9.2: live stuck watch (every 2 s while a live item is open). Should play, but no position progress for 15 s:
     * first back to the live point (seek-like: seeked + pos; drops the stuck buffers / loader), a second time within
     * 60 s -> error `stuck` (not an engine failure: never counts for the 3-in-24 h auto-off; the web reopens native
     * once, then uses the web player with its toast). Healthy playback moves every check: nothing happens.
     */
    private fun watchStuck() {
        val p = player ?: return
        if (!active || !live) return
        val st = p.playbackState
        val watch = firstFrame && p.playWhenReady && !hold && (st == Player.STATE_READY || st == Player.STATE_BUFFERING)
        val now = SystemClock.elapsedRealtime()
        when (stuck.check(now, p.currentPosition, watch)) {
            NpStuck.Act.NONE -> {}
            NpStuck.Act.RECOVER -> { stuckAt = now; liveRestart(false) }
            // 1.5.1: 2nd stuck in 60 s: no client next-stream call exists for live (TV_CONTRACT: server side only), so one
            // more re-prepare from the live point (the server has had 30+ s to switch source) + bigger buffer, then FAIL
            NpStuck.Act.NEXT -> { stuckAt = now; adaptive?.onStall(now); liveRestart(false) }
            NpStuck.Act.FAIL -> { lastErr = "stuck"; fail("stuck", 0, "", false, "STUCK") }
        }
    }

    /** Error to the web, player stopped + hidden, kept warm 60 s. Engine failures count for the 3-in-24 h auto-off. */
    private fun fail(code0: String, http: Int, body: String, first: Boolean, name: String, io: Boolean = false) {
        // 1.5.1: server answered provider_down / try_another: pass its message, ask-flag (web asks the user first)
        val se = NpServerErr.parse(body)
        val code = se?.code ?: code0
        // 0.9.3: source / server side faults (IO, http, parse, no data on this item) never count (NpFails.counts)
        val off = NpFails.counts(code, name, io, srcBad || !gotData) && failed(code)
        emit(NpEv.error(id, code, http, body, first, off, name, se?.message.orEmpty(), se?.ask == true))
        ui.removeCallbacks(tick); ui.removeCallbacks(stuckCheck)
        player?.let { it.stop(); it.clearMediaItems() }
        hide()
        ui.removeCallbacks(idleRelease); ui.postDelayed(idleRelease, 60_000)
    }

    /** Body of the final resume report for the active play (UI thread), or null (no rep / guard fails). */
    fun resumeBody(): String? {
        val p = player ?: return null
        if (!active) return null
        val dur = p.duration.let { if (it == C.TIME_UNSET) -1L else it }
        return NpCore.resumeBody(rep, p.currentPosition, dur)
    }

    /** Web closed the player: stop, show the page again, keep the instance warm for 60 s. */
    fun stop() {
        startFast = false
        rect = null; applyAspect() // 1.4: the next open starts full screen unless the web sends rect again
        ui.removeCallbacks(tick); ui.removeCallbacks(stuckCheck)
        player?.let { it.stop(); it.clearMediaItems() }
        hide()
        ui.removeCallbacks(idleRelease); ui.postDelayed(idleRelease, 60_000)
    }

    /** App-side end (page reload, renderer gone, unpair, onStop, onDestroy): no orphan audio, no decoder held. */
    fun release(why: String? = null) {
        val was = active
        ui.removeCallbacks(tick); ui.removeCallbacks(idleRelease); ui.removeCallbacks(stuckCheck)
        stopMeter()
        player?.let { it.removeListener(listener); it.removeAnalyticsListener(analytics); it.release() }
        player = null; lc = null
        rect = null; applyAspect()
        hide()
        if (was && why != null) emit(NpEv.stopped(id, why))
    }

    private fun hide() {
        active = false
        ui.removeCallbacks(stuckCheck)
        stopMeter()
        hold = false; afrLate = false
        afr?.restore(surface?.holder?.surface) // 0.8.4: TV back to its mode from before (stop, Back, error, onStop)
        surface?.visibility = View.GONE; subs?.visibility = View.GONE; subs?.setCues(emptyList())
        web.setBackgroundColor(Color.BLACK)
        awake(false)
    }

    /** Stall start (true) / end (false; [hard] = pause / seek / stop, not READY): `stats` only when the web should hear it. */
    private fun stall(on: Boolean, hard: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (if (on) stats.waiting(now, seeking) else stats.resumed(now, hard)) {
            if (on && live) adaptive?.onStall(now) // 1.5.1: bigger live buffer / offset (next open + load control now)
            sendStats()
        }
    }

    private fun sendStats() = emit(NpEv.stats(id, stats.n, stats.stalledMs(SystemClock.elapsedRealtime()), stats.ff, buf.cls,
        audioLog.statsJson(), zap.statsJson(), live)) // 1.5: zap timeline + live for the first-frame metric

    /** 0.9.4: first 3 audio errors per play to logcat (tag ZappAudio, class + code only) and a `stats` event; then quiet. */
    private fun audioErrOut(what: String, e: Exception, code: Int?, pos: Long) {
        if (audioLog.sinkErr + audioLog.codecErr > 3) return
        Log.w("ZappAudio", "$what ${NpAudioLog.errText(e, code)} at $pos")
        if (active) sendStats()
    }

    /**
     * 0.9.4: size the surface for the current shape, video size and root size (no-op when unchanged).
     * 1.4: with a rect box the picture is sized inside the box (NpAspect.inBox) and placed at its centre by margins
     * (gravity top-left); the SubtitleView takes the box too. Full screen = centred in the whole root as before.
     */
    private fun applyAspect() {
        val sv = surface ?: return
        val bw = root.width; val bh = root.height
        if (bw <= 0 || bh <= 0) return // not laid out yet: the root layout listener comes back
        val b = NpCore.rectBox(rect, web.left, web.top, web.width, web.height, ctx.resources.displayMetrics.density, bw, bh)
        box = b
        val lp = sv.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(-1, -1)
        val g: Int; val ml: Int; val mt: Int; val wh: IntArray
        if (b == null) {
            wh = NpAspect.size(aspect, bw, bh, vW, vH, vPar); g = Gravity.CENTER; ml = 0; mt = 0
        } else {
            wh = NpAspect.size(NpAspect.inBox(aspect), b[2], b[3], vW, vH, vPar)
            g = Gravity.TOP or Gravity.LEFT; ml = b[0] + (b[2] - wh[0]) / 2; mt = b[1] + (b[3] - wh[1]) / 2
        }
        if (lp.width != wh[0] || lp.height != wh[1] || lp.gravity != g || lp.leftMargin != ml || lp.topMargin != mt) {
            lp.width = wh[0]; lp.height = wh[1]; lp.gravity = g
            lp.setMargins(ml, mt, 0, 0)
            sv.layoutParams = lp
        }
        val st = subs ?: return
        val sp = st.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(-1, -1)
        val sw = b?.get(2) ?: -1; val sh = b?.get(3) ?: -1
        val sl = b?.get(0) ?: 0; val stp = b?.get(1) ?: 0
        if (sp.width != sw || sp.height != sh || sp.leftMargin != sl || sp.topMargin != stp || sp.gravity != Gravity.TOP or Gravity.LEFT) {
            sp.width = sw; sp.height = sh; sp.gravity = Gravity.TOP or Gravity.LEFT
            sp.setMargins(sl, stp, 0, 0)
            st.layoutParams = sp
        }
    }

    private fun state(s: String) { if (s != lastState) { lastState = s; emit(NpEv.state(s, id)) } }

    /** Live window: (duration ms = seekEnd, default position ms = edge); -1 = unknown. */
    private fun liveWin(): Pair<Long, Long> {
        val p = player ?: return -1L to -1L
        val t = p.currentTimeline
        if (t.isEmpty || p.currentMediaItemIndex >= t.windowCount) return -1L to -1L
        t.getWindow(p.currentMediaItemIndex, win)
        fun ms(v: Long) = if (v == C.TIME_UNSET || v < 0) -1L else v
        return ms(win.durationMs) to ms(win.defaultPositionMs)
    }

    private fun pos() {
        val p = player ?: return
        if (!active) return
        val buf = p.bufferedPosition.let { if (it == C.TIME_UNSET || it < 0) -1L else it }
        val at = System.currentTimeMillis()
        if (live) {
            // 0.9.0: window ms; dur -1, seekEnd = window duration, edge = live point (window default position)
            val (end, edge) = liveWin()
            emit(NpEv.pos(id, p.currentPosition, -1, 0, end, p.playbackParameters.speed, at, buf, edge))
        } else {
            val dur = p.duration.let { if (it == C.TIME_UNSET) -1L else it }
            emit(NpEv.pos(id, p.currentPosition, dur, 0, dur, p.playbackParameters.speed, at, buf, -1))
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(s: Int) {
            val p = player ?: return
            if (!active) return
            when (s) {
                Player.STATE_READY -> {
                    zap.ready(SystemClock.elapsedRealtime())
                    if (!readySent) {
                        readySent = true
                        emit(NpEv.ready(id, if (live) -1L else p.duration.let { if (it == C.TIME_UNSET) -1L else it }, live))
                        tracks(p.currentTracks)
                    }
                    if (seeking) { seeking = false; lastState = ""; emit(NpEv.state("seeked", id)); pos() }
                    if (!p.playWhenReady && !hold) state("paused")
                    stall(false)
                }
                Player.STATE_BUFFERING -> if (!seeking && p.playWhenReady) { state("waiting"); stall(true) }
                Player.STATE_ENDED -> { ui.removeCallbacks(tick); pos(); state("ended"); awake(false) }
                else -> {}
            }
        }

        override fun onIsPlayingChanged(on: Boolean) {
            val p = player ?: return
            if (!active) return
            ui.removeCallbacks(tick)
            if (on) { state("playing"); awake(true); tick.run() }
            else {
                pos()
                if (!p.playWhenReady && !hold && p.playbackState != Player.STATE_ENDED) { state("paused"); awake(false); stall(false, true) }
            }
        }

        override fun onPlayerError(e: PlaybackException) {
            if (!active) return
            val (code, http, body) = classify(e)
            lastErr = "$code ${e.errorCodeName} $http".trim() // 0.9.1 test aid only (memory)
            val now = SystemClock.elapsedRealtime()
            var first = !firstFrame
            if (live && code == "behind_live") {
                // 0.9.0: rewound spot slid out of the window: back to the live point once per 10 s (seeked + pos)
                if (NpLive.behindRetry(behindAt, now)) { behindAt = now; liveRestart(false); return }
                first = false
            } else if (NpLive.codecRetry(live, firstFrame, code, recoverAt, now)) {
                // 0.9.0: codec change / failover after the first frame: one silent re-prepare at the live point
                recoverAt = now; liveRestart(true); return
            }
            fail(code, http, body, first, e.errorCodeName, ioCause(e))
        }

        override fun onVideoSizeChanged(v: VideoSize) {
            if (v.width > 0 && v.height > 0) { vW = v.width; vH = v.height; vPar = v.pixelWidthHeightRatio; applyAspect() }
            if (active && v.width > 0) emit(NpEv.size(id, v.width, v.height, v.pixelWidthHeightRatio))
        }

        override fun onRenderedFirstFrame() {
            if (!active) return
            if (firstFrame) {
                if (reFrame) { // 0.9.0: after a silent live re-prepare: size + mode again (new codec / stream)
                    reFrame = false
                    player?.videoSize?.let { v -> if (v.width > 0) emit(NpEv.size(id, v.width, v.height, v.pixelWidthHeightRatio)) }
                    lastMode = ""; mode()
                }
                return
            }
            firstFrame = true
            startFast = false
            val now = SystemClock.elapsedRealtime()
            if (zap.frame(now)) Log.i("ZappZap", "id=$id live=$live ${zap.json()}") // 0.9.6: times only, no URL
            if (stats.firstFrame(now)) sendStats()
            afr?.vote(surface?.holder?.surface) // API 31+: frame-rate vote on the live surface (only after a switch)
            mode()
        }

        override fun onCues(g: CueGroup) { subs?.setCues(g.cues) }

        override fun onTracksChanged(t: Tracks) { if (active) tracks(t) }
    }

    /** Flatten, apply open.audio/open.text once, emit `tracks` (after ready, identical JSON de-duplicated). */
    private fun tracks(t: Tracks) {
        val raw = ArrayList<NpCore.Trk>()
        t.groups.forEachIndexed { gi, g ->
            val ty = when (g.type) { C.TRACK_TYPE_AUDIO -> 'a'; C.TRACK_TYPE_TEXT -> 't'; else -> return@forEachIndexed }
            for (ti in 0 until g.length) {
                val f = g.getTrackFormat(ti)
                // subtitles parsed during extraction carry the original mime in codecs
                val mime = if (f.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) f.codecs ?: f.sampleMimeType else f.sampleMimeType
                raw += NpCore.Trk(ty, gi, ti, f.language, f.label, mime, f.channelCount,
                    f.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0, f.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                    g.isTrackSelected(ti), g.isTrackSupported(ti))
            }
        }
        val (a, x) = NpCore.flatten(raw)
        aList = a; tList = x
        if (!picksApplied && raw.isNotEmpty()) {
            picksApplied = true
            openAudio?.let { pick(C.TRACK_TYPE_AUDIO, a.getOrNull(it)) } // out of range: Media3 default
            openText?.let { i -> x.getOrNull(i)?.let { pick(C.TRACK_TYPE_TEXT, it) } ?: textOff() }
        }
        if (!readySent) return
        val j = NpEv.tracks(id, a, x)
        if (j != lastTracks) { lastTracks = j; emit(j) }
    }

    private val evWin = Timeline.Window()

    /** 0.9.6: event belongs to the current item (a late load of the last channel never marks the new timeline). */
    private fun current(t: AnalyticsListener.EventTime): Boolean {
        val cur = player?.currentMediaItem?.localConfiguration?.uri ?: return false
        if (t.timeline.isEmpty || t.windowIndex >= t.timeline.windowCount) return false
        return t.timeline.getWindow(t.windowIndex, evWin).mediaItem.localConfiguration?.uri == cur // HLS rebuilds the item
    }

    private val analytics = object : AnalyticsListener {
        override fun onLoadError(t: AnalyticsListener.EventTime, l: LoadEventInfo, m: MediaLoadData, e: java.io.IOException, cancelled: Boolean) {
            if (!cancelled) srcBad = true
        }

        // 0.9.6 (zap): first playlist / first media segment of this open (start timeline)
        override fun onLoadCompleted(t: AnalyticsListener.EventTime, l: LoadEventInfo, m: MediaLoadData) {
            if (!active || !current(t)) return
            val now = SystemClock.elapsedRealtime()
            when (m.dataType) { C.DATA_TYPE_MANIFEST -> zap.playlist(now); C.DATA_TYPE_MEDIA -> zap.segment(now) }
        }

        override fun onAudioTrackInitialized(t: AnalyticsListener.EventTime, cfg: AudioSink.AudioTrackConfig) {
            audioMode = audioName(cfg.encoding)
            audioLog.trackInit(SystemClock.elapsedRealtime(), t.currentPlaybackPositionMs, audioMode, cfg.sampleRate, cfg.channelConfig,
                cfg.bufferSize, cfg.tunneling, cfg.offload)
            if (audioMode.startsWith("pass:")) adec = "" // bitstream: no audio decoder
            if (needRepcm()) { ui.post { if (needRepcm()) doRepcm() }; return } // 0.8.3: picked before fx came
            if (active && firstFrame) mode()
        }

        override fun onVideoDecoderInitialized(t: AnalyticsListener.EventTime, name: String, initMs: Long, durMs: Long) {
            if (active) zap.decoder(SystemClock.elapsedRealtime())
            vdec = name
            if (active && firstFrame) mode()
        }

        override fun onVideoInputFormatChanged(t: AnalyticsListener.EventTime, f: Format, r: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
            afrLateStart(f)
        }

        override fun onVideoDecoderReleased(t: AnalyticsListener.EventTime, name: String) { if (vdec == name) vdec = "" }
        override fun onAudioDecoderReleased(t: AnalyticsListener.EventTime, name: String) { if (adec == name) adec = "" }

        // 0.9.4 (bug 3): audio trouble into the bounded log; sink / codec errors (rare) also to logcat + stats
        override fun onAudioTrackReleased(t: AnalyticsListener.EventTime, cfg: AudioSink.AudioTrackConfig) {
            audioLog.trackReleased(SystemClock.elapsedRealtime(), t.currentPlaybackPositionMs, audioName(cfg.encoding))
        }

        override fun onAudioUnderrun(t: AnalyticsListener.EventTime, size: Int, sizeMs: Long, sinceFeedMs: Long) {
            audioLog.underrun(SystemClock.elapsedRealtime(), t.currentPlaybackPositionMs, sizeMs, sinceFeedMs)
        }

        override fun onAudioSinkError(t: AnalyticsListener.EventTime, e: Exception) {
            val code = when (e) { is AudioSink.WriteException -> e.errorCode; is AudioSink.InitializationException -> e.audioTrackState; else -> null }
            audioLog.sinkError(SystemClock.elapsedRealtime(), t.currentPlaybackPositionMs, e, code)
            audioErrOut("sink", e, code, t.currentPlaybackPositionMs)
        }

        override fun onAudioCodecError(t: AnalyticsListener.EventTime, e: Exception) {
            val code = (e as? android.media.MediaCodec.CodecException)?.errorCode
            audioLog.codecError(SystemClock.elapsedRealtime(), t.currentPlaybackPositionMs, e, code)
            audioErrOut("codec", e, code, t.currentPlaybackPositionMs)
        }

        override fun onAudioInputFormatChanged(t: AnalyticsListener.EventTime, f: Format, r: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
            audioLog.format(SystemClock.elapsedRealtime(), t.currentPlaybackPositionMs, f.sampleMimeType, f.codecs, f.channelCount, f.sampleRate)
        }

        override fun onAudioDecoderInitialized(t: AnalyticsListener.EventTime, name: String, initMs: Long, durMs: Long) {
            adec = name
            if (active && firstFrame) mode()
        }
    }

    private fun mode() {
        val p = player ?: return
        val v = p.videoFormat; val a = p.audioFormat
        val hdr = when {
            v?.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION -> "dv"
            v?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "hdr10"
            v?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "hlg"
            else -> "sdr"
        }
        val vc = listOfNotNull(v?.sampleMimeType, v?.codecs).joinToString(";")
        val ac = listOfNotNull(a?.sampleMimeType, a?.codecs).joinToString(";")
        val fr = v?.frameRate?.takeIf { it > 0f } ?: afrFps ?: 0f
        // 0.8.5: what the TV shows; display read only for HDR / DV content (SDR = no system call)
        val hout = if (hdr == "sdr") "sdr"
            else NpCore.hdrOut(hdr, NpHdr.base(v), hdr == "dv" && NpHdr.dvDecoder(vdec), NpHdr.disp(ctx), NpHdr.forced(ctx))
        val j = NpEv.mode(id, fr, hdr, audioMode, vc, ac, vdec, adec, NpCore.fxState(fxWant, audioMode), afrText(), hout)
        if (j != lastMode) { lastMode = j; emit(j) }
    }

    /** `mode.afr`: off when the setting skips this play, else the controller's decision ("" = not decided yet). */
    private fun afrText(): String = when { !afrOn -> "off"; afrLate -> ""; else -> afr?.state ?: "failed" }

    private fun audioName(enc: Int): String = when (enc) {
        C.ENCODING_AC3 -> "pass:ac3"
        C.ENCODING_E_AC3 -> "pass:eac3"
        C.ENCODING_E_AC3_JOC -> "pass:eac3joc"
        C.ENCODING_AC4 -> "pass:ac4"
        C.ENCODING_DTS -> "pass:dts"
        C.ENCODING_DTS_HD -> "pass:dtshd"
        C.ENCODING_DOLBY_TRUEHD -> "pass:truehd"
        C.ENCODING_INVALID, Format.NO_VALUE -> ""
        else -> "pcm"
    }

    /** 0.9.3: an IOException (network, http, parser, data source) anywhere in the cause chain = source side. */
    private fun ioCause(e: PlaybackException): Boolean {
        var c: Throwable? = e.cause
        var n = 0
        while (c != null && n++ < 16) { if (c is java.io.IOException) return true; c = c.cause }
        return false
    }

    /** (code, http status, body) for the web; see contract. */
    private fun classify(e: PlaybackException): Triple<String, Int, String> {
        var c: Throwable? = e
        while (c != null) {
            if (c is OriginRefused) return Triple("origin", 0, "")
            if (c is HttpDataSource.InvalidResponseCodeException) {
                val body = try { String(c.responseBody, Charsets.UTF_8) } catch (_: Exception) { "" }
                return Triple("http", c.responseCode, body.take(500))
            }
            c = c.cause
        }
        val code = NpFails.code(e.errorCode)
        return Triple(code, 0, "")
    }
}
