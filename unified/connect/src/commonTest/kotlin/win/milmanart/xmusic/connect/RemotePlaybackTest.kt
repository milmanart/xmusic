package win.milmanart.xmusic.connect

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class RemotePlaybackTest {
    @Test
    fun keepsDesktopTrackWithUnknownDuration() {
        val raw = Json.parseToJsonElement(
            """{"video_id":"track","title":"Track","duration_ms":null,"thumb":null,"album":null}"""
        )
        val song = assertNotNull(Json.decodeQueueSong(raw))
        assertEquals(0L, song.durationMs)
        assertEquals(0, listOf(song).remoteTrackIndex(RemoteState(trackId = "track", index = 1)))
        assertEquals(-1, listOf(song).remoteTrackIndex(RemoteState(trackId = "different", index = 0)))
    }
}
