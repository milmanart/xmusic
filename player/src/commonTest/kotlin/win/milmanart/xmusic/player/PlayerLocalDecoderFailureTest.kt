package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Package F: decoder-failure notification applies to every format, not only AAC. */
class PlayerLocalDecoderFailureTest {
    @Test
    fun localDecoderFailureNotifiesHostForEveryFormat() = runBlocking {
        val formats = listOf(
            AudioFormat("mp3", "mp3", 0, 0, 44_100, ""),
            AudioFormat("flac", "flac", 0, 0, 44_100, ""),
            AudioFormat("vorbis", "ogg", 0, 0, 44_100, ""),
            AudioFormat("aac", "adts", 0, 0, 44_100, "lc"),
            AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"),
            AudioFormat("opus", "webm", 0, 0, 48_000, ""),
        )
        for (format in formats) {
            val http = HttpClient()
            val engine = WaveEngine()
            val downloads = WaveDownloads()
            val file = WaveOfflineFile(length = 512L, format = format)
            var localTrack: WaveTrack? = null
            file.createTrack = { e ->
                (e.createTrack(512L, 0L) as WaveTrack).also { localTrack = it }
            }
            downloads.files["aaaaaaaaaaa"] = file
            val notified = ArrayList<AudioFormat>()
            val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
            player.downloads = downloads
            player.onDecoderFailure = { notified.add(it) }
            player.streamResolverDetailed = { _, _, _, _, _, _, _ ->
                error("stream resolver must not run for an offline local slot")
            }
            try {
                player.playQueue(
                    listOf(Song("aaaaaaaaaaa", "A", durationMs = 180_000)),
                    0,
                    context = "downloads",
                )
                awaitRecovery { engine.active() != null && player.ui.value.load == Load.Idle }
                val track = assertNotNull(localTrack)
                track.error = true
                awaitRecovery { notified.isNotEmpty() }
                assertEquals(format, notified.single(), "decoder failure must notify for $format")
                awaitRecovery { player.ui.value.load is Load.Error && !player.ui.value.wantPlay }
                assertTrue(file.closed == 1)
            } finally {
                player.onDecoderFailure = null
                player.shutdown()
                http.close()
            }
        }
    }
}
