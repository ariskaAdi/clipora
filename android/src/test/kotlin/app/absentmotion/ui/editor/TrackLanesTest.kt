package app.absentmotion.ui.editor

import app.absentmotion.model.Layer
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import org.junit.Assert.assertEquals
import org.junit.Test

class TrackLanesTest {
    private fun clip(id: Long, start: Int, end: Int, kind: String = "shape") = Layer(XmlNode(kind, linkedMapOf("id" to "$id", "startTime" to "$start", "endTime" to "$end")))

    private fun scene(vararg clips: Layer) =
        Scene.parse("""<scene width="100" height="100" fps="30"/>""").let { Scene(it.node.copy(children = clips.map { c -> c.node })) }

    private fun lanes(vararg clips: Layer) = TrackLanes.pack(clips.toList()).associate { it.layer.id to it.lane }

    @Test fun clipsOneAfterAnotherShareTheMainTrack() =
        assertEquals(mapOf(1L to 0, 2L to 0, 3L to 0), lanes(clip(1, 0, 999), clip(2, 1000, 1999), clip(3, 2000, 2999)))

    @Test fun aClipOverAnotherGoesOneTrackUp() =
        assertEquals(mapOf(1L to 0, 2L to 0, 3L to 1), lanes(clip(1, 0, 999), clip(2, 1000, 1999), clip(3, 500, 1500)))

    @Test fun stackedOverlaysClimbOneTrackEach() =
        assertEquals(mapOf(1L to 0, 2L to 1, 3L to 2), lanes(clip(1, 0, 2999), clip(2, 0, 999), clip(3, 500, 1500)))

    @Test fun anOverlayAfterTheMainClipsDropsToTheMainTrack() =
        assertEquals(mapOf(1L to 0, 2L to 1, 3L to 0), lanes(clip(1, 0, 999), clip(2, 0, 500), clip(3, 1000, 1999)))

    @Test fun soundsGetTheirOwnTracks() {
        val placed = TrackLanes.pack(listOf(clip(1, 0, 999), clip(2, 0, 999, "audio"), clip(3, 500, 1500, "audio"), clip(4, 1000, 1999, "audio")))
        assertEquals(listOf(false, true, true, true), placed.sortedBy { it.layer.id }.map { it.audio })
        assertEquals(mapOf(1L to 0, 2L to 0, 3L to 1, 4L to 0), placed.associate { it.layer.id to it.lane })
    }

    @Test fun mainTrackIsListedInTimeOrder() =
        assertEquals(listOf(3L, 1L, 2L), TrackLanes.mainIds(listOf(clip(1, 1000, 1999), clip(2, 2000, 2999), clip(3, 0, 999), clip(4, 0, 2999, "audio"))))

    @Test fun droppingOnTheMainTrackPutsTheClipUnderTheOneItCovers() {
        val layers = listOf(clip(1, 0, 999), clip(2, 0, 999))
        assertEquals(0, TrackLanes.dropIndex(layers, 2, 0))
        assertEquals(1, TrackLanes.dropIndex(layers, 2, 1))
        assertEquals(null, TrackLanes.dropIndex(listOf(clip(1, 0, 999), clip(2, 2000, 2999)), 2, 1))
    }

    @Test fun sequencingPlacesClipsBackToBack() {
        val s = TrackLanes.sequence(scene(clip(1, 0, 999), clip(2, 3000, 3999), clip(3, 5000, 5499)), listOf(3L, 1L, 2L), 0)
        val frames = listOf(3L, 1L, 2L).map { id -> s.layer(id)!!.let { s.firstShownFrame(it.startTime) to s.lastShownFrame(it.endTime) } }
        assertEquals(0, frames[0].first)
        assertEquals(frames[0].second + 1, frames[1].first)
        assertEquals(frames[1].second + 1, frames[2].first)
        assertEquals(listOf(15, 30, 30), frames.map { it.second - it.first + 1 })
    }
}
