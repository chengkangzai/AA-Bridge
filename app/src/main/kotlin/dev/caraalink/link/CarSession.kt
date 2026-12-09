package dev.caraalink.link

import android.content.Context

import android.hardware.usb.UsbAccessory
import android.util.Log
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder

import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.usb.UsbAccessoryConnection
import dev.caraalink.video.CarDisplay
import dev.caraalink.video.CarScreen
import dev.caraalink.video.CarVideoEncoder
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * One connection to the head unit: ADB transport, PXC control, mirror
 * control/data, H.264 encoder and what's on the car screen.
 */
class CarSession(
    private val context: Context,
    private val accessory: UsbAccessory?,
    /** Wireless sessions hand the running Android Auto session to the next car link instead of closing it. */
    private val keepAndroidAuto: Boolean = false,
    /** Once a month, a fresh connection shows the support page before Android Auto. */
    private val showSupportPage: Boolean = false,
    private val onEnded: (String) -> Unit,
) : MirrorHost {

    private val logger = DiagnosticLogger(context, "car-session")
    private var transport: CarTransport? = null
    private var config: CaptureConfig? = null
    private var lastBitRate: Int = -1
    private var encoder: CarVideoEncoder? = null
    private var pxc: PxcChannel? = null
    private val features = CarFeatures(context)
    private val display = CarDisplay(context, onOpenAa = { openAndroidAuto() })

    /** The driver left Android Auto on purpose; stay on Closed until they tap to reopen. */
    private fun closeAa() {
        aaWatchdog.removeCallbacksAndMessages(null)
        dev.caraalink.aa.AaSessionProbe.active?.stop()
        display.showStatus(CarScreen.CLOSED)
    }

    @Volatile private var released = false

    private val frameLock = Any()
    @Volatile private var dataStream: MirrorStream? = null
    private var codecConfig: ByteArray? = null
    /** The encoder's own SPS/PPS, kept so leaving passthrough can switch the car back to it. */
    private var encoderConfig: ByteArray? = null
    /**
     * True while Android Auto's own H.264 goes to the car unchanged: no
     * decode, no Presentation render, no re-encode. Encoder output is
     * ignored meanwhile (it only keeps running for the status screens).
     */
    @Volatile private var passthrough = false

    /**
     * Passthrough is armed but AA's first keyframe hasn't come: the car keeps getting our own encoded
     * screen ("starting…") so it never sits without video long enough to give up (~7 s on the Myvi).
     * Switching to AA happens under [frameLock] on that keyframe.
     */
    @Volatile private var awaitingAa = false
    private var pendingAaConfig: ByteArray? = null
    private var configSent = false
    private val pullQueue = ArrayDeque<ByteArray>()
    private var framesSent = 0L
    private var framesEncoded = 0L
    private var frameRequests = 0L
    private var pendingRequests = 0
    private var waitingForKey = true

    fun start(): Boolean {
        val accessory = accessory ?: return false
        val conn = UsbAccessoryConnection.open(context, accessory) ?: run {
            logger.log("openAccessory() returned null")
            return false
        }
        logger.log("Opened accessory ${accessory.manufacturer}/${accessory.model}")
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.ATTACHED, accessoryManufacturer = accessory.manufacturer,
                accessoryModel = accessory.model, lastError = null)
        }
        features.start()
        transport = if (accessory.manufacturer == QdTransport.MANUFACTURER) {
            QdTransport(conn, logger, this, ::onTransportClosed).also { it.start() }
        } else {
            AdbTransport(conn, logger, channels(), ::onTransportClosed).also { it.start() }
        }
        return true
    }

    /** The same channels over the car's Wi-Fi Direct TCP connections; the car shows up on its first CLIENT_INFO. */
    fun startWireless() {
        features.start()
        transport = SocketTransport(logger, channels(), ::onTransportClosed).also { it.start() }
    }

    private fun channels(): (String) -> AdbTransport.StreamHandler? {
        val pxc = PxcChannel(logger, { info -> onClientInfo(info) }, features::replyBody, ::onCarKey, ::onDrivingMode).also { this.pxc = it }
        val ctrl = MirrorControlChannel(logger, this, context)
        val data = MirrorDataChannel(logger, this)
        return { service ->
            when (service) {
                "tcp:10922" -> pxc
                "tcp:10921" -> ctrl
                "tcp:10920" -> data
                else -> null
            }
        }
    }

    private fun onTransportClosed(reason: String) {
        Log.i(TAG, "transport closed: $reason")
        release()
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = reason) }
        onEnded(reason)
    }

    fun stop() {
        transport?.stop("stopped by user") ?: release()
    }

    private fun release() {
        released = true
        MirrorState.parked = false
        main.post { stopMirror("session ended", returnToAa = false) }
        aaWatchdog.removeCallbacksAndMessages(null)
        pollThread?.interrupt()
        pollThread = null
        AndroidAutoServer.cancelNeedsTap(context)
        dev.caraalink.aa.AaReconnectBus.onVideoSettingsChanged = null
        // Closing an Android Auto connection mid-handshake wedges its server ("Already connected" later).
        if (!keepAndroidAuto) dev.caraalink.aa.AaSessionProbe.active?.stop()
        aaDecoder?.stop()
        aaDecoder = null
        android.os.Handler(android.os.Looper.getMainLooper()).post { features.stop() }
        encoder?.release()
        encoder = null
        display.release()
        synchronized(frameLock) { dataStream = null; pullQueue.clear() }
    }

    private fun onClientInfo(info: JSONObject) {
        logger.log("Head unit: ${info.optString("HUName")} screenType=${info.optInt("screenType")} " +
            "mirror=${info.optBoolean("supportScreenMirroring")} touch=${info.optBoolean("supportScreenTouch")}")
        ConnectionStateHolder.update {
            val attached = if (it.phase == ConnectionPhase.DISCONNECTED || it.phase == ConnectionPhase.ERROR) ConnectionPhase.ATTACHED else it.phase
            it.copy(carName = info.optString("carBrand").ifBlank { null }, phase = attached, lastError = null)
        }
    }

    // --- car home screen actions ---

    private var aaDecoder: dev.caraalink.aa.AaVideoDecoder? = null

    /**
     * Starts the real AA receiver (dev.caraalink.aa.AaSessionProbe -- the
     * old AaTlsReceiver above this comment used to be wired here, but it's
     * a dead end that never got past a raw TLS handshake; superseded) and
     * shows its decoded video + live touch on the car's own screen, at
     * whatever resolution Settings > Video actually negotiates. Audio plays
     * on the *phone's* speaker -- CarbitLink's own wire protocol doesn't
     * carry audio to the car at all yet (not implemented anywhere, mirroring
     * included), so that's a separate, later piece of work.
     */
    // `active` is null between an old probe stopping and the new one starting on the thread
    // below, so two calls could race through; this flag closes that gap.
    @Volatile private var openingAa = false

    private fun openAndroidAuto() {
        if (released) return
        if (dev.caraalink.aa.AaSessionProbe.active != null) {
            showAaSurface()
            return
        }
        synchronized(this) {
            if (openingAa) {
                logger.log("openAndroidAuto: already opening -- ignoring concurrent call")
                return
            }
            openingAa = true
        }
        display.showStatus(CarScreen.STARTING)
        logger.log("openAndroidAuto: checking 127.0.0.1:5277 before starting")
        Thread({
            if (!AndroidAutoServer.isRunning()) {
                logger.log("openAndroidAuto: server not listening -- waiting for the driver to start it")
                openingAa = false
                main.post {
                    if (released) return@post
                    display.showStatus(CarScreen.WAITING)
                    AndroidAutoServer.notifyNeedsTap(context)
                    startServerPoll(SERVER_POLL_MS)
                }
                return@Thread
            }
            // Gearhead tears down the previous session for ~2s after an exit; don't race it.
            Thread.sleep(2000)
            if (!mayAutoOpenAa(released, display.screen)) {
                logger.log("openAndroidAuto: unplugged or closed while starting -- not opening")
                openingAa = false
                return@Thread
            }
            logger.log("openAndroidAuto: starting AA session probe")
            val probe = dev.caraalink.aa.AaSessionProbe(context)
            probe.onEstablished = { AndroidAutoServer.cancelNeedsTap(context) }
            probe.onGaveUp = { main.post { onAaNotResponding() } }
            probe.start()
            openingAa = false
            main.post { if (!released) showAaSurface() }
        }, "AA-server-check").start()
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var pollThread: Thread? = null

    /** Server listening but every handshake failed: tell the driver, keep retrying. */
    private fun onAaNotResponding() {
        if (!mayAutoOpenAa(released, display.screen)) return
        logger.log("AA handshake retries used up -- server not responding")
        display.showStatus(CarScreen.NOT_RESPONDING)
        AndroidAutoServer.notifyNeedsTap(context, notResponding = true)
        startServerPoll(NOT_RESPONDING_RETRY_MS)
    }

    /** While the car waits on the server, check it off the main thread and reopen Android Auto once it's up. */
    private fun startServerPoll(intervalMs: Long) {
        if (released || pollThread?.isAlive == true) return
        pollThread = Thread({
            try {
                while (true) {
                    Thread.sleep(intervalMs)
                    val screen = display.screen
                    val waiting = screen == CarScreen.WAITING || screen == CarScreen.NOT_RESPONDING
                    if (display.mode != CarDisplay.Mode.STATUS || !waiting) return@Thread
                    if (AndroidAutoServer.shouldAutoOpen(screen, AndroidAutoServer.isRunning())) {
                        main.post {
                            if (!released && display.mode == CarDisplay.Mode.STATUS &&
                                AndroidAutoServer.shouldAutoOpen(display.screen, true)
                            ) openAndroidAuto()
                        }
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "AA-server-poll").also { it.isDaemon = true; it.start() }
    }

    /**
     * Auto-recovery for a frozen (not disconnected) AA session: the TCP
     * socket can stay open with no data ever arriving again (head unit
     * reboot on the AA side, a wedged gearhead service, etc.) without
     * throwing anything AaSessionProbe's own reconnect logic would catch --
     * that logic only fires on an actual socket/TLS error. This pings a
     * session whose video went quiet and, if [aaStalled] says it's dead while
     * the car is actually showing the AA screen, tears down and restarts the
     * whole session instead of leaving a dead picture up indefinitely.
     */
    private val aaWatchdog = android.os.Handler(android.os.Looper.getMainLooper())
    // Confirmed from a real log: when gearhead's own head-unit-server is
    // wedged/recovering, a fixed 10s stall timeout fires faster than it can
    // actually come back -- every restarted probe's FIRST attempt alone (TLS
    // handshake against an unresponsive peer) was eating most of that 10s,
    // so the watchdog kept killing and replacing the probe (always logging
    // "attempt 1/8", never getting to attempt 2) every ~10-15s for 42
    // straight seconds before one attempt happened to land. That's a worse,
    // self-inflicted version of "have to restart head unit server" -- back
    // off the stall threshold on each consecutive watchdog-triggered restart
    // instead of hammering it at the same fixed interval forever.
    private var watchdogRestartStreak = 0
    private var helpedMarked = false
    private var inactiveSince = 0L
    private var statsAt = Triple(0L, 0L, 0L)

    /** One line per watchdog tick so a drive log shows the rate at every stage. */
    private fun logStats() {
        val (req, sent, enc) = statsAt
        logger.log("stats 5s: requests=${frameRequests - req} sent=${framesSent - sent} encoded=${framesEncoded - enc} " +
            "queued=${pullQueue.size} pending=$pendingRequests | ${dev.caraalink.diagnostics.PerfStats.summary()}")
        statsAt = Triple(frameRequests, framesSent, framesEncoded)
    }

    private val aaWatchdogTick = object : Runnable {
        override fun run() {
            logStats()
            val probe = dev.caraalink.aa.AaSessionProbe.active
            if (!helpedMarked && display.mode == CarDisplay.Mode.AA && probe?.hasReceivedVideo == true) {
                helpedMarked = true
                dev.caraalink.settings.AppSettings.setSupportHelped(context)
            }
            if (display.mode == CarDisplay.Mode.AA) {
                if (probe == null) {
                    // Session ended on its own (AA's Exit sends SHUTDOWN_REQUEST); don't leave a frozen frame up.
                    logger.log("AA watchdog: session ended on its own -- showing Closed")
                    watchdogRestartStreak = 0
                    display.showStatus(CarScreen.CLOSED)
                } else {
                    val staleMs = System.currentTimeMillis() - probe.lastVideoFrameAt
                    if (probe.isConnectionActive) inactiveSince = 0L
                    if (probe.hasReceivedVideo && !probe.isConnectionActive) {
                        // The probe owns reconnect backoff, but if it lasts this long the server is gone:
                        // fall back to the Waiting flow instead of leaving the last frame frozen.
                        val now = System.currentTimeMillis()
                        if (inactiveSince == 0L) inactiveSince = now
                        if (lostServer(connectionActive = false, inactiveForMs = now - inactiveSince)) {
                            logger.log("AA watchdog: no connection for ${now - inactiveSince}ms -- server lost")
                            inactiveSince = 0L
                            probe.stop()
                            if (mayAutoOpenAa(released, display.screen)) openAndroidAuto()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    if (!probe.hasReceivedVideo) {
                        val startupMs = staleMs
                        if (startupMs > AA_WATCHDOG_STARTUP_MS) {
                            // The server accepts but never answers ("goes deaf"); say so instead of a black screen.
                            logger.log("AA watchdog: no video after ${startupMs}ms startup grace -- not responding")
                            dev.caraalink.diagnostics.PerfStats.aaReconnects++
                            probe.stop()
                            onAaNotResponding()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    val stallThreshold = (AA_WATCHDOG_STALL_MS * (1 shl watchdogRestartStreak.coerceAtMost(3)))
                        .coerceAtMost(AA_WATCHDOG_STALL_MAX_MS)
                    // Read before the ping goes out: its answer counts on the next tick.
                    val silentMs = System.currentTimeMillis() - probe.lastMessageAt
                    if (staleMs >= AA_WATCHDOG_CHECK_MS) probe.ping()
                    if (aaStalled(silentMs, staleMs, stallThreshold)) {
                        logger.log("AA watchdog: no video frame in ${staleMs}ms, silent for ${silentMs}ms (threshold ${stallThreshold}ms, " +
                            "streak $watchdogRestartStreak) -- restarting session")
                        dev.caraalink.diagnostics.PerfStats.aaReconnects++
                        watchdogRestartStreak++
                        probe.stop()
                        if (mayAutoOpenAa(released, display.screen)) openAndroidAuto()
                    } else if (staleMs < AA_WATCHDOG_CHECK_MS) {
                        // A frame actually arrived since the last tick -- the
                        // session is genuinely healthy again, not just early
                        // in its grace window. Reset the backoff.
                        watchdogRestartStreak = 0
                    }
                }
            }
            aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
        }
    }

    private fun showAaSurface() {
        aaWatchdog.removeCallbacks(aaWatchdogTick)
        aaWatchdog.postDelayed(aaWatchdogTick, AA_WATCHDOG_CHECK_MS)
        // No mid-session resolution/DPI renegotiation exists in AA (confirmed,
        // see roadmap.md) -- the only way to apply a changed video setting is
        // a full reconnect, so arm the bus SettingsActivity signals through.
        dev.caraalink.aa.AaReconnectBus.onVideoSettingsChanged = {
            logger.log("AA video settings changed -- reconnecting session")
            // A tick before the reopen would take the stopped session for an exit and stay on Closed.
            aaWatchdog.removeCallbacks(aaWatchdogTick)
            dev.caraalink.aa.AaSessionProbe.active?.stop()
            // A warm restart needs a moment for gearhead to tear down the old session.
            aaWatchdog.postDelayed({ if (mayAutoOpenAa(released, display.screen)) openAndroidAuto() }, 1500)
        }
        val config = dev.caraalink.aa.AaServiceDiscovery.configFromSettings(context)
        val fillMode = dev.caraalink.settings.AppSettings.aaFillMode(context)
        logger.log(
            "AA config: resolution=${config.resolution.width}x${config.resolution.height} " +
                "fps=${config.frameRate} density=${config.density} " +
                "widthMargin=${config.widthMargin} heightMargin=${config.heightMargin} " +
                "autoCrop=${dev.caraalink.settings.AppSettings.aaAutoCrop(context)} fillMode=$fillMode " +
                "carScreen=${dev.caraalink.link.CarScreenInfo.width}x${dev.caraalink.link.CarScreenInfo.height}",
        )
        // A restart dismisses the old presentation while staying in AA; only a real exit
        // (showStatus sets mode away from AA first) should stop the probe in onSurface(null).
        val myProbe = dev.caraalink.aa.AaSessionProbe.active
        display.showAa(
            videoWidth = config.resolution.width,
            videoHeight = config.resolution.height,
            widthMargin = config.widthMargin,
            heightMargin = config.heightMargin,
            onSurface = { surface ->
                if (surface != null && myProbe != null && passthroughAllowed(config)) {
                    enterPassthrough(myProbe)
                } else if (surface != null) {
                    val dec = dev.caraalink.aa.AaVideoDecoder(config.resolution.width, config.resolution.height)
                    dec.start(surface)
                    dec.onKeyframeNeeded = { myProbe?.requestKeyframe() }
                    aaDecoder = dec
                    myProbe?.attachVideoSink { ts, nal -> aaDecoder?.feed(ts, nal) }
                } else {
                    exitPassthrough(myProbe)
                    // End the session for real when leaving AA, not on a restart's teardown.
                    // The phone mirror only covers AA while parked; AA keeps running underneath.
                    if (display.mode == dev.caraalink.video.CarDisplay.Mode.STATUS &&
                        dev.caraalink.aa.AaSessionProbe.active === myProbe
                    ) {
                        myProbe?.stop()
                    }
                    aaDecoder?.stop()
                    aaDecoder = null
                }
            },
            onTouch = { pointers, actionIndex, action ->
                dev.caraalink.aa.AaSessionProbe.active?.sendTouch(pointers, actionIndex, action)
            },
        )
    }

    // --- MirrorHost ---

    override fun onCaptureConfig(config: CaptureConfig) {
        val previous = this.config
        this.config = config
        CarScreenInfo.update(config.width, config.height)
        val fps = if (config.wantFps > 0) config.wantFps else 30
        // The car's own request, as CarbitLink sends it; the setting only covers a car that asks for none.
        val bitRate = if (config.bitRate > 0) config.bitRate else dev.caraalink.settings.AppSettings.videoBitrateKbps(context) * 1000
        // The dongle re-sends this CONFIG_CAPTURE control message on its own
        // periodically -- not just on an actual resolution/orientation change
        // -- confirmed from a real log: it showed up twice (~9s apart) during
        // a single unbroken AA session with nothing touched on either end.
        // Tearing down and reallocating the encoder/display on every one of
        // those stomped the surface AA's own video was actively streaming
        // into (BufferQueue abandoned, frames dropped), which is the visible
        // glitch/artifacting the owner reported -- and happened right before
        // that AA session died outright. Skip the rebuild when nothing the
        // encoder actually cares about changed.
        if (encoder != null && previous == config && bitRate == lastBitRate) {
            logger.log("CONFIG_CAPTURE repeated with no change -- not rebuilding encoder")
            return
        }
        lastBitRate = bitRate
        encoder?.release()
        val enc = CarVideoEncoder(config.encodeWidth, config.encodeHeight, fps, bitRate, ::onEncodedFrame, logger::log)
        try {
            enc.start()
        } catch (e: Exception) {
            logger.log("encoder start failed: $e")
            return
        }
        synchronized(frameLock) {
            if (!passthrough || awaitingAa) codecConfig = null
            encoderConfig = null
            configSent = false
            clearQueueLocked()
        }
        encoder = enc
        if (passthrough && !awaitingAa) enc.setSuspended(true)
        display.attach(enc.inputSurface, config.encodeWidth, config.encodeHeight)
        // First point the car display exists; once per session, since every CONFIG_CAPTURE lands here.
        if (!autoLaunchedAa) {
            autoLaunchedAa = true
            // Re-checked here: wireless reaches this point seconds after the user may have tapped «دعمت قبل كده».
            if (showSupportPage && !dev.caraalink.settings.AppSettings.supported(context)) {
                logger.log("showing the monthly support page before Android Auto")
                dev.caraalink.settings.AppSettings.setSupportCarPageShownAt(context, System.currentTimeMillis())
                display.showStatus(CarScreen.SUPPORT)
            } else {
                openAndroidAuto()
            }
        }
    }

    @Volatile private var autoLaunchedAa = false

    /** The car needs a fresh keyframe: from AA itself in passthrough, else from our encoder. */
    private fun requestKey() {
        if (passthrough && !awaitingAa) dev.caraalink.aa.AaSessionProbe.active?.requestKeyframe() else encoder?.requestKeyFrame()
    }

    private fun passthroughAllowed(aa: dev.caraalink.aa.AaServiceDiscovery.Config): Boolean {
        val car = config ?: return false
        val ok = dev.caraalink.settings.AppSettings.aaPassthrough(context) &&
            transport !is QdTransport &&
            aa.widthMargin == 0 && aa.heightMargin == 0 &&
            aa.resolution.width == car.encodeWidth && aa.resolution.height == car.encodeHeight
        if (dev.caraalink.settings.AppSettings.aaPassthrough(context) && !ok) {
            logger.log("passthrough off: AA ${aa.resolution.width}x${aa.resolution.height} margins " +
                "${aa.widthMargin}/${aa.heightMargin}, car ${car.encodeWidth}x${car.encodeHeight}, transport=${transport?.javaClass?.simpleName}")
        }
        return ok
    }

    private fun enterPassthrough(probe: dev.caraalink.aa.AaSessionProbe) {
        synchronized(frameLock) {
            // The encoder keeps feeding the car until AA's first keyframe; see [awaitingAa].
            passthrough = true
            awaitingAa = true
            pendingAaConfig = null
        }
        probe.deferVideoAcks = true
        probe.onVideoSessionStart = ::onAaVideoSessionStart
        probe.setRawVideoSink { _, nal -> onAaFrame(nal) }
        logger.log("passthrough armed: our screen stays on the car until Android Auto's first keyframe")
        // A mid-session attach has no fresh SPS/PPS + IDR coming on its own.
        probe.requestKeyframe()
    }

    private fun exitPassthrough(probe: dev.caraalink.aa.AaSessionProbe?) {
        if (!passthrough) return
        probe?.setRawVideoSink(null)
        probe?.onVideoSessionStart = null
        probe?.deferVideoAcks = false
        synchronized(frameLock) {
            clearQueueLocked()
            passthrough = false
            awaitingAa = false
            codecConfig = encoderConfig
            configSent = false
            waitingForKey = true
        }
        // Any frames AA still counts as in flight: release them so it isn't stuck if the session continues.
        repeat(4) { probe?.ackVideoFrame() }
        logger.log("passthrough off: back to the encoder")
        encoder?.setSuspended(false)
        encoder?.requestKeyFrame()
        display.redraw()
    }

    /** One AA video message: SPS/PPS, an IDR, or a P-frame. */
    private fun onAaFrame(nal: ByteArray) {
        val probe = dev.caraalink.aa.AaSessionProbe.active
        if (!passthrough) { probe?.ackVideoFrame(); return }
        val kind = H264.kind(nal)
        if (awaitingAa) {
            when (kind) {
                // Codec config is acked by the probe on receipt.
                H264.Kind.CONFIG -> { synchronized(frameLock) { pendingAaConfig = nal }; return }
                // A P-frame can't start the car's decoder; keep asking for a keyframe (rate-limited).
                H264.Kind.OTHER -> { probe?.ackVideoFrame(); probe?.requestKeyframe(); return }
                H264.Kind.IDR -> switchToAa(probe)
            }
        }
        deliverFrame(nal, isConfig = kind == H264.Kind.CONFIG, isKey = kind == H264.Kind.IDR, fromAa = true)
    }

    /** AA's first keyframe: from here on the car only gets AA's stream, starting with its SPS/PPS. */
    private fun switchToAa(probe: dev.caraalink.aa.AaSessionProbe?) {
        synchronized(frameLock) {
            if (!awaitingAa) return
            pullQueue.clear() // encoder frames, never acked
            awaitingAa = false
            codecConfig = pendingAaConfig ?: probe?.lastCodecConfig
            configSent = false
            waitingForKey = false
        }
        encoder?.setSuspended(true)
        logger.log("passthrough on: Android Auto's H.264 goes to the car unchanged")
    }

    /** Caller holds [frameLock]. Drops queued frames, acking any that came from AA. */
    /**
     * AA restarted its video stream (config + IDR follow). Frames still queued belong to the old session:
     * acking them would credit the new session's window, so AA overfills the queue and every overflow
     * asks for another keyframe -- which restarts the session again. Drop them unacked instead.
     */
    private fun onAaVideoSessionStart() {
        synchronized(frameLock) {
            if (!passthrough || awaitingAa) return
            if (pullQueue.isNotEmpty()) logger.log("AA video restarted: dropping ${pullQueue.size} stale frames")
            pullQueue.clear()
        }
    }

    /** In passthrough AA's ack window bounds the queue; it must hold every frame AA may have in flight. */
    private fun pullQueueLimit() =
        if (passthrough) maxOf(MAX_PULL_QUEUE, dev.caraalink.aa.AaSessionProbe.PASSTHROUGH_MAX_IN_FLIGHT) else MAX_PULL_QUEUE

    private fun clearQueueLocked() {
        if (passthrough && !awaitingAa) repeat(pullQueue.size) { dev.caraalink.aa.AaSessionProbe.active?.ackVideoFrame() }
        pullQueue.clear()
    }

    override fun onStartVideo(): Boolean {
        requestKey()
        return encoder != null
    }

    override fun onTouch(action: Int, x: Int, y: Int) {
        val c = config ?: return
        val enc = encoder ?: return
        // Car coordinates are in its own screen size; the encoder may be a few pixels smaller.
        val fx = x * enc.width.toFloat() / c.width
        val fy = y * enc.height.toFloat() / c.height
        display.touch(action, fx, fy)
    }

    // --- Phone mirror (parked only) ---

    /** Last drivingMode from the car; null until it reports one, which counts as driving. */
    @Volatile private var drivingMode: Int? = null
    private var mirror: dev.caraalink.video.PhoneMirror? = null

    /** Told when the mirror starts or stops, so the notification can offer the right action. */
    @Volatile var onMirrorChanged: ((Boolean) -> Unit)? = null

    val mirroring: Boolean get() = mirror != null

    fun parked(): Boolean = ParkGate.parked(drivingMode, features.speedMps())

    private fun onDrivingMode(mode: Int) {
        if (mode != drivingMode) logger.log("car drivingMode $mode (${if (mode == ParkGate.DRIVING_MODE_PARKED) "parked" else "driving"})")
        drivingMode = mode
        MirrorState.parked = parked()
        if (mode != ParkGate.DRIVING_MODE_PARKED) main.post { stopMirror("car reports driving") }
    }

    /** Re-checks the gate every second while mirroring; GPS speed has no event of its own. */
    private val mirrorGate = object : Runnable {
        override fun run() {
            if (mirror == null) return
            MirrorState.parked = parked()
            if (!parked()) stopMirror("not parked any more (drivingMode=$drivingMode speed=${features.speedMps()})")
            else main.postDelayed(this, MIRROR_GATE_CHECK_MS)
        }
    }

    /** Main thread. Shows the phone's screen on the car while parked; false (and the projection stopped) otherwise. */
    fun startMirror(projection: android.media.projection.MediaProjection): Boolean {
        if (released || encoder == null || !parked()) {
            logger.log("mirror refused: released=$released encoder=${encoder != null} drivingMode=$drivingMode speed=${features.speedMps()}")
            runCatching { projection.stop() }
            return false
        }
        mirror?.stop()
        val m = dev.caraalink.video.PhoneMirror(context, projection) { main.post { onMirrorEnded() } }
        mirror = m
        MirrorState.mirroring = true
        logger.log("mirror on: phone screen to the car (parked)")
        // Leaving AA's view ends passthrough (onSurface(null)); the encoder then carries the mirror.
        display.showMirror { surface, w, h -> if (mirror === m) m.attach(surface, w, h) }
        main.removeCallbacks(mirrorGate)
        main.postDelayed(mirrorGate, MIRROR_GATE_CHECK_MS)
        onMirrorChanged?.invoke(true)
        return true
    }

    /** Main thread. Back to Android Auto. */
    fun stopMirror(reason: String, returnToAa: Boolean = true) {
        val m = mirror ?: return
        mirror = null
        MirrorState.mirroring = false
        main.removeCallbacks(mirrorGate)
        m.stop()
        logger.log("mirror off: $reason")
        onMirrorChanged?.invoke(false)
        if (returnToAa && !released) returnFromMirror()
    }

    /** The capture ended by itself (e.g. the driver used the system's stop control). */
    private fun onMirrorEnded() {
        if (mirror == null) return
        mirror = null
        MirrorState.mirroring = false
        main.removeCallbacks(mirrorGate)
        logger.log("mirror off: screen capture stopped")
        onMirrorChanged?.invoke(false)
        if (!released) returnFromMirror()
    }

    private fun returnFromMirror() {
        if (dev.caraalink.aa.AaSessionProbe.active != null) showAaSurface() else openAndroidAuto()
    }

    private var lastCarKeyAt = 0L

    /** Steering-wheel buttons. A held button repeats, so anything within [KEY_REPEAT_GAP_MS] of the last is the same press. */
    private fun onCarKey(code: Int, type: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        val repeat = now - lastCarKeyAt < KEY_REPEAT_GAP_MS
        lastCarKeyAt = now
        if (repeat) return
        logger.log("car button $code type=$type")
        if (code == PxcChannel.CAR_KEY_VOICE) {
            dev.caraalink.aa.AaSessionProbe.active?.sendKey(dev.caraalink.aa.AaServiceDiscovery.KEYCODE_SEARCH)
        }
    }

    override fun onKey(key: Int) {
        logger.log("car key $key")
        if (key == MirrorControlChannel.KEY_HOME || key == MirrorControlChannel.KEY_BACK) {
            if (mirror != null) main.post { stopMirror("car home/back key") } else closeAa()
        }
    }

    override fun onDataStreamOpen(stream: MirrorStream) {
        synchronized(frameLock) {
            dataStream = stream
            configSent = false
            waitingForKey = true
            pendingRequests = 0
            clearQueueLocked()
        }
        logger.log("data stream open; encoded so far=$framesEncoded, requesting keyframe")
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }
        requestKey()
        display.redraw()
    }

    override fun onDataStreamClosed(stream: MirrorStream) {
        synchronized(frameLock) { if (dataStream === stream) dataStream = null }
        logger.log("data stream closed; requests=$frameRequests sent=$framesSent encoded=$framesEncoded")
    }

    override fun onFrameRequested(stream: MirrorStream) {
        frameRequests++
        if (frameRequests <= 3 || frameRequests % 100 == 0L) logger.log("frame request #$frameRequests (queued=${pullQueue.size})")
        synchronized(frameLock) {
            // CarbitLink waits up to 200 ms for the encoder instead of answering "none",
            // so hold the request and answer when the next frame lands.
            val next = pullQueue.poll()
            if (next == null) {
                pendingRequests++
                scheduleStarvationCheck(stream)
                return
            }
            sendFrameLocked(stream, next)
            if (passthrough && !awaitingAa) dev.caraalink.aa.AaSessionProbe.active?.ackVideoFrame()
        }
    }

    private val watchdog = android.os.Handler(android.os.Looper.getMainLooper())

    /** If the encoder stalls, answer with an empty frame as CarbitLink does; replaying an old one jumps the picture back. */
    private fun scheduleStarvationCheck(stream: MirrorStream) {
        val sentBefore = framesSent
        watchdog.postDelayed({
            synchronized(frameLock) {
                // Anything sent since this request means the encoder is alive and the request will be answered.
                if (framesSent == sentBefore && pendingRequests > 0 && dataStream === stream) {
                    pendingRequests--
                    stream.write(MirrorDataChannel.NO_FRAME)
                    // Passthrough still waiting on AA's keyframe: the first request can go out before AA's
                    // link is up and be lost, and the car gives up after ~7 s of nothing. Keep asking
                    // (requestKeyframe limits itself to one a second).
                    if (passthrough && (awaitingAa || waitingForKey)) dev.caraalink.aa.AaSessionProbe.active?.requestKeyframe()
                    // A still screen gives the encoder nothing, so a waiting car never got a keyframe.
                    if (!passthrough || awaitingAa) display.redraw()
                }
            }
        }, ENCODER_STALL_MS)
    }

    /** Caller holds [frameLock]. Codec config always precedes the first frame. */
    private fun sendFrameLocked(stream: MirrorStream, frame: ByteArray) {
        val cfg = codecConfig
        if (!configSent && cfg != null) {
            stream.write(MirrorDataChannel.frame(cfg) + MirrorDataChannel.frame(frame))
            configSent = true
        } else {
            stream.write(MirrorDataChannel.frame(frame))
        }
        framesSent++
        if (framesSent <= 3 || framesSent % 300 == 0L) logger.log("frame sent #$framesSent (${frame.size} bytes)")
    }

    private fun onEncodedFrame(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        framesEncoded++
        if (framesEncoded <= 2) logger.log("encoder output #$framesEncoded config=$isConfig key=$isKey ${data.size} bytes")
        if (isConfig) synchronized(frameLock) { encoderConfig = data }
        // In passthrough the encoder only renders an idle Presentation; the car gets AA's frames instead.
        // (Checked again under the lock in deliverFrame: the switch to AA can land in between.)
        if (passthrough && !awaitingAa) return
        deliverFrame(data, isConfig, isKey, fromAa = false)
    }

    /**
     * Hands one frame to the car, from either the encoder or (passthrough)
     * Android Auto. An AA frame is acked once it leaves our hands -- sent,
     * queued-then-sent, or dropped -- which is what paces AA to the car.
     */
    private fun deliverFrame(data: ByteArray, isConfig: Boolean, isKey: Boolean, fromAa: Boolean) {
        val probe = if (fromAa) dev.caraalink.aa.AaSessionProbe.active else null
        if (!isConfig) dev.caraalink.diagnostics.PerfStats.recordMirrorFrame(data.size)
        val pull = (config?.wantFps ?: 0) == 0
        synchronized(frameLock) {
            if (!fromAa && passthrough && !awaitingAa) return
            if (isConfig) {
                // AA's codec config is acked by the probe on receipt; it isn't a deferred frame.
                codecConfig = data
                configSent = false
                return
            }
            val stream = dataStream ?: run { probe?.ackVideoFrame(); return }
            // The car's decoder needs to start on a keyframe, and to restart on one after a dropped frame.
            if (waitingForKey) {
                if (!isKey) {
                    dev.caraalink.diagnostics.PerfStats.mirrorFramesDropped++
                    probe?.ackVideoFrame()
                    requestKey()
                    return
                }
                waitingForKey = false
            }
            if (pull) {
                if (pendingRequests > 0) {
                    pendingRequests--
                    sendFrameLocked(stream, data)
                    probe?.ackVideoFrame()
                    return
                }
                if (pullQueue.size >= pullQueueLimit()) {
                    // Every later P-frame references this dropped one, so hold them all until a keyframe.
                    if (fromAa) logger.log("passthrough queue full: queued=${pullQueue.size} unacked=${probe?.unackedVideoFrames} key=$isKey")
                    if (!isKey) { waitingForKey = true; probe?.ackVideoFrame(); requestKey(); return }
                    dev.caraalink.diagnostics.PerfStats.mirrorFramesDropped += pullQueue.size
                    clearQueueLocked()
                }
                pullQueue.add(data)
                return
            }
            if (stream.backlogAgeMs() > MAX_PUSH_LAG_MS) {
                if (!isKey) { waitingForKey = true; probe?.ackVideoFrame(); requestKey(); return }
                stream.clearBacklog()
            }
            sendFrameLocked(stream, data)
            probe?.ackVideoFrame()
        }
    }

    companion object {
        private const val TAG = "CarSession"
        private const val APPSTATUS_BACKGROUND = 0x20030
        private const val MAX_PULL_QUEUE = 2
        private const val KEY_REPEAT_GAP_MS = 600L
        private const val ENCODER_STALL_MS = 200L
        /** A frame queued longer than this means the car fell behind: skip ahead to a fresh keyframe. */
        private const val MAX_PUSH_LAG_MS = 150L
        private const val AA_WATCHDOG_CHECK_MS = 5_000L
        private const val AA_WATCHDOG_STALL_MS = 10_000L
        private const val AA_WATCHDOG_STARTUP_MS = 60_000L
        private const val AA_WATCHDOG_STALL_MAX_MS = 60_000L
        private const val AA_VIDEO_STALL_MS = 90_000L
        private const val SERVER_POLL_MS = 2_000L
        private const val NOT_RESPONDING_RETRY_MS = 5_000L

        private const val LOST_SERVER_MS = 30_000L

        /** Automatic reopens (restarts, retries, polls) must not undo an unplug or a deliberate exit. */
        internal fun mayAutoOpenAa(released: Boolean, screen: CarScreen): Boolean =
            !released && screen != CarScreen.CLOSED && screen != CarScreen.SUPPORT

        /** A still screen is fine while Android Auto answers pings; its clock still redraws every minute. */
        internal fun aaStalled(silentMs: Long, videoStaleMs: Long, silentLimitMs: Long): Boolean =
            silentMs > silentLimitMs || videoStaleMs > AA_VIDEO_STALL_MS

        /** Reconnect backoff that long means Android Auto's server is gone, not just restarting. */
        internal fun lostServer(connectionActive: Boolean, inactiveForMs: Long): Boolean =
            !connectionActive && inactiveForMs >= LOST_SERVER_MS

        // AA's head unit server never answers again after a connection we close, so probe by bind, not connect.
        private const val MIRROR_GATE_CHECK_MS = 1000L

        internal fun isListening(port: Int): Boolean = runCatching {
            java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).close()
            false
        }.getOrElse { it is java.net.BindException }
    }
}
