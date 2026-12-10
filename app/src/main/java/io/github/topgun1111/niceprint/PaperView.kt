package io.github.topgun1111.niceprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.min

internal class PaperView(context: Context) : View(context) {
    data class Selection(val index: Int, val slot: Box, val content: Box)
    var onPageTap: (Int) -> Unit = {}
    var onPageMenu: (Int) -> Unit = {}
    var onSide: (Int) -> Unit = {}
    var onZoom: () -> Unit = {}
    var onInteractionFinished: () -> Unit = {}
    val adjustingPage get() = editing
    var onPlacement: (Int, Box) -> Unit = { _, _ -> }
    var selection: Selection? = null
    var slots = emptyList<Slot>()
    var panOnly = false
    var zoom = 1f
        private set
    private var picture: Bitmap? = null
    private var sheet = Size(595, 842)
    private var panX = 0f
    private var panY = 0f
    private val bounds = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragged: Box? = null
    private var handleX = 0
    private var handleY = 0
    private var editing = false
    private val dp = resources.displayMetrics.density

    init {
        setBackgroundColor(Color.rgb(233, 233, 233))
        contentDescription = "Printed side preview"
        isFocusable = true
    }

    fun show(bitmap: Bitmap?, size: Size = sheet, pages: List<Slot> = emptyList()) {
        picture = bitmap
        sheet = size
        slots = pages
        invalidate()
    }

    fun setZoom(factor: Float) {
        zoom = factor.coerceIn(1f, 4f)
        if (zoom == 1f) { panX = 0f; panY = 0f }
        onZoom()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = min((width - 28 * dp) / sheet.w, (height - 28 * dp) / sheet.h).coerceAtLeast(.01f) * zoom
        val paperWidth = sheet.w * scale
        val paperHeight = sheet.h * scale
        val left = (width - paperWidth) / 2 + panX
        val top = (height - paperHeight) / 2 + panY
        bounds.set(left, top, left + paperWidth, top + paperHeight)
        paint.color = Color.rgb(194, 194, 194)
        canvas.drawRect(bounds.left + 3 * dp, bounds.top + 4 * dp, bounds.right + 3 * dp, bounds.bottom + 4 * dp, paint)
        paint.color = Color.WHITE
        canvas.drawRect(bounds, paint)
        picture?.let { canvas.drawBitmap(it, null, bounds, paint) }
        if (picture == null) {
            paint.color = Color.DKGRAY
            paint.textSize = 14 * dp
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText("Add PDFs or images", bounds.centerX(), bounds.centerY(), paint)
            paint.textAlign = Paint.Align.LEFT
        }
        val active = selection
        if (active != null && !panOnly) {
            val mark = screen(dragged ?: active.content)
            paint.color = Color.rgb(34, 105, 168)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f * dp
            canvas.drawRect(mark, paint)
            paint.style = Paint.Style.FILL
            for (x in listOf(mark.left, mark.centerX(), mark.right)) {
                for (y in listOf(mark.top, mark.centerY(), mark.bottom)) {
                    if (x == mark.centerX() && y == mark.centerY()) continue
                    canvas.drawRect(x - 3 * dp, y - 3 * dp, x + 3 * dp, y + 3 * dp, paint)
                }
            }
        }
    }

    private fun screen(box: Box): RectF {
        val scale = bounds.width() / sheet.w
        return RectF(bounds.left + box.x * scale, bounds.top + box.y * scale,
            bounds.left + (box.x + box.w) * scale, bounds.top + (box.y + box.h) * scale)
    }

    private fun pageAt(x: Float, y: Float) = slots.firstOrNull { it.index >= 0 && screen(it.box).contains(x, y) }?.index

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            editing = false
            dragged = null
            setZoom(zoom * detector.scaleFactor)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            performClick()
            if (!panOnly) pageAt(e.x, e.y)?.let(onPageTap)
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (!panOnly) pageAt(e.x, e.y)?.let(onPageMenu)
        }
        override fun onFling(first: MotionEvent?, last: MotionEvent, vx: Float, vy: Float): Boolean {
            if (first == null || zoom > 1f || dragged != null) return false
            val dx = last.x - first.x
            val dy = last.y - first.y
            if (maxOf(abs(dx), abs(dy)) < 36 * dp) return false
            onSide(if ((if (abs(dx) > abs(dy)) dx else dy) < 0) 1 else -1)
            return true
        }
    })

    override fun performClick() = super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.buttonState and MotionEvent.BUTTON_SECONDARY != 0) {
            pageAt(event.x, event.y)?.let(onPageMenu)
            return true
        }
        pinch.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startDrag(event)
            MotionEvent.ACTION_MOVE -> if (!pinch.isInProgress && event.pointerCount == 1) move(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val box = dragged
                val active = selection
                if (box != null && active != null && event.actionMasked == MotionEvent.ACTION_UP) {
                    val area = active.slot
                    onPlacement(active.index, Box((box.x - area.x) / area.w, (box.y - area.y) / area.h,
                        box.w / area.w, box.h / area.h))
                }
                if (box != null) {
                    dragged = null
                    editing = false
                    val cancellation = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    gestures.onTouchEvent(cancellation)
                    cancellation.recycle()
                    invalidate()
                    onInteractionFinished()
                    return true
                }
                editing = false
                onInteractionFinished()
            }
        }
        gestures.onTouchEvent(event)
        return true
    }

    private fun startDrag(event: MotionEvent) {
        startX = event.x
        startY = event.y
        lastX = startX
        lastY = startY
        val mark = selection?.let { screen(it.content) } ?: return
        if (panOnly) return
        val edge = 14 * dp
        editing = startX in mark.left - edge..mark.right + edge && startY in mark.top - edge..mark.bottom + edge
        handleX = when {
            abs(startX - mark.left) < edge -> -1
            abs(startX - mark.right) < edge -> 1
            else -> 0
        }
        handleY = when {
            abs(startY - mark.top) < edge -> -1
            abs(startY - mark.bottom) < edge -> 1
            else -> 0
        }
    }

    private fun move(event: MotionEvent) {
        val dx = event.x - startX
        val dy = event.y - startY
        if (maxOf(abs(dx), abs(dy)) < 5 * dp && dragged == null) return
        val active = selection
        if (active != null && editing) {
            val scale = bounds.width() / sheet.w
            val source = active.content
            val area = active.slot
            val x = dx / scale
            val y = dy / scale
            val left = source.x
            val top = source.y
            val right = source.x + source.w
            val bottom = source.y + source.h
            val minWidth = min(8f, source.w)
            val minHeight = min(8f, source.h)
            dragged = if (handleX == 0 && handleY == 0) {
                source.copy(x = (left + x).coerceIn(area.x, maxOf(area.x, area.x + area.w - source.w)),
                    y = (top + y).coerceIn(area.y, maxOf(area.y, area.y + area.h - source.h)))
            } else {
                val l = if (handleX == -1) (left + x).coerceIn(area.x, maxOf(area.x, right - minWidth)) else left
                val r = if (handleX == 1) (right + x).coerceIn(l + minWidth, maxOf(l + minWidth, area.x + area.w)) else right
                val t = if (handleY == -1) (top + y).coerceIn(area.y, maxOf(area.y, bottom - minHeight)) else top
                val b = if (handleY == 1) (bottom + y).coerceIn(t + minHeight, maxOf(t + minHeight, area.y + area.h)) else bottom
                Box(l, t, r - l, b - t)
            }
            invalidate()
        } else if (zoom > 1f) {
            panX = (panX + event.x - lastX).coerceIn(-bounds.width() / 2, bounds.width() / 2)
            panY = (panY + event.y - lastY).coerceIn(-bounds.height() / 2, bounds.height() / 2)
            invalidate()
        }
        lastX = event.x
        lastY = event.y
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        val amount = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        if (amount == 0f) return super.onGenericMotionEvent(event)
        if (event.metaState and android.view.KeyEvent.META_CTRL_ON != 0) setZoom(zoom * if (amount > 0) 1.2f else .83f)
        else onSide(if (amount < 0) 1 else -1)
        return true
    }
}
