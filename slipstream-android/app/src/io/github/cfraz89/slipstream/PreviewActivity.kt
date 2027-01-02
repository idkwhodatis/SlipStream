package io.github.cfraz89.slipstream

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import io.github.cfraz89.slipstream.launcher.LauncherPreview
import io.github.cfraz89.slipstream.aa.AndroidAuto

/** The device's display, Slipstream's or Android Auto's, rendered on the phone. Closes when its app exits. */
class PreviewActivity : ComponentActivity(), ProfileEditor {
    override val editingProfile: String?
        get() = intent.getStringExtra(Profiles.EXTRA_PROFILE)
            ?: intent.getStringExtra(EXTRA_PROFILE_NAME)?.let { name -> Profiles.all(this).firstOrNull { it.name == name }?.id }

    companion object {
        /** Nothing's on top for a moment as one app gives way to another. */
        private const val GONE_MS = 500L
        /** Also for screenshots: `am start --ei width 1080 --ei height 600`. */
        private const val EXTRA_WIDTH = "width"
        private const val EXTRA_HEIGHT = "height"
        /** `--es profile Barbie`. */
        private const val EXTRA_PROFILE_NAME = "profile"

        /** At [panel], else the view's size. */
        fun intent(context: Context, panel: Pair<Int, Int>?): Intent =
            Intent(context, PreviewActivity::class.java).apply {
                panel?.let { (w, h) -> putExtra(EXTRA_WIDTH, w).putExtra(EXTRA_HEIGHT, h) }
            }
    }

    /** Defaults to the view's size. */
    private val panel by lazy {
        val w = intent.getIntExtra(EXTRA_WIDTH, 0)
        val h = intent.getIntExtra(EXTRA_HEIGHT, 0)
        if (w > 0 && h > 0) w to h else null
    }
    private var viewSize = 0 to 0

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var output: Surface? = null
    private class Opened(val surface: Surface, val handle: PreviewDisplay.Open)
    @Volatile private var opened: Opened? = null
    private val exit: () -> Unit = { runOnUiThread(::finish) }
    private var appWatch: Job? = null
    private val snackbars = SnackbarHostState()
    private lateinit var zoom: PreviewZoom
    /** The display has drawn, or failed to open: no need of the thumbnail over it. */
    private var settled by mutableStateOf(false)

    override fun finish() {
        if (zoom.closing()) closeDisplay() else super.finish()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        zoom = PreviewZoom.take(this, recreated = savedInstanceState != null)
        // Settings won't open it then; this is the shell's way in.
        if (PhoneRemoteActivity.connected) {
            Log.w("slipstream", "No preview while the device's connected")
            finish()
            return
        }
        window.setDecorFitsSystemWindows(false)
        LauncherPreview.onExit = exit
        setContent {
            SlipstreamTheme {
                zoom.Animate()
                val colors = MaterialTheme.colorScheme
                Surface(
                    Modifier.fillMaxSize().drawBehind { drawRect(colors.surface, alpha = zoom.fraction) },
                    color = Color.Transparent, contentColor = colors.onSurface,
                ) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Box(Modifier.graphicsLayer { alpha = zoom.fraction }) { TopBar(stringResource(R.string.preview), ::finish) }
                        Box(
                            zoom.element.then(
                                panel?.let { (w, h) -> Modifier.fillMaxWidth().aspectRatio(w / h.toFloat()) }
                                    ?: Modifier.fillMaxWidth().weight(1f),
                            ),
                        ) {
                            AndroidView(
                                factory = { context ->
                                    TextureView(context).also { texture = it }.apply {
                                        surfaceTextureListener = textureListener
                                        setOnTouchListener { _, event -> touched(event) }
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                            val cover by animateFloatAsState(if (settled) 0f else 1f, label = "cover")
                            zoom.image?.takeIf { cover > 0f }?.let {
                                Image(it, null, Modifier.fillMaxSize().alpha(cover), contentScale = ContentScale.FillBounds)
                            }
                        }
                    }
                    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                        SnackbarHost(snackbars)
                    }
                }
            }
        }
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
            viewSize = viewWidth to viewHeight
            val (width, height) = panel ?: (viewWidth to viewHeight)
            texture.setDefaultBufferSize(width, height)
            val out = Surface(texture)
            output = out
            PreviewDisplay.worker.execute {
                if (output !== out) {
                    out.release()
                    return@execute
                }
                val open = PreviewDisplay.open(this@PreviewActivity, out, width, height, onReleased = out::release) {
                    main.post { if (output === out) finish() }
                }
                if (open == null) {
                    lifecycleScope.launch {
                        if (output !== out) return@launch
                        if (DeviceDisplay.lease.liveOccupied) {
                            finish()
                            return@launch
                        }
                        settled = true
                        snackbars.showSnackbar(
                            getString(R.string.service_not_running), duration = SnackbarDuration.Indefinite, withDismissAction = true,
                        )
                    }
                    return@execute
                }
                if (output !== out || !open.valid()) {
                    open.close.run()
                    main.post { if (output === out) finish() }
                    return@execute
                }
                opened = Opened(out, open)
                main.post { if (output === out && open.valid()) watchApp() }
            }
        }

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            closeDisplay()
            return true
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
            settled = true
        }
    }

    /** Closes once the app has come and gone. The launcher reports its own exit sooner. */
    private fun watchApp() {
        appWatch?.cancel()
        appWatch = lifecycleScope.launch {
            snapshotFlow { Shell.seen?.top }.dropWhile { it == null }.collectLatest { top ->
                if (top != null) return@collectLatest
                delay(GONE_MS)
                finish()
            }
        }
    }

    /** Scaled from the view to the panel. */
    private fun touched(event: MotionEvent): Boolean {
        val t = opened?.takeIf { it.surface === output && it.handle.valid() }?.handle?.touch ?: return true
        val (vw, vh) = viewSize
        val sx = panel?.let { it.first / vw.toFloat() } ?: 1f
        val sy = panel?.let { it.second / vh.toFloat() } ?: 1f
        fun send(action: Int, index: Int) =
            t.touch(action, event.getPointerId(index), event.getX(index) * sx, event.getY(index) * sy)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> send(Touch.DOWN, event.actionIndex)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> send(Touch.UP, event.actionIndex)
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) send(Touch.MOVE, i)
            MotionEvent.ACTION_CANCEL -> for (i in 0 until event.pointerCount) send(Touch.UP, i)
        }
        return true
    }

    private var texture: TextureView? = null

    /** Android Auto's only stills come from what it streams. */
    private fun keepStill() {
        val id = editingProfile ?: return
        if (opened?.takeIf { it.surface === output && it.handle.valid() } == null ||
            SlipstreamMode.isOn(this) || !AndroidAuto.streaming
        ) return
        val (width, height) = panel ?: return
        val frame = texture?.takeIf { it.isAvailable }?.getBitmap(width, height) ?: return
        DisplayStills.fromPreview(applicationContext, DisplayStills.key(this, id, width to height), frame)
    }

    /** Not waited on: the relay may be blocked on a frame only this thread delivers. */
    private fun closeDisplay() {
        val closing = output ?: return
        keepStill()
        output = null
        appWatch?.cancel()
        // Queued after the open, but owns exactly this surface, not a later one.
        PreviewDisplay.worker.execute {
            opened?.takeIf { it.surface === closing }?.let {
                try { it.handle.close.run() } finally { if (opened === it) opened = null }
            }
        }
    }

    /** Ahead of the page behind starting, which opens its own preview. */
    override fun onPause() {
        super.onPause()
        if (isFinishing) closeDisplay()
    }

    override fun onDestroy() {
        closeDisplay()
        if (LauncherPreview.onExit === exit) LauncherPreview.onExit = null
        super.onDestroy()
    }
}
