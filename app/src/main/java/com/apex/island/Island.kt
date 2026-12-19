package com.apex.island

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.DragEvent
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.widget.FrameLayout
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The overlay island. One black pill whose size / radius / alpha are driven by a multi-property spring
 * (same maths as the preview), morphing between four contents:
 * notification (compact / expanded), volume, clipboard drawer.
 */
class Island(private val ctx: Context) {
    enum class Mode { HIDDEN, COMPACT, EXPANDED, VOLUME, CLIPBOARD }

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val h = Handler(Looper.getMainLooper())
    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Number) = v.toFloat() * density
    private val screenW get() = ctx.resources.displayMetrics.widthPixels
    private val screenDp get() = screenW / density
    private val winW get() = min(screenW, dp(372).toInt())

    // ---- views ----
    private val pill = Pill(ctx)
    private val content = FrameLayout(ctx).apply { clipChildren = false }
    private val vCompact = NotifCompactView(ctx)
    private val vExp = NotifExpandedView(ctx)
    private val vVol = VolumeBar(ctx)
    private val vClip = ClipPanel(ctx)
    private val root = FrameLayout(ctx).apply { clipChildren = false }
    private val trigger = View(ctx)
    private lateinit var rp: LP
    private lateinit var tp: LP
    private var attached = false

    // ---- state ----
    var mode = Mode.HIDDEN
        private set
    private val hist = ArrayList<Item>()
    private var idx = 0
    private var curItem: Item? = null
    private var dragging = false          // a clip card is being dragged out
    private var dropKind = "Text"

    /** Called while the user scrubs the volume pill (percent 0..100). */
    var onVolumeScrub: ((Int) -> Unit)? = null

    // ---- spring state (dp units): w h r a ----
    private val cur = floatArrayOf(24f, 24f, 12f, 0f)
    private val vel = FloatArray(4)
    private val tgt = floatArrayOf(24f, 24f, 12f, 0f)
    private var looping = false
    private var lastNs = 0L
    private val frame = Choreographer.FrameCallback { now -> stepFrame(now) }

    private val hideRun = Runnable { go(Mode.HIDDEN, null) }
    private val secsMs get() = S.secs * 1000L
    private val clipMs get() = (S.secs + 4) * 1000L

    // =====================================================================================
    // window setup
    // =====================================================================================
    private fun overlay(w: Int, hgt: Int, touchable: Boolean): LP {
        var f = LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCH_MODAL or LP.FLAG_LAYOUT_IN_SCREEN or
            LP.FLAG_LAYOUT_NO_LIMITS or LP.FLAG_HARDWARE_ACCELERATED
        if (!touchable) f = f or LP.FLAG_NOT_TOUCHABLE
        return LP(w, hgt, LP.TYPE_APPLICATION_OVERLAY, f, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            if (Build.VERSION.SDK_INT >= 30) layoutInDisplayCutoutMode = LP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = LP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    fun attach() {
        rp = overlay(winW, dp(40).toInt(), false)
        tp = overlay(dp(78).toInt(), dp(48).toInt(), true)

        listOf<View>(vCompact, vExp, vVol, vClip).forEach {
            it.visibility = View.GONE
            content.addView(it, FrameLayout.LayoutParams(-1, -1))
        }
        pill.addView(content, FrameLayout.LayoutParams(-1, -1))
        pill.visibility = View.INVISIBLE
        root.addView(pill, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        pill.touchCb = { ev ->
            if (mode == Mode.CLIPBOARD && !dragging) {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) h.removeCallbacks(hideRun)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) scheduleHide(clipMs)
            }
        }
        pill.isClickable = true
        pill.setOnTouchListener { _, ev -> onPillTouch(ev) }

        vVol.onScrub = { pct, fin ->
            h.removeCallbacks(hideRun)
            onVolumeScrub?.invoke(pct)
            if (fin) scheduleHide(2200)
        }
        vClip.listener = object : ClipPanel.Listener {
            override fun onPaste(c: Clip) = pasteClip(c)
            override fun onClear() { ClipStore.clear(ctx); vClip.render() }
            override fun onSettings() {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                go(Mode.HIDDEN, null)
            }
            override fun onDragOut(card: View, c: Clip) = startDragOut(card, c)
            override fun onActivity() { if (mode == Mode.CLIPBOARD) scheduleHide(clipMs) }
        }

        trigger.isClickable = true
        trigger.contentDescription = "Island"
        trigger.setOnClickListener { onTriggerTap() }
        trigger.setOnLongClickListener { toggleClipboard(); true }
        trigger.setOnDragListener { _, e -> onTriggerDrag(e) }

        wm.addView(root, rp)
        wm.addView(trigger, tp)
        attached = true
        layout()
        paint()
    }

    fun detach() {
        h.removeCallbacksAndMessages(null)
        Choreographer.getInstance().removeFrameCallback(frame)
        looping = false
        if (attached) { runCatching { wm.removeView(root) }; runCatching { wm.removeView(trigger) } }
        attached = false
    }

    /** Re-apply position / shape settings (sliders). */
    fun layout() {
        if (!attached) return
        rp.x = dp(S.x).toInt(); tp.x = rp.x
        rp.width = winW
        (pill.layoutParams as FrameLayout.LayoutParams).topMargin = dp(S.y).toInt()
        tp.y = max(0, (dp(S.y) - dp(8)).toInt())
        val t = target(mode)
        for (i in 0..3) tgt[i] = t[i]
        val w = min(300f, screenDp - 16f)
        val cardR = (S.cr - 10).coerceIn(5, 18).toFloat()
        vClip.configure(dp(w).toInt(), dp(cardR))
        vVol.trackRadiusPx = dp(max(2f, min(S.cr.toFloat(), 18f) - 4f))
        resizeWindow()
        runCatching { wm.updateViewLayout(trigger, tp) }
        pill.requestLayout()
        startLoop()
    }

    // =====================================================================================
    // spring engine
    // =====================================================================================
    private fun target(m: Mode): FloatArray {
        val avail = screenDp - 16f
        var w = 24f; var hh = 24f; var a = 0f
        when (m) {
            Mode.COMPACT -> { w = min(S.cw.toFloat(), avail); hh = S.ch.toFloat(); a = 1f }
            Mode.EXPANDED -> { w = min(298f, avail); hh = 78f; a = 1f }
            Mode.VOLUME -> { w = min(186f, avail); hh = 36f; a = 1f }
            Mode.CLIPBOARD -> { w = min(300f, avail); hh = 196f; a = 1f }
            Mode.HIDDEN -> {}
        }
        val r = if (m == Mode.HIDDEN) 12f else min(S.cr.toFloat(), hh / 2f)
        return floatArrayOf(w, hh, r, a)
    }

    private fun startLoop() {
        if (looping || !attached) return
        looping = true; lastNs = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun stepFrame(now: Long) {
        var dt = if (lastNs == 0L) 0.016f else (now - lastNs) / 1e9f
        lastNs = now
        dt = dt.coerceIn(0.001f, 0.032f)
        val k = S.stiffness
        val c = 2f * S.damping * sqrt(k)
        val sub = max(1, ceil(dt / 0.004f).toInt())
        val hh = dt / sub
        var active = false
        for (i in 0..3) {
            val alpha = i == 3
            val kk = if (alpha) max(k, 420f) else k
            val cc = if (alpha) 2f * 0.95f * sqrt(kk) else c
            var x = cur[i]; var v = vel[i]; val g = tgt[i]
            repeat(sub) { v += (-kk * (x - g) - cc * v) * hh; x += v * hh }
            cur[i] = x; vel[i] = v
            val tol = if (alpha) 0.003f else 0.08f
            val vTol = if (alpha) 0.01f else 0.2f
            if (abs(x - g) > tol || abs(v) > vTol) active = true else { cur[i] = g; vel[i] = 0f }
        }
        paint()
        if (active) Choreographer.getInstance().postFrameCallback(frame) else { looping = false; onSettled() }
    }

    private fun paint() {
        val lp = pill.layoutParams as FrameLayout.LayoutParams
        val w = max(1, (cur[0] * density).toInt())
        val hgt = max(1, (cur[1] * density).toInt())
        if (lp.width != w || lp.height != hgt) { lp.width = w; lp.height = hgt; pill.layoutParams = lp }
        pill.setRadiusPx(max(0f, min(cur[2], cur[1] / 2f)) * density)
        pill.alpha = cur[3].coerceIn(0f, 1f)
        pill.visibility = if (cur[3] > 0.002f) View.VISIBLE else View.INVISIBLE
    }

    private fun onSettled() {
        resizeWindow()
    }

    /** Window is only as big (and only touchable) as the island needs, so it never blocks apps underneath. */
    private fun resizeWindow() {
        if (!attached) return
        val hidden = mode == Mode.HIDDEN && !looping
        val needDp = if (hidden) 0f else max(cur[1], tgt[1]) + (if (looping) 28f else 12f)
        val newH = if (hidden) dp(40).toInt() else (dp(S.y) + dp(needDp)).toInt()
        val touch = mode != Mode.HIDDEN
        val isTouchable = (rp.flags and LP.FLAG_NOT_TOUCHABLE) == 0
        if (rp.height != newH || isTouchable != touch || rp.width != winW) {
            rp.height = newH; rp.width = winW
            rp.flags = if (touch) rp.flags and LP.FLAG_NOT_TOUCHABLE.inv() else rp.flags or LP.FLAG_NOT_TOUCHABLE
            runCatching { wm.updateViewLayout(root, rp) }
        }
    }

    private fun showView(m: Mode) {
        vCompact.visibility = if (m == Mode.COMPACT) View.VISIBLE else View.GONE
        vExp.visibility = if (m == Mode.EXPANDED) View.VISIBLE else View.GONE
        vVol.visibility = if (m == Mode.VOLUME) View.VISIBLE else View.GONE
        vClip.visibility = if (m == Mode.CLIPBOARD) View.VISIBLE else View.GONE
    }

    private fun scheduleHide(ms: Long) {
        h.removeCallbacks(hideRun)
        if (mode != Mode.HIDDEN) h.postDelayed(hideRun, ms)
    }

    private fun go(next: Mode, hideAfterMs: Long?, replay: Boolean = false, pulse: Boolean = false) {
        h.removeCallbacks(hideRun)
        val prev = mode
        mode = next
        content.animate().cancel(); content.translationX = 0f; content.alpha = 1f
        showView(next)
        val t = target(next)
        for (i in 0..3) tgt[i] = t[i]
        if (pulse && prev == next && (next == Mode.COMPACT || next == Mode.EXPANDED)) {
            cur[0] = max(24f, cur[0] - 14f); cur[1] = max(24f, cur[1] - 6f)
        }
        if (next == Mode.EXPANDED && (prev != Mode.EXPANDED || replay)) vExp.playSequence()
        else if (next == Mode.COMPACT && (prev != Mode.COMPACT || replay)) vCompact.playSequence()
        resizeWindow()
        startLoop()
        if (next != Mode.HIDDEN && hideAfterMs != null) h.postDelayed(hideRun, hideAfterMs)
    }

    // =====================================================================================
    // notifications
    // =====================================================================================
    private fun bindNotif(item: Item) {
        curItem = item
        val counter = if (hist.size > 1 && hist.getOrNull(idx) === item) "${idx + 1}/${hist.size}" else ""
        vCompact.bind(item)
        vExp.bind(item, counter)
    }

    /** Show a notification. [record] = false for transient island messages that shouldn't enter history. */
    fun notify(item: Item, expand: Boolean = true, record: Boolean = true) {
        if (record) {
            hist.add(0, item)
            while (hist.size > 8) hist.removeAt(hist.size - 1)
            idx = 0
        }
        bindNotif(item)
        go(if (expand) Mode.EXPANDED else Mode.COMPACT, secsMs, replay = true, pulse = true)
    }

    private fun cycle(dir: Int) {
        scheduleHide(secsMs)
        if (hist.size < 2) return
        content.animate().cancel()
        content.animate().translationX(-dir * dp(46)).alpha(0f).setDuration(90).withEndAction {
            idx = (idx + dir + hist.size) % hist.size
            bindNotif(hist[idx]); vExp.playSequence()
            content.translationX = dir * dp(46)
            content.animate().translationX(0f).alpha(1f).setDuration(160).start()
        }.start()
    }

    private var sx = 0f
    private var sy = 0f
    private fun onPillTouch(ev: MotionEvent): Boolean {
        if (mode != Mode.COMPACT && mode != Mode.EXPANDED) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { sx = ev.rawX; sy = ev.rawY; h.removeCallbacks(hideRun) }
            MotionEvent.ACTION_UP -> {
                val dx = ev.rawX - sx; val dy = ev.rawY - sy
                when {
                    mode == Mode.EXPANDED && abs(dx) > dp(36) && abs(dx) > abs(dy) -> cycle(if (dx < 0) 1 else -1)
                    dy < -dp(28) -> go(Mode.HIDDEN, null)
                    abs(dx) < dp(10) && abs(dy) < dp(10) -> {
                        if (mode == Mode.COMPACT) go(Mode.EXPANDED, secsMs, replay = true)
                        else { activateCurrent(); go(Mode.HIDDEN, null) }
                    }
                    else -> scheduleHide(secsMs)
                }
            }
            MotionEvent.ACTION_CANCEL -> scheduleHide(secsMs)
        }
        return true
    }

    private fun activateCurrent() {
        val it = curItem ?: return
        if (it.onTap != null) it.onTap.invoke() else runCatching { it.open?.send() }
    }

    // =====================================================================================
    // punch-hole trigger
    // =====================================================================================
    private fun onTriggerTap() {
        when {
            mode == Mode.CLIPBOARD || mode == Mode.VOLUME -> go(Mode.HIDDEN, null)
            hist.isNotEmpty() -> { bindNotif(hist[idx]); go(Mode.EXPANDED, secsMs, replay = true) }
            else -> openClipboard()
        }
    }

    private fun toggleClipboard() {
        if (mode == Mode.CLIPBOARD) go(Mode.HIDDEN, null) else openClipboard()
        trigger.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    // =====================================================================================
    // volume
    // =====================================================================================
    fun showVolume(pct: Int) {
        if (vVol.isScrubbing) return
        vVol.setLevel(pct)
        if (mode != Mode.VOLUME) go(Mode.VOLUME, 2400) else scheduleHide(2400)
    }

    // =====================================================================================
    // clipboard
    // =====================================================================================
    fun openClipboard() {
        vClip.render()
        go(Mode.CLIPBOARD, clipMs)
    }

    /** A new clip was saved (copied, or dropped into the island). */
    fun onClipAdded(c: Clip, toast: String? = null) {
        vClip.render(newClipId = c.id, select = c.id)
        if (mode != Mode.CLIPBOARD) go(Mode.CLIPBOARD, clipMs) else scheduleHide(clipMs)
        if (toast != null) toast(toast)
    }

    private fun toast(msg: String) { h.post { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() } }

    private fun setPrimary(c: Clip) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        IslandService.ignoreClipUntil = SystemClock.uptimeMillis() + 1500
        val cd = if (c.type == "photo") ClipData.newUri(ctx.contentResolver, "photo", ClipStore.uri(ctx, c))
        else ClipData.newPlainText("clip", c.content)
        cm.setPrimaryClip(cd)
    }

    /** "Tap to Paste": put the item on the clipboard and (if allowed) paste it into the focused field. */
    fun pasteClip(c: Clip) {
        runCatching { setPrimary(c) }.onFailure { toast("Couldn't access the clipboard"); return }
        scheduleHide(clipMs)
        val svc = PasteService.inst
        if (svc != null && S.bool("autopaste", true)) {
            h.postDelayed({
                if (svc.paste()) toast("Pasted")
                else if (c.type == "photo") offerShare(c) else toast("Copied — no text field in focus")
            }, 150)
        } else if (c.type == "photo") offerShare(c)
        else toast("Copied — paste it where you want")
    }

    private fun shareClip(c: Clip) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, ClipStore.uri(ctx, c))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(send, "Send photo").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Fallback card (preview: "App ignored Drag & Drop → Sharing via Intent"). */
    private fun offerShare(c: Clip) {
        val item = Item("Island", "Drop not supported", "Tap to share the photo with another app", onTap = { shareClip(c) })
        notify(item, expand = true, record = false)
    }

    private fun offerPaste(c: Clip) {
        val item = Item("Island", "Drop not supported", "Tap to paste into the focused field", onTap = { pasteClip(c) })
        notify(item, expand = true, record = false)
    }

    // ---- drag OUT of the island (long-press a card) ----
    private fun startDragOut(card: View, c: Clip) {
        val cd = if (c.type == "photo") ClipData.newUri(ctx.contentResolver, "photo", ClipStore.uri(ctx, c))
        else ClipData.newPlainText("clip", c.content)
        var flags = View.DRAG_FLAG_GLOBAL
        if (c.type == "photo") flags = flags or View.DRAG_FLAG_GLOBAL_URI_READ
        card.setOnDragListener { _, e ->
            if (e.action == DragEvent.ACTION_DRAG_ENDED) onDragOutEnded(c, e.result)
            true
        }
        h.removeCallbacks(hideRun)
        dragging = true
        card.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (!card.startDragAndDrop(cd, View.DragShadowBuilder(card), c, flags)) { dragging = false; scheduleHide(clipMs) }
    }

    private fun onDragOutEnded(c: Clip, accepted: Boolean) {
        dragging = false
        if (accepted) { scheduleHide(clipMs); return }
        if (c.type == "photo") offerShare(c) else offerPaste(c)
    }

    // ---- drag INTO the island (from chat apps etc.) ----
    private fun restoreTrigger() {
        tp.width = dp(78).toInt(); tp.height = dp(48).toInt(); tp.y = max(0, (dp(S.y) - dp(8)).toInt())
        runCatching { wm.updateViewLayout(trigger, tp) }
    }

    private fun onTriggerDrag(e: DragEvent): Boolean {
        when (e.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                if (e.localState != null) return false                      // our own card drag
                val d = e.clipDescription ?: return false
                val img = d.hasMimeType("image/*")
                if (!img && !d.hasMimeType("text/*")) return false
                dropKind = if (img) "Photo" else "Text"
                // grow the (invisible) trigger into a drop zone over the top of the screen
                tp.width = winW; tp.height = dp(S.y + 212).toInt(); tp.y = 0
                runCatching { wm.updateViewLayout(trigger, tp) }
                return true
            }
            DragEvent.ACTION_DRAG_ENTERED -> {
                vClip.render()
                if (mode != Mode.CLIPBOARD) go(Mode.CLIPBOARD, null)
                vClip.showDrop(true, "Drop to save $dropKind to Clipboard")
            }
            DragEvent.ACTION_DRAG_EXITED -> vClip.showDrop(false)
            DragEvent.ACTION_DROP -> { vClip.showDrop(false); return handleDrop(e) }
            DragEvent.ACTION_DRAG_ENDED -> {
                restoreTrigger(); vClip.showDrop(false)
                if (mode == Mode.CLIPBOARD && !dragging) scheduleHide(clipMs)
            }
        }
        return true
    }

    private fun handleDrop(e: DragEvent): Boolean {
        val cd = e.clipData ?: return false
        // Best effort: ask the system for read access to a dropped content:// URI (hidden API, may be unavailable).
        runCatching {
            val cls = Class.forName("android.view.DragAndDropPermissions")
            val p = cls.getMethod("obtain", DragEvent::class.java).invoke(null, e)
            cls.getMethod("takeTransient").invoke(p)
        }
        val saved = try { ClipStore.importClip(ctx, cd) } catch (_: Exception) { null }
        if (saved == null) {
            notify(Item("Island", "Couldn't save item", "That app didn't share the file. Try copying it instead."), record = false)
            return true
        }
        val kind = when (saved.type) { "photo" -> "Photo"; "link" -> "Link"; else -> "Text" }
        onClipAdded(saved, "Saved $kind to Clipboard Island")
        return true
    }

    // =====================================================================================
    // settings preview (sliders)
    // =====================================================================================
    fun previewSetting(key: String, sample: Item) {
        layout()
        if (key == "secs") return
        val shape = key == "cw" || key == "ch"
        if (mode == Mode.HIDDEN || (shape && mode != Mode.COMPACT)) {
            bindNotif(hist.getOrNull(idx) ?: sample)
            go(if (shape) Mode.COMPACT else Mode.EXPANDED, secsMs)
        } else if (mode != Mode.CLIPBOARD) scheduleHide(secsMs)
    }
}
