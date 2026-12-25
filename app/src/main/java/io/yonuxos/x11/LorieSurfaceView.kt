package io.yonuxos.x11

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView

class LorieSurfaceView(
    context: Context,
    private val onSurfaceReady: (Surface, Int, Int, Float) -> Unit,
    private val onSurfaceDestroyed: () -> Unit,
    private val onPointerAction: (TouchTrackpadMapper.PointerAction) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback {

    val mapper = TouchTrackpadMapper()

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val refresh = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.refreshRate ?: 60f
        } else {
            60f
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                holder.surface.setFrameRate(refresh, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        }
        onSurfaceReady(holder.surface, width.coerceAtLeast(1), height.coerceAtLeast(1), refresh)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val refresh = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.refreshRate ?: 60f
        } else {
            60f
        }
        onSurfaceReady(holder.surface, width.coerceAtLeast(1), height.coerceAtLeast(1), refresh)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        onSurfaceDestroyed()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> mapper.onDown(event.x, event.y, event.pointerCount)
            MotionEvent.ACTION_POINTER_DOWN -> mapper.onPointerDown(event.pointerCount)
            MotionEvent.ACTION_MOVE -> {
                mapper.onMove(event.x, event.y, event.pointerCount)?.let(onPointerAction)
            }
            MotionEvent.ACTION_UP -> {
                mapper.onUp(event.x, event.y)?.let(onPointerAction)
            }
        }
        return true
    }
}
