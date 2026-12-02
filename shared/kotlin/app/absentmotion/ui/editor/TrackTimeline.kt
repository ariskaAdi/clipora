package app.absentmotion.ui.editor

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.absentmotion.R
import app.absentmotion.ai.withClip
import app.absentmotion.editor.EditorPanel
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.clearSelection
import app.absentmotion.model.Layer
import app.absentmotion.model.Scene
import app.absentmotion.model.shownName
import app.absentmotion.ui.adaptive.deskLayout
import app.absentmotion.ui.home.HomeIcons
import app.absentmotion.ui.theme.Am
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object TrackLanes {
    data class Placed(val layer: Layer, val lane: Int, val audio: Boolean)

    fun overlaps(a: Layer, b: Layer): Boolean = a.startTime <= b.endTime && b.startTime <= a.endTime

    fun audio(layer: Layer): Boolean = layer.kind == "audio"

    fun pack(layers: List<Layer>): List<Placed> {
        val visual = ArrayList<Placed>()
        val sound = ArrayList<Placed>()
        for (layer in layers) {
            if (audio(layer)) {
                var lane = 0
                while (sound.any { it.lane == lane && overlaps(it.layer, layer) }) lane++
                sound += Placed(layer, lane, true)
            } else {
                visual += Placed(layer, visual.filter { overlaps(it.layer, layer) }.maxOfOrNull { it.lane + 1 } ?: 0, false)
            }
        }
        return visual + sound
    }

    fun mainIds(layers: List<Layer>): List<Long> = pack(layers).filter { !it.audio && it.lane == 0 }.sortedBy { it.layer.startTime }.map { it.layer.id }

    fun dropIndex(layers: List<Layer>, id: Long, lane: Int): Int? {
        val moving = layers.firstOrNull { it.id == id } ?: return null
        val others = layers.filter { it.id != id }
        val touching = pack(others).filter { !it.audio && overlaps(it.layer, moving) }
        if (touching.isEmpty()) return null
        val below = touching.filter { it.lane < lane }
        return if (below.isNotEmpty()) below.maxOf { b -> others.indexOfFirst { it.id == b.layer.id } } + 1
        else touching.minOf { t -> others.indexOfFirst { it.id == t.layer.id } }
    }

    fun sequence(scene: Scene, order: List<Long>, fromFrame: Int): Scene {
        var cursor = fromFrame
        var next = scene
        for (id in order) {
            val layer = next.layer(id) ?: continue
            next = TimelineMath.movedClips(next, layer, emptyList(), cursor)
            val placed = next.layer(id) ?: continue
            cursor = next.lastShownFrame(placed.endTime) + 1
        }
        return next
    }
}

private val TrackRuler = 30.dp
private val MainLane = 46.dp
private val OverlayLane = 36.dp
private val AudioLane = 30.dp
private val LaneGap = 5.dp
private val ClipRadius = 6.dp
private val GripOut = 18.dp
private val GripIn = 10.dp
private val GripWidth = 9.dp
private val EdgeZone = 44.dp
private const val TRACK_MOVE = "track-move"
private const val TRACK_TRIM_START = "track-trim-start"
private const val TRACK_TRIM_END = "track-trim-end"
private const val MIN_ZOOM = 10f
private const val MAX_ZOOM = 1000f

private class TrackLane(val audio: Boolean, val lane: Int, val top: Float, val height: Float) {
    val bottom: Float get() = top + height
}

private class TrackClip(val layer: Layer, val lane: TrackLane, val left: Float, val right: Float)

private class TrackLayout(val lanes: List<TrackLane>, val clips: List<TrackClip>, val content: Float)

private sealed interface TrackHit {
    data object Empty : TrackHit
    data class Body(val id: Long) : TrackHit
    data class Grip(val id: Long, val start: Boolean) : TrackHit
}

private enum class TrackDrag { None, Scrub, Scroll, Trim, Lift, Pinch, Spent }

private class TrackView(val state: EditorState, density: Density, private val scope: CoroutineScope) {
    private val scale = density.density
    private val decay = splineBasedDecay<Float>(density)
    fun px(value: androidx.compose.ui.unit.Dp) = value.value * scale

    var size by mutableStateOf(IntSize.Zero)
    var covered = false
    private var scrollPx by mutableFloatStateOf(0f)
    private var scrubMs by mutableStateOf<Float?>(null)
    var onTick: () -> Unit = {}
    private var motion: Job? = null

    var liftId by mutableStateOf<Long?>(null)
        private set
    var liftX by mutableFloatStateOf(0f)
        private set
    var liftY by mutableFloatStateOf(0f)
        private set
    var liftGrabY = 0f
        private set
    var targetLane by mutableStateOf<Int?>(null)
        private set
    private var liftBase: Scene? = null
    private var liftLayer: Layer? = null
    private var liftGrabTime = 0f
    private var liftArmed = false
    private var liftLoop: Job? = null

    var trimId by mutableStateOf<Long?>(null)
        private set
    private var trimStart = true
    private var trimBase: Layer? = null
    private var trimScene: Scene? = null
    private var trimOffset = 0f
    private var trimFollowers: List<Layer> = emptyList()
    private var trimRipple = false
    private var fingerX = 0f

    var snapAt by mutableStateOf<Int?>(null)
        private set
    private var snapTargets = emptySet<Int>()

    val rulerH get() = px(TrackRuler)
    val fps: Int get() = state.scene.fps.coerceAtLeast(1)
    val pxPerMs: Float get() = state.timelineZoom * scale / 1000f
    private val nowMs: Float get() = scrubMs?.takeIf { TimelineMath.nearestFrame(it, fps) == state.playheadFrame } ?: TimelineMath.frameTimeMs(state.playheadFrame, fps)
    val originX: Float get() = size.width / 2f
    fun x(ms: Float) = originX + (ms - nowMs) * pxPerMs
    fun time(x: Float) = nowMs + (x - originX) / pxPerMs
    val bottom: Float get() = size.height - if (covered) px(PanelHeight) else 0f
    private val endMs: Float get() = TimelineMath.frameTimeMs(state.scene.lastFrame + 1, fps)

    fun layout(): TrackLayout {
        val lifted = liftId
        val layers = state.scene.layers.filter { it.id != lifted }
        val placed = TrackLanes.pack(layers)
        val visualCount = max(1, (placed.filter { !it.audio }.maxOfOrNull { it.lane } ?: 0) + 1) + if (lifted != null) 1 else 0
        val audioCount = placed.filter { it.audio }.maxOfOrNull { it.lane + 1 } ?: 0
        val gap = px(LaneGap)
        val lanes = ArrayList<TrackLane>()
        var y = rulerH + gap - scroll
        for (lane in visualCount - 1 downTo 0) {
            val h = px(if (lane == 0) MainLane else OverlayLane)
            lanes += TrackLane(false, lane, y, h)
            y += h + gap
        }
        for (lane in 0 until audioCount) {
            val h = px(AudioLane)
            lanes += TrackLane(true, lane, y, h)
            y += h + gap
        }
        val clips = placed.mapNotNull { p ->
            val lane = lanes.firstOrNull { it.audio == p.audio && it.lane == p.lane } ?: return@mapNotNull null
            TrackClip(p.layer, lane, x(p.layer.startTime.toFloat()), x(p.layer.endTime + 1f))
        }
        return TrackLayout(lanes, clips, y + scroll - rulerH)
    }

    val scroll: Float get() = scrollPx.coerceIn(0f, maxScroll())

    private fun maxScroll(): Float {
        val lifted = liftId
        val placed = TrackLanes.pack(state.scene.layers.filter { it.id != lifted })
        val visual = max(1, (placed.filter { !it.audio }.maxOfOrNull { it.lane } ?: 0) + 1) + if (lifted != null) 1 else 0
        val audio = placed.filter { it.audio }.maxOfOrNull { it.lane + 1 } ?: 0
        val content = px(MainLane) + (visual - 1) * px(OverlayLane) + audio * px(AudioLane) + (visual + audio + 1) * px(LaneGap)
        return max(0f, content - (bottom - rulerH))
    }

    fun revealSelected() {
        val id = state.selectedId ?: return
        val clip = layout().clips.firstOrNull { it.layer.id == id } ?: return
        val room = bottom - rulerH
        val wanted = scroll + (clip.lane.top + clip.lane.height / 2) - (rulerH + room / 2)
        scrollPx = wanted.coerceIn(0f, maxScroll())
    }

    fun revealMain() {
        val main = layout().lanes.firstOrNull { !it.audio && it.lane == 0 } ?: return
        val room = bottom - rulerH
        if (main.bottom > bottom || main.top < rulerH) scrollPx = (scroll + main.top + main.height / 2 - (rulerH + room / 2)).coerceIn(0f, maxScroll())
    }

    fun hitAt(at: Offset): TrackHit {
        if (at.y < rulerH || at.y > bottom) return TrackHit.Empty
        val clips = layout().clips
        val selected = clips.firstOrNull { it.layer.id == state.selectedId }
        if (selected != null && at.y in selected.lane.top..selected.lane.bottom) {
            if (at.x in selected.left - px(GripOut)..selected.left + px(GripIn)) return TrackHit.Grip(selected.layer.id, true)
            if (at.x in selected.right - px(GripIn)..selected.right + px(GripOut)) return TrackHit.Grip(selected.layer.id, false)
        }
        val clip = clips.lastOrNull { at.y in it.lane.top..it.lane.bottom && at.x in it.left..it.right } ?: return TrackHit.Empty
        return TrackHit.Body(clip.layer.id)
    }

    fun tap(hit: TrackHit) {
        if (state.lookOnly) return
        when (hit) {
            is TrackHit.Body, is TrackHit.Grip -> {
                val id = if (hit is TrackHit.Body) hit.id else (hit as TrackHit.Grip).id
                val layer = state.scene.layer(id) ?: return
                if (layer.locked) return state.hint(R.string.layer_locked_hint)
                if (state.selectedId == id) state.clearSelection() else {
                    state.selectedId = id
                    state.panel = EditorPanel.Tools
                }
            }
            TrackHit.Empty -> state.clearSelection()
        }
    }

    fun stopMotion() { motion?.cancel() }

    fun scrubBy(dx: Float): Boolean {
        state.playing = false
        val wanted = nowMs - dx / pxPerMs
        val to = wanted.coerceIn(0f, endMs)
        scrubMs = to
        state.stepTo(TimelineMath.nearestFrame(to, fps))
        return to == wanted
    }

    fun scrollBy(dy: Float): Boolean {
        val wanted = scroll - dy
        scrollPx = wanted.coerceIn(0f, maxScroll())
        return scrollPx == wanted
    }

    fun fling(drag: TrackDrag, velocity: Float) {
        motion?.cancel()
        motion = scope.launch {
            if (drag == TrackDrag.Scrub || drag == TrackDrag.Scroll) {
                var last = 0f
                AnimationState(0f, velocity).animateDecay(decay) {
                    val moved = if (drag == TrackDrag.Scrub) scrubBy(value - last) else scrollBy(value - last)
                    if (!moved) cancelAnimation()
                    last = value
                }
            }
            scrubMs = null
        }
    }

    fun zoomBy(factor: Float) {
        state.timelineZoom = (state.timelineZoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
    }

    private fun snapZoneMs() = px(8.dp) / pxPerMs

    private fun showSnap(snap: Int?) {
        if (snap != null && snap != snapAt) onTick()
        snapAt = snap
    }

    fun beginTrim(hit: TrackHit.Grip, at: Offset): Boolean {
        if (state.lookOnly) return false
        val layer = state.scene.layer(hit.id) ?: return false
        if (layer.locked) { state.hint(R.string.layer_locked_hint); return false }
        if (layer.timingLocked) { state.hint(R.string.layer_timing_locked_hint); return false }
        state.playing = false
        trimId = hit.id
        trimStart = hit.start
        trimBase = layer
        trimScene = state.scene
        trimOffset = time(at.x) - TimelineMath.edgeMs(layer, hit.start)
        fingerX = at.x
        val main = TrackLanes.mainIds(state.scene.layers)
        trimRipple = state.settings.magneticTrack && !TrackLanes.audio(layer) && layer.id in main
        trimFollowers = if (trimRipple) main.mapNotNull { state.scene.layer(it) }.filter { it.startTime > layer.endTime } else emptyList()
        if (trimFollowers.any { it.timingLocked }) { trimRipple = false; trimFollowers = emptyList() }
        snapTargets = TimelineMath.snapTargets(state.scene, setOf(layer.id) + trimFollowers.map { it.id }, state.playheadFrame)
        startLoop()
        return true
    }

    fun trimTo(x: Float) {
        fingerX = x
        applyTrim()
    }

    private fun applyTrim() {
        val base = trimBase ?: return
        val from = trimScene ?: return
        val wanted = time(fingerX) - trimOffset
        val snap = TimelineMath.snapFrame(wanted, snapTargets, fps, snapZoneMs())
        val edge = TimelineMath.trimmedEdges(from, base, emptyList(), trimStart, snap?.let { TimelineMath.frameTimeMs(it, fps) } ?: wanted).first()
        showSnap(snap.takeUnless { edge.limited })
        val start = trimStart
        val followers = trimFollowers
        val ripple = trimRipple
        state.edit(if (start) TRACK_TRIM_START else TRACK_TRIM_END) { s ->
            var next = s.withClip(base.id, edge.layer, from)
            if (ripple) {
                val now = next.layer(base.id)
                if (start && now != null) next = TimelineMath.movedClips(next, now, followers, from.firstShownFrame(base.startTime))
                else if (!start && now != null && followers.isNotEmpty()) {
                    val shift = next.lastShownFrame(now.endTime) - from.lastShownFrame(base.endTime)
                    val first = followers.first()
                    next = TimelineMath.movedClips(next, first, followers.drop(1), (from.firstShownFrame(first.startTime) + shift).coerceAtLeast(0))
                }
            }
            next
        }
    }

    fun endTrim() {
        val key = if (trimStart) TRACK_TRIM_START else TRACK_TRIM_END
        if (state.scene == trimScene) state.cancelGesture(key) else state.endGesture()
        trimId = null
        trimBase = null
        trimScene = null
        trimFollowers = emptyList()
        snapAt = null
    }

    fun beginLift(id: Long, at: Offset): Boolean {
        if (state.lookOnly) return false
        val layer = state.scene.layer(id) ?: return false
        if (layer.locked) { state.hint(R.string.layer_locked_hint); return false }
        val clip = layout().clips.firstOrNull { it.layer.id == id } ?: return false
        state.playing = false
        liftBase = state.scene
        liftLayer = layer
        liftGrabTime = time(at.x)
        liftGrabY = at.y - clip.lane.top
        liftX = at.x
        liftY = at.y
        liftArmed = false
        liftId = id
        targetLane = if (TrackLanes.audio(layer)) null else clip.lane.lane
        snapTargets = TimelineMath.snapTargets(state.scene, id, state.playheadFrame)
        if (state.selectedId != id) {
            state.selectedId = id
            state.panel = EditorPanel.Tools
        }
        startLoop()
        return true
    }

    fun liftTo(at: Offset, slop: Float) {
        if (!liftArmed && (abs(at.x - liftX) > slop || abs(at.y - liftY) > slop)) liftArmed = true
        liftX = at.x
        liftY = at.y
        if (!liftArmed) return
        applyLift()
    }

    private fun applyLift() {
        val original = liftLayer ?: return
        val base = liftBase ?: return
        val lanes = layout().lanes
        if (!TrackLanes.audio(original)) {
            val visual = lanes.filter { !it.audio }
            val over = visual.firstOrNull { liftY in it.top..it.bottom } ?: if (liftY < (visual.firstOrNull()?.top ?: 0f)) visual.firstOrNull() else visual.lastOrNull()
            if (over?.lane != targetLane) { targetLane = over?.lane; onTick() }
        }
        if (original.timingLocked) return
        val wanted = original.startTime + (time(liftX) - liftGrabTime)
        val spanFrames = base.lastShownFrame(original.endTime) + 1 - base.firstShownFrame(original.startTime)
        val spanMs = (original.endTime + 1 - original.startTime).toFloat()
        val found = TimelineMath.moveTarget(wanted, spanMs, spanFrames, snapTargets, fps, snapZoneMs())
        showSnap(found.snap)
        if (state.scene.layer(original.id)?.startTime != TimelineMath.movedStart(base, original, found.frame)) {
            state.edit(TRACK_MOVE) { TimelineMath.movedClips(it, original, emptyList(), found.frame) }
        }
    }

    fun endLift(commit: Boolean) {
        val original = liftLayer
        val base = liftBase
        val lane = targetLane
        if (commit && liftArmed && original != null && base != null && !TrackLanes.audio(original)) {
            val magnet = state.settings.magneticTrack
            val baseMain = TrackLanes.mainIds(base.layers)
            state.edit(TRACK_MOVE) { s -> arranged(s, base, baseMain, original.id, lane ?: 0, magnet) }
        }
        if (state.scene == base) state.cancelGesture(TRACK_MOVE) else state.endGesture()
        liftId = null
        liftLayer = null
        liftBase = null
        targetLane = null
        snapAt = null
    }

    private fun arranged(scene: Scene, base: Scene, baseMain: List<Long>, id: Long, lane: Int, magnet: Boolean): Scene {
        var next = scene
        val wasMain = id in baseMain
        val toMain = lane == 0
        val others = baseMain.filter { it != id }
        val canSequence = magnet && (wasMain || toMain) && (others + id).none { next.layer(it)?.timingLocked == true }
        if (canSequence) {
            val moved = next.layer(id) ?: return next
            val order = if (toMain) {
                val centre = (moved.startTime + moved.endTime) / 2
                val sorted = others.mapNotNull { next.layer(it) }.sortedBy { it.startTime }
                val at = sorted.count { (it.startTime + it.endTime) / 2 < centre }
                sorted.map { it.id }.toMutableList().apply { add(at, id) }
            } else others.mapNotNull { next.layer(it) }.sortedBy { it.startTime }.map { it.id }
            val sequenced = if (wasMain) baseMain else others
            val fromFrame = sequenced.mapNotNull { base.layer(it) }.minOfOrNull { base.firstShownFrame(it.startTime) }
                ?: next.firstShownFrame(moved.startTime)
            next = TrackLanes.sequence(next, order, fromFrame)
            if (toMain) {
                val placed = TrackLanes.pack(next.layers).firstOrNull { it.layer.id == id }
                if (placed != null && placed.lane != 0) next = next.reorder(id, 0)
                for (other in order) {
                    val p = TrackLanes.pack(next.layers).firstOrNull { it.layer.id == other } ?: continue
                    if (p.lane != 0) next = next.reorder(other, 0)
                }
                return next
            }
        }
        val index = TrackLanes.dropIndex(next.layers, id, lane)
        if (index != null) next = next.reorder(id, index)
        return next
    }

    private fun startLoop() {
        liftLoop?.cancel()
        liftLoop = scope.launch {
            var last = withFrameNanos { it }
            while (liftId != null || trimId != null) {
                val now = withFrameNanos { it }
                val step = min((now - last) / 1e9f, 0.05f)
                last = now
                val xNow = if (liftId != null) liftX else fingerX
                val zone = px(EdgeZone)
                val over = when {
                    xNow > size.width - zone -> (xNow - (size.width - zone)) / zone
                    xNow < zone -> -(zone - xNow) / zone
                    else -> 0f
                }.coerceIn(-1.5f, 1.5f)
                if (over == 0f) continue
                if (!scrubBy(-over * px(600.dp) * step)) continue
                if (liftId != null && liftArmed) applyLift()
                if (trimId != null) applyTrim()
            }
        }
    }

    fun settle() {
        scrubMs = null
    }
}

private suspend fun PointerInputScope.trackGestures(view: TrackView, longPressFeel: () -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        view.stopMotion()
        val hit = view.hitAt(down.position)
        val slop = viewConfiguration.touchSlop
        val longPress = viewConfiguration.longPressTimeoutMillis
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var drag = TrackDrag.None
        var last = down.position
        var spread = 0f
        if (hit is TrackHit.Grip) drag = if (view.beginTrim(hit, down.position)) TrackDrag.Trim else TrackDrag.Spent
        while (true) {
            val waitLift = drag == TrackDrag.None && hit is TrackHit.Body
            val left = longPress - (currentEvent.changes.firstOrNull()?.uptimeMillis?.minus(down.uptimeMillis) ?: 0L)
            val event = if (waitLift) withTimeoutOrNull(left.coerceAtLeast(1L)) { awaitPointerEvent() } else awaitPointerEvent()
            if (event == null) {
                drag = if (view.beginLift((hit as TrackHit.Body).id, last)) { longPressFeel(); TrackDrag.Lift } else TrackDrag.Spent
                continue
            }
            val pressed = event.changes.filter { it.pressed }
            if (pressed.size >= 2 && (drag == TrackDrag.None || drag == TrackDrag.Scrub || drag == TrackDrag.Scroll || drag == TrackDrag.Pinch)) {
                val d = hypot(pressed[0].position.x - pressed[1].position.x, pressed[0].position.y - pressed[1].position.y)
                if (drag != TrackDrag.Pinch) { drag = TrackDrag.Pinch; spread = d }
                else if (spread > 0f && d > 0f) { view.zoomBy(d / spread); spread = d }
                event.changes.forEach { it.consume() }
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
            if (!change.pressed) {
                when (drag) {
                    TrackDrag.None -> view.tap(hit)
                    TrackDrag.Trim -> view.endTrim()
                    TrackDrag.Lift -> view.endLift(true)
                    TrackDrag.Scrub, TrackDrag.Scroll -> {
                        val v = tracker.calculateVelocity()
                        view.fling(drag, if (drag == TrackDrag.Scrub) v.x else v.y)
                    }
                    else -> view.settle()
                }
                break
            }
            tracker.addPosition(change.uptimeMillis, change.position)
            val delta = change.position - last
            last = change.position
            when (drag) {
                TrackDrag.None -> {
                    val moved = change.position - down.position
                    if (moved.getDistance() > slop) drag = if (abs(moved.x) >= abs(moved.y)) TrackDrag.Scrub else TrackDrag.Scroll
                }
                TrackDrag.Scrub -> view.scrubBy(delta.x)
                TrackDrag.Scroll -> view.scrollBy(delta.y)
                TrackDrag.Trim -> view.trimTo(change.position.x)
                TrackDrag.Lift -> view.liftTo(change.position, slop)
                TrackDrag.Pinch, TrackDrag.Spent -> Unit
            }
            if (drag != TrackDrag.None) change.consume()
        }
        if (drag == TrackDrag.Lift && view.liftId != null) view.endLift(false)
        if (drag == TrackDrag.Trim && view.trimId != null) view.endTrim()
    }
}

@Composable
internal fun TrackTimeline(state: EditorState, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val view = remember(state, density) {
        TrackView(state, density, scope).also { v ->
            v.onTick = { if (state.settings.vibration) haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
        }
    }
    view.covered = !LocalWide.current && !deskLayout && state.selectedId != null
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val font = androidx.compose.material3.LocalTextStyle.current.fontFamily
    val label = remember(font) { TextStyle(color = Color.White, fontSize = 11.sp, fontFamily = font) }
    val rulerText = remember(font) { TextStyle(color = Am.Inactive, fontSize = 10.sp, fontFamily = font) }
    val outline = remember { Path() }
    val window by remember(view) {
        derivedStateOf {
            val from = floor(view.time(0f) / 2000f) * 2000f
            val to = (floor(view.time(view.size.width.toFloat()) / 2000f) + 1) * 2000f
            from to to
        }
    }
    val pictures = buildMap {
        for (layer in state.scene.layers) {
            if (layer.mediaFill == null || layer.endTime < window.first || layer.startTime > window.second) continue
            val info = state.scene.media(layer.mediaFill!!.uri)
            val turned = info?.orientation == 90 || info?.orientation == 270
            val w = (if (turned) info.height else info?.width)?.coerceAtLeast(1) ?: 1
            val h = (if (turned) info.width else info?.height)?.coerceAtLeast(1) ?: 1
            val tileMs = MainLane.value * w / h * 1000 / state.timelineZoom
            key(layer.id) { mediaStripPicture(layer, state.scene, state.engine, window.first, window.second, tileMs)?.let { put(layer.id, it) } }
        }
    }
    LaunchedEffect(view) { view.revealMain() }
    LaunchedEffect(view, state.selectedId) { view.revealSelected() }
    LaunchedEffect(view, state.playing) { if (state.playing) { view.stopMotion(); view.settle() } }

    Box(
        modifier
            .onSizeChanged { view.size = it }
            .pointerInput(view) { trackGestures(view) { if (state.settings.vibration) haptic.performHapticFeedback(HapticFeedbackType.LongPress) } }
            .drawBehind { drawTracks(view, measurer, label, rulerText, outline, pictures) },
    ) {
        TrackButtons(state, Modifier.align(Alignment.TopStart))
    }
}

@Composable
private fun TrackButtons(state: EditorState, modifier: Modifier) {
    if (state.lookOnly) return
    Row(modifier.padding(start = 6.dp, top = 3.dp)) {
        ModeButton(HomeIcons.Layers, stringResource(R.string.timeline_layers), false) { state.settings.trackTimeline = false }
        Spacer(Modifier.width(4.dp))
        val magnet = state.settings.magneticTrack
        ModeButton(HomeIcons.Magnet, stringResource(if (magnet) R.string.timeline_magnet_on else R.string.timeline_magnet_off), magnet) {
            state.settings.magneticTrack = !magnet
            state.hint(if (!magnet) R.string.timeline_magnet_on else R.string.timeline_magnet_off)
        }
    }
}

@Composable
internal fun ModeButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(24.dp).clip(RoundedCornerShape(6.dp)).background(if (on) Am.Accent.copy(alpha = 0.25f) else Am.Panel.copy(alpha = 0.85f)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(15.dp), tint = if (on) Am.Accent else Am.OnDark)
    }
}

@Composable
internal fun EditorTimeline(state: EditorState, modifier: Modifier = Modifier) {
    if (deskLayout || !state.settings.trackTimeline) {
        Box(modifier) {
            Timeline(state, Modifier.fillMaxSize())
            if (!deskLayout && !state.lookOnly) Box(Modifier.align(Alignment.TopStart).padding(start = 6.dp, top = 3.dp)) {
                ModeButton(HomeIcons.Tracks, stringResource(R.string.timeline_tracks), false) {
                    app.absentmotion.editor.MultiSelect.clear()
                    state.settings.trackTimeline = true
                }
            }
        }
    } else TrackTimeline(state, modifier)
}

private fun DrawScope.drawTracks(
    view: TrackView, measurer: androidx.compose.ui.text.TextMeasurer, label: TextStyle, rulerText: TextStyle, outline: Path,
    pictures: Map<Long, StripPicture>,
) {
    val state = view.state
    val layout = view.layout()
    val bottom = view.bottom
    clipRect(top = view.rulerH, bottom = bottom) {
        for (lane in layout.lanes) {
            if (lane.lane == view.targetLane && !lane.audio && view.liftId != null) {
                drawRect(Am.Accent.copy(alpha = 0.10f), Offset(0f, lane.top), Size(size.width, lane.height))
            } else if (!lane.audio && lane.lane == 0) {
                drawRect(Color.White.copy(alpha = 0.03f), Offset(0f, lane.top), Size(size.width, lane.height))
            }
        }
        val start = view.x(0f)
        if (start > 0f) drawRect(Color.Black.copy(alpha = 0.18f), Offset(0f, view.rulerH), Size(start, bottom - view.rulerH))
        for (clip in layout.clips) {
            if (clip.right < 0f || clip.left > size.width) continue
            drawClip(clip.layer, clip.left, clip.right, clip.lane.top, clip.lane.bottom, clip.lane.audio, pictures[clip.layer.id], view.pxPerMs, measurer, label, outline, state.selectedId == clip.layer.id && view.liftId == null)
        }
        val lifted = view.liftId?.let { state.scene.layer(it) }
        if (lifted != null) {
            val h = view.px(if (TrackLanes.audio(lifted)) AudioLane else OverlayLane)
            val top = view.liftY - view.liftGrabY.coerceAtMost(h)
            drawRoundRect(Color.Black.copy(alpha = 0.35f), Offset(view.x(lifted.startTime.toFloat()), top + 3.dp.toPx()), Size(view.x(lifted.endTime + 1f) - view.x(lifted.startTime.toFloat()), h), CornerRadius(ClipRadius.toPx()))
            drawClip(lifted, view.x(lifted.startTime.toFloat()), view.x(lifted.endTime + 1f), top, top + h, TrackLanes.audio(lifted), pictures[lifted.id], view.pxPerMs, measurer, label, outline, true)
        }
        view.snapAt?.let { frame ->
            val x = view.x(TimelineMath.frameTimeMs(frame, view.fps))
            drawRect(Am.Accent, Offset(x - 0.5.dp.toPx(), view.rulerH), Size(1.dp.toPx(), bottom - view.rulerH))
        }
    }
    drawRect(Am.TimelineBg, Offset.Zero, Size(size.width, view.rulerH))
    drawTrackRuler(view, measurer, rulerText)
    val x = view.originX
    drawRect(Color.White, Offset(x - 1.dp.toPx(), 0f), Size(2.dp.toPx(), bottom))
    drawCircle(Color.White, 4.dp.toPx(), Offset(x, view.rulerH - 4.dp.toPx()))
}

private fun DrawScope.drawTrackRuler(view: TrackView, measurer: androidx.compose.ui.text.TextMeasurer, style: TextStyle) {
    val pxPerSecond = view.pxPerMs * 1000f
    val steps = listOf(0.1f, 0.25f, 0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f, 120f, 300f)
    val major = steps.firstOrNull { it * pxPerSecond >= 64.dp.toPx() } ?: 600f
    val minor = major / if (major >= 1f && (major % 2f == 0f || major == 1f)) 2f else 5f
    val from = floor(view.time(0f) / 1000f / minor).toInt()
    val to = (view.time(size.width) / 1000f / minor).toInt() + 1
    for (i in from..to) {
        val seconds = i * minor
        if (seconds < 0f) continue
        val x = view.x(seconds * 1000f)
        val isMajor = abs(seconds / major - (seconds / major).roundToInt()) < 0.001f
        val h = (if (isMajor) 8.dp else 4.dp).toPx()
        drawRect(Am.Inactive.copy(alpha = if (isMajor) 0.9f else 0.5f), Offset(x, view.rulerH - h), Size(1.dp.toPx(), h))
        if (isMajor) {
            val text = rulerLabel(seconds, major)
            val measured = measurer.measure(text, style)
            drawText(measured, topLeft = Offset(x - measured.size.width / 2f, view.rulerH - h - measured.size.height - 1.dp.toPx()))
        }
    }
}

private fun rulerLabel(seconds: Float, step: Float): String {
    if (step < 1f) {
        val whole = seconds.toInt()
        val tenths = ((seconds - whole) * 10).roundToInt()
        return if (tenths == 0) "${whole / 60}:${(whole % 60).toString().padStart(2, '0')}" else "${(whole % 60)}.${tenths}s"
    }
    val whole = seconds.roundToInt()
    return "${whole / 60}:${(whole % 60).toString().padStart(2, '0')}"
}

private fun DrawScope.drawClip(
    layer: Layer, left: Float, right: Float, top: Float, bottom: Float, audio: Boolean, picture: StripPicture?, pxPerMs: Float,
    measurer: androidx.compose.ui.text.TextMeasurer, label: TextStyle, outline: Path, selected: Boolean,
) {
    val radius = ClipRadius.toPx()
    val from = max(left, -2 * radius)
    val to = min(right, size.width + 2 * radius)
    if (from >= to) return
    val alpha = if (layer.hidden) 0.4f else 1f
    outline.rewind()
    outline.addRoundRect(RoundRect(from, top, to, bottom, CornerRadius(radius)))
    clipPath(outline) {
        val fill = when {
            audio -> Am.AudioBar
            layer.kind == "text" -> Am.TextBar
            else -> Am.LayerBar
        }
        drawRect(fill, Offset(from, top), Size(to - from, bottom - top), alpha = alpha)
        if (picture != null) {
            val tileHeight = (bottom - top).roundToInt().coerceAtLeast(1)
            val tileWidth = (tileHeight.toFloat() * picture.size.width / picture.size.height).roundToInt().coerceAtLeast(1)
            var x = left + tileWidth * floor((from - left) / tileWidth)
            while (x < to) {
                val projectTime = layer.startTime + (x - left) / pxPerMs
                val frame = picture.frames.lastOrNull { it.first <= projectTime + 1 }?.second
                val bitmap = frame ?: picture.bitmap
                drawImage(
                    bitmap, srcOffset = if (frame == null) picture.offset else IntOffset.Zero,
                    srcSize = if (frame == null) picture.size else IntSize(bitmap.width, bitmap.height),
                    dstOffset = IntOffset(x.roundToInt(), top.roundToInt()), dstSize = IntSize(tileWidth, tileHeight), alpha = alpha,
                )
                x += tileWidth
            }
        }
        val name = layer.shownName()
        val room = (to - max(from, 0f) - 12.dp.toPx()).toInt()
        if (room > 8 && (picture == null || bottom - top < 40.dp.toPx())) {
            val text = measurer.measure(name, label, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = room))
            drawText(text, topLeft = Offset(max(from, 0f) + 6.dp.toPx(), top + (bottom - top - text.size.height) / 2))
        } else if (room > 8) {
            val text = measurer.measure(name, label, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = room))
            drawRoundRect(Color.Black.copy(alpha = 0.45f), Offset(max(from, 0f) + 4.dp.toPx(), top + 4.dp.toPx()), Size(text.size.width + 8.dp.toPx(), text.size.height.toFloat()), CornerRadius(3.dp.toPx()))
            drawText(text, topLeft = Offset(max(from, 0f) + 8.dp.toPx(), top + 4.dp.toPx()))
        }
    }
    if (selected) {
        val stroke = 2.dp.toPx()
        drawRoundRect(Color.White, Offset(left, top + stroke / 2), Size(right - left, bottom - top - stroke), CornerRadius(radius), style = Stroke(stroke))
        val grip = GripWidth.toPx()
        for (startEdge in listOf(true, false)) {
            val gx = if (startEdge) left - grip else right
            drawRoundRect(Color.White, Offset(gx, top), Size(grip, bottom - top), CornerRadius(radius / 2))
            drawRoundRect(Color.Black.copy(alpha = 0.55f), Offset(gx + grip / 2 - 1.dp.toPx(), top + (bottom - top) * 0.32f), Size(2.dp.toPx(), (bottom - top) * 0.36f), CornerRadius(1.dp.toPx()))
        }
    }
}
