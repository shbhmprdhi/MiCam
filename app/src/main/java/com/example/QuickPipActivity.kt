package com.example

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.Surface
import android.view.TextureView
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.core.data.StartupPerfTracker
import com.example.core.data.datastore.FastBootCache
import com.example.core.protocol.StreamQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

/**
 * Ultra-fast standalone Picture-in-Picture activity launched directly from home-screen widgets.
 *
 * Streams 360p HEVC cleanly inside the floating PiP window with:
 * - Mute / Unmute
 * - Switch Camera (cycles across configured cameras directly inside PiP)
 * - Open 2K View (both action button AND native PiP expand open QuickView2K for the current camera)
 */
class QuickPipActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var targetDid: String = ""
    @Volatile private var resolvedCameraId: String? = null
    @Volatile private var isMuted: Boolean = true
    private var handedOffTo2K: Boolean = false
    private var hasEnteredPip: Boolean = false
    private var isCurrentlyInPip: Boolean = false
    private var activeSurface: Surface? = null
    private var receiverRegistered = false
    private var streamSwitchJob: Job? = null
    private var frameObserverJob: Job? = null

    private lateinit var snapView: ImageView
    private lateinit var textureView: TextureView
    private lateinit var badgeView: TextView

    private val actionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_QUICK_MUTE -> {
                    isMuted = !isMuted
                    val camId = resolvedCameraId
                    if (camId != null) {
                        val app = application as MiCamApp
                        scope.launch { app.repository.streamEngine.setMuted(camId, isMuted) }
                    }
                    updatePipActions()
                }
                ACTION_QUICK_SWITCH -> switchToNextCamera()
                ACTION_QUICK_OPEN_2K -> openCurrentCameraIn2K()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_quick_pip)

        snapView = findViewById(R.id.quick_pip_snapshot)
        textureView = findViewById(R.id.quick_pip_texture)
        badgeView = findViewById(R.id.quick_pip_badge)

        targetDid = intent?.getStringExtra(MiCamApp.EXTRA_CAMERA_DID).orEmpty()
        val src = intent?.getStringExtra(MiCamApp.EXTRA_SOURCE) ?: "widget_pip"
        StartupPerfTracker.markLaunchSourceIfWarm(src, targetDid.ifBlank { "default" })

        val app = application as MiCamApp
        val fastSnap = app.fastBootCache.readFast()
        if (targetDid.isBlank()) {
            targetDid = fastSnap.cameras.firstOrNull()?.did
                ?: fastSnap.cameras.firstOrNull()?.id
                ?: "groundfloor"
        }

        // Enter PiP immediately inside onCreate() for split-second floating window transition
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val entered = enterPictureInPictureMode(buildPipParams())
                if (entered) {
                    hasEnteredPip = true
                    isCurrentlyInPip = true
                }
                StartupPerfTracker.markPipEnter()
            }
        }

        val filter = IntentFilter().apply {
            addAction(ACTION_QUICK_MUTE)
            addAction(ACTION_QUICK_SWITCH)
            addAction(ACTION_QUICK_OPEN_2K)
        }
        ContextCompat.registerReceiver(this, actionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                val surface = Surface(st)
                activeSurface = surface
                bindCurrentCameraToSurface(surface, width, height)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                val camId = resolvedCameraId
                if (camId != null && !handedOffTo2K) {
                    app.repository.getDecoderLadder(camId).detachSurface(activeSurface)
                }
                activeSurface?.release()
                activeSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }

        paintSnapshotAndStartCamera(targetDid, isInitial = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newDid = intent.getStringExtra(MiCamApp.EXTRA_CAMERA_DID).orEmpty()
        if (newDid.isNotBlank() && newDid != targetDid) {
            switchToCameraDid(newDid)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isCurrentlyInPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            hasEnteredPip = true
        }
    }

    override fun onResume() {
        super.onResume()
        // Native PiP Expand transitions to RESUMED while !isInPictureInPictureMode;
        // clicking PiP Close ('X') never resumes the activity.
        val inPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) isInPictureInPictureMode else false
        if (hasEnteredPip && !inPip && !isFinishing && !handedOffTo2K) {
            openCurrentCameraIn2K()
        }
    }

    private fun openCurrentCameraIn2K() {
        if (handedOffTo2K) return
        handedOffTo2K = true
        val didToOpen = targetDid
        startActivity(MiCamApp.createOpenQuickView2KIntent(this, didToOpen, source = "widget_pip_expand"))
        finish()
    }

    private fun switchToNextCamera() {
        val app = application as MiCamApp
        val fastCams = app.fastBootCache.readFast().cameras.mapNotNull { it.did.ifBlank { it.id }.takeIf(String::isNotBlank) }
        val engineCams = app.repository.streamEngine.cameraStates.value.mapNotNull { it.did.ifBlank { it.id }.takeIf(String::isNotBlank) }
        val ordered = if (fastCams.isNotEmpty()) fastCams else engineCams
        if (ordered.size < 2) return
        val currentIdx = ordered.indexOfFirst { it == targetDid }.takeIf { it >= 0 } ?: 0
        val nextDid = ordered[(currentIdx + 1) % ordered.size]
        switchToCameraDid(nextDid)
    }

    private fun switchToCameraDid(nextDid: String) {
        val app = application as MiCamApp
        val oldCamId = resolvedCameraId
        if (oldCamId != null) {
            app.repository.getDecoderLadder(oldCamId).detachSurface(activeSurface)
            app.repository.streamEngine.pauseVideoForCamera(oldCamId)
        }
        resolvedCameraId = null
        targetDid = nextDid
        runOnUiThread {
            textureView.animate().cancel()
            textureView.alpha = 0f
        }
        paintSnapshotAndStartCamera(nextDid, isInitial = false)
        updatePipActions()
    }

    private fun paintSnapshotAndStartCamera(did: String, isInitial: Boolean) {
        val app = application as MiCamApp
        val fastSnap = app.fastBootCache.readFast()
        val camTitle = FastBootCache.toWidgetTitleCase(
            fastSnap.cameras.firstOrNull { it.did == did || it.id == did }?.displayName ?: did
        )
        runOnUiThread {
            badgeView.text = "$camTitle · 360p"
            app.fastBootCache.snapshotPathForDid(did)?.let { path ->
                runCatching { BitmapFactory.decodeFile(path) }.getOrNull()?.let { bmp ->
                    snapView.setImageBitmap(bmp)
                    if (isInitial) StartupPerfTracker.markCachedThumb()
                }
            } ?: snapView.setImageDrawable(null)
        }

        frameObserverJob?.cancel()
        streamSwitchJob?.cancel()
        streamSwitchJob = scope.launch {
            app.ensureSingleCameraBootForWidget(did)
            if (targetDid != did) return@launch
            val camId = app.repository.streamEngine.resolveCameraIdByDid(did) ?: return@launch
            resolvedCameraId = camId
            // Always run floating widget PiP at 360p (same as 2K screen in PiP mode)
            runCatching { app.repository.streamEngine.switchQuality(camId, StreamQuality.SD_360P) }
            runCatching { app.repository.streamEngine.setMuted(camId, isMuted) }
            val surf = activeSurface
            if (surf != null && surf.isValid && targetDid == did) {
                app.repository.getDecoderLadder(camId).bindSurface(
                    surf,
                    textureView.width.coerceAtLeast(640),
                    textureView.height.coerceAtLeast(360)
                )
            }
            observeFirstCleanFrame(did, camId, camTitle, requireFreshRender = !isInitial)
        }
    }

    private fun bindCurrentCameraToSurface(surface: Surface, w: Int, h: Int) {
        val app = application as MiCamApp
        val expectedDid = targetDid
        scope.launch {
            val camId = resolvedCameraId ?: app.repository.streamEngine.resolveCameraIdByDid(expectedDid) ?: return@launch
            if (targetDid != expectedDid) return@launch
            resolvedCameraId = camId
            val fastSnap = app.fastBootCache.readFast()
            val camTitle = FastBootCache.toWidgetTitleCase(
                fastSnap.cameras.firstOrNull { it.did == expectedDid || it.id == expectedDid }?.displayName ?: expectedDid
            )
            app.repository.getDecoderLadder(camId).bindSurface(surface, w.coerceAtLeast(640), h.coerceAtLeast(360))
            observeFirstCleanFrame(expectedDid, camId, camTitle, requireFreshRender = false)
        }
    }

    private fun observeFirstCleanFrame(
        expectedDid: String,
        camId: String,
        camTitle: String,
        requireFreshRender: Boolean
    ) {
        val app = application as MiCamApp
        frameObserverJob?.cancel()
        frameObserverJob = scope.launch {
            val stateFlow = app.repository.getDecoderLadder(camId).state
            if (requireFreshRender && stateFlow.value.isRendering) {
                // Wait for the previous camera/decoder cycle to clear before accepting a new frame
                stateFlow.firstOrNull { !it.isRendering }
            }
            stateFlow.firstOrNull { it.isRendering }?.let {
                if (targetDid == expectedDid && resolvedCameraId == camId) {
                    runOnUiThread {
                        badgeView.text = "$camTitle · 360p"
                        textureView.animate().alpha(1f).setDuration(180L).start()
                    }
                }
            }
        }
    }

    private fun updatePipActions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { setPictureInPictureParams(buildPipParams()) }
        }
    }

    private fun buildPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(true)
            builder.setSeamlessResizeEnabled(true)
        }

        val mutePi = PendingIntent.getBroadcast(
            this, 501, Intent(ACTION_QUICK_MUTE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val switchPi = PendingIntent.getBroadcast(
            this, 502, Intent(ACTION_QUICK_SWITCH).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val open2kPi = PendingIntent.getBroadcast(
            this, 503, Intent(ACTION_QUICK_OPEN_2K).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteTitle = if (isMuted) getString(R.string.pip_action_unmute) else getString(R.string.pip_action_mute)
        val muteIcon = if (isMuted) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off
        builder.setActions(
            listOf(
                RemoteAction(Icon.createWithResource(this, muteIcon), muteTitle, muteTitle, mutePi),
                RemoteAction(Icon.createWithResource(this, android.R.drawable.ic_popup_sync), getString(R.string.pip_action_switch), "Switch camera", switchPi),
                RemoteAction(Icon.createWithResource(this, android.R.drawable.ic_menu_view), getString(R.string.pip_action_open_2k), "Open 2K View", open2kPi)
            )
        )
        return builder.build()
    }

    override fun onDestroy() {
        frameObserverJob?.cancel()
        streamSwitchJob?.cancel()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(actionReceiver) }
            receiverRegistered = false
        }
        val camId = resolvedCameraId
        if (camId != null && !handedOffTo2K) {
            val app = application as MiCamApp
            app.repository.streamEngine.pauseVideoForCamera(camId)
            app.repository.getDecoderLadder(camId).detachSurface(activeSurface)
        }
        activeSurface?.release()
        activeSurface = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_QUICK_MUTE = "com.aistudio.micam.QUICK_PIP_MUTE"
        const val ACTION_QUICK_SWITCH = "com.aistudio.micam.QUICK_PIP_SWITCH"
        const val ACTION_QUICK_OPEN_2K = "com.aistudio.micam.QUICK_PIP_OPEN_2K"
    }
}

