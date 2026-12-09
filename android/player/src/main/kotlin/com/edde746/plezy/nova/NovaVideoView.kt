package com.edde746.plezy.nova

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.view.Choreographer
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import com.edde746.plezy.playback.VideoFit
import com.edde746.plezy.playback.VideoLayout
import kotlin.math.roundToInt

/**
 * The video host for [NovaPlayerEngine]: the video SurfaceView (the hardware video plane, so HDR passes through), sized
 * to the picture, and above it a full-size transparent TextureView Nova's native subtitle engine draws on. A 2×2 px
 * view redrawn every frame works around the SEI box's video-plane slowdown ([NovaSettings.KEY_PULSE]).
 */
class NovaVideoView(context: Context) : FrameLayout(context) {
    private val videoView = SurfaceView(context)
    private val subtitleView = TextureView(context)
    private val pulseView = View(context)
    private var engine: NovaPlayerEngine? = null

    private var videoWidth = 0
    private var videoHeight = 0
    private var sampleAspect = 1.0
    private var videoRect = Rect()

    var layoutMode: VideoLayout = VideoLayout.DEFAULT
        set(value) { field = value; requestLayout() }

    /** How far up the subtitles sit, as a fraction of the view's height. */
    var subtitleLift: Double = 0.0
        set(value) {
            field = value
            applySubtitlePlacement()
        }

    /** Plezy's subtitle position (`sub-pos`): 100 the subtitles' own place, 0 the top, up to 150 lower. */
    var subtitlePosition: Int = 100
        set(value) {
            field = value
            applySubtitlePlacement()
        }

    /** "Same size and place for every film" (`SubtitleStyle.fixedOnScreen`): see [applySubtitlePlacement]. */
    var subtitleFixedOnScreen: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applySubtitlePlacement()
        }

    /**
     * Text subtitles move by a margin in pixels, image subtitles by a share of the free room; both clear the
     * controls ([subtitleLift]).
     *
     * With [subtitleFixedOnScreen] (on a landscape screen) every kind sits at one place measured from the screen's bottom
     * edge, not the picture's, so a wide film's black band doesn't move them: 100 % is mpv's default bottom margin above
     * the edge, each point under 100 lifts by 1 % of the screen's height, and above 100 they go lower, down to the edge.
     * Text (plain and styled, which Nova draws in the user's style) takes the distance as its margin from the canvas's
     * bottom; picture subtitles (PGS/VobSub) go to the canvas's bottom and the same distance is kept clear under them.
     */
    private fun applySubtitlePlacement() {
        val e = engine?.subtitleEngine ?: return
        if (subtitleFixedOnScreen && width > 0 && height > 0 && width >= height) {
            val own = height * (FIXED_BOTTOM_MARGIN + (100 - subtitlePosition) / 100f)
            val fromBottom = maxOf(own, (height * subtitleLift).toFloat(), 0f)
            val band = if (videoRect.isEmpty) 0 else height - videoRect.bottom
            // The engine measures text's margin from the canvas's bottom (the screen's edge), black band included, as
            // it does for picture subtitles: taking the band off put a wide film's lines below the screen (unseen at
            // 100 %, at the edge at 90 %).
            e.setVerticalOffset(fromBottom)
            e.setGfxPosition(-100)
            e.setBottomInset(fromBottom.roundToInt())
            Log.d("NovaVideoView", "Subtitle placement (fixed): position $subtitlePosition, ${fromBottom.roundToInt()} px above the screen's edge, band $band px")
            return
        }
        val inset = (height * subtitleLift).roundToInt()
        val box = if (videoRect.isEmpty) height else videoRect.height()
        val move = (100 - subtitlePosition) / 100f * box
        // Negative moves text below its own place (Plezy's 101-150 %).
        e.setVerticalOffset(move + inset)
        Log.d("NovaVideoView", "Subtitle placement: position $subtitlePosition, offset ${(move + inset).roundToInt()} px, inset $inset px, box $box px")
        e.setGfxPosition(if (subtitlePosition <= 100) 100 - subtitlePosition else -(subtitlePosition - 100) * 2)
        e.setBottomInset(inset)
    }

    var onPictureChanged: ((width: Int, height: Int) -> Unit)? = null

    private var pulseOn = false
    private val pulse = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isAttachedToWindow) return
            if (PULSE_ENABLED && NovaSettings.bool(NovaSettings.KEY_PULSE)) {
                pulseOn = !pulseOn
                pulseView.setBackgroundColor(if (pulseOn) 0x02000000 else 0x01000000)
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(videoView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        subtitleView.isOpaque = false
        addView(subtitleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(pulseView, LayoutParams(2, 2, Gravity.TOP or Gravity.START))
        videoView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                engine?.attachSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                engine?.detachSurface()
            }
        })
    }

    fun setEngine(engine: NovaPlayerEngine) {
        this.engine = engine
        engine.host = this
        engine.subtitleEngine?.let { subtitleView.surfaceTextureListener = it }
        if (videoView.holder.surface?.isValid == true) engine.attachSurface(videoView.holder.surface)
        applySettings()
    }

    internal fun applySettings() {
        pulseView.visibility = if (NovaSettings.bool(NovaSettings.KEY_PULSE)) VISIBLE else GONE
    }

    /** From the engine thread. */
    internal fun onVideoSize(width: Int, height: Int, aspect: Double) {
        post {
            if (width == videoWidth && height == videoHeight && aspect == sampleAspect) return@post
            videoWidth = width
            videoHeight = height
            sampleAspect = if (aspect > 0) aspect else 1.0
            requestLayout()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Choreographer.getInstance().removeFrameCallback(pulse)
        Choreographer.getInstance().postFrameCallback(pulse)
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(pulse)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = measuredWidth
        val h = measuredHeight
        if (videoWidth <= 0 || videoHeight <= 0 || w <= 0 || h <= 0) {
            videoRect.set(0, 0, w, h)
        } else {
            val picture = videoWidth * sampleAspect / videoHeight
            val view = w.toDouble() / h
            val fill = layoutMode.fit == VideoFit.COVER
            var pw: Double
            var ph: Double
            if ((picture > view) != fill) { pw = w.toDouble(); ph = w / picture } else { ph = h.toDouble(); pw = h * picture }
            pw *= layoutMode.zoom
            ph *= layoutMode.zoom
            val left = ((w - pw) / 2).roundToInt()
            val top = ((h - ph) / 2).roundToInt()
            videoRect.set(left, top, left + pw.roundToInt(), top + ph.roundToInt())
        }
        videoView.measure(
            MeasureSpec.makeMeasureSpec(videoRect.width(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(videoRect.height(), MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        videoView.layout(videoRect.left, videoRect.top, videoRect.right, videoRect.bottom)
        engine?.subtitleEngine?.setVideoBox(videoRect.left, videoRect.top, videoRect.width(), videoRect.height())
        applySubtitlePlacement()
        if (videoWidth > 0 && videoHeight > 0) onPictureChanged?.invoke((videoWidth * sampleAspect).roundToInt(), videoHeight)
    }

    fun pictureBoundsInWindow(): Rect? {
        if (videoRect.isEmpty) return null
        val loc = IntArray(2)
        getLocationInWindow(loc)
        return Rect(videoRect).apply { offset(loc[0], loc[1]) }
    }

    companion object {
        /** The frame pulse is off for now: the standalone Nova app played an hour on this box's video plane without it. */
        const val PULSE_ENABLED = false

        /** mpv's default `sub-margin-y` (22 of 720): where fixed subtitles sit at 100 %, as a share of the screen's height. */
        private const val FIXED_BOTTOM_MARGIN = 22f / 720f
    }
}
