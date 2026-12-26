package win.milmanart.xmusic.innertube

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** The radio and RD mixes must emit only primary items and never both the audio and video counterpart of one song. */
class SameSongKeyTest {
    @Test
    fun audioAndVideoUploadsShareAKey() {
        val audio = Song("a1", "MAGIC", listOf("Ado"))
        val video = Song("v1", "MAGIC (Official Video)", listOf("Ado", "Someone"))
        val clip = Song("v2", "  magic [MV] ", listOf("ADO"))
        assertEquals(audio.sameSongKey, video.sameSongKey)
        assertEquals(audio.sameSongKey, clip.sameSongKey)
    }

    @Test
    fun liveVersionsAndOtherArtistsStayDifferent() {
        val audio = Song("a1", "MAGIC", listOf("Ado"))
        assertNotEquals(audio.sameSongKey, Song("l1", "MAGIC (Live)", listOf("Ado")).sameSongKey)
        assertNotEquals(audio.sameSongKey, Song("o1", "MAGIC", listOf("Other Artist")).sameSongKey)
    }

    @Test
    fun parsePanelSongsSkipsCounterpartsUnplayableItemsAndExcludedSeed() {
        val radioResponse = Json.parseToJsonElement(
            """
            {
              "playlistPanelRenderer": {
                "contents": [
                  {
                    "playlistPanelVideoWrapperRenderer": {
                      "primaryRenderer": {
                        "playlistPanelVideoRenderer": {
                          "videoId": "magic_aud",
                          "title": {"runs": [{"text": "MAGIC"}]},
                          "longBylineText": {"runs": [{"text": "Ado", "navigationEndpoint": {"browseEndpoint": {"browseId": "UC1", "browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}}]}
                        }
                      },
                      "counterpart": [{
                        "counterpartRenderer": {
                          "playlistPanelVideoRenderer": {
                            "videoId": "magic_mv",
                            "title": {"runs": [{"text": "MAGIC"}]},
                            "longBylineText": {"runs": [{"text": "Ado"}]}
                          }
                        }
                      }]
                    }
                  },
                  {
                    "playlistPanelVideoRenderer": {
                      "videoId": "dead_vid",
                      "title": {"runs": [{"text": "Unavailable"}]},
                      "unplayableText": {"runs": [{"text": "Song unavailable"}]}
                    }
                  },
                  {
                    "playlistPanelVideoRenderer": {
                      "videoId": "propose_vid",
                      "title": {"runs": [{"text": "プロポーズ"}]},
                      "longBylineText": {"runs": [{"text": "9Lana"}]}
                    }
                  },
                  {
                    "playlistPanelVideoWrapperRenderer": {
                      "primaryRenderer": {
                        "playlistPanelVideoRenderer": {
                          "videoId": "hana_aud",
                          "title": {"runs": [{"text": "花になって - Be a flower"}]},
                          "longBylineText": {"runs": [{"text": "Ryokuoushoku Shakai"}]}
                        }
                      },
                      "counterpart": [{
                        "counterpartRenderer": {
                          "playlistPanelVideoRenderer": {
                            "videoId": "hana_mv",
                            "title": {"runs": [{"text": "花になって - Be a flower"}]},
                            "longBylineText": {"runs": [{"text": "Ryokuousyoku Shakai"}]}
                          }
                        }
                      }]
                    }
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val songs = InnerTube.parsePanelSongs(radioResponse)
        assertEquals(listOf("magic_aud", "propose_vid", "hana_aud"), songs.map { it.videoId })
        assertEquals("magic_mv", songs[0].counterpartId)
        assertEquals(null, songs[1].counterpartId)
        assertEquals("hana_mv", songs[2].counterpartId)

        // When the MV was the seed videoId, the audio track whose counterpartId matches the seed is excluded too.
        val afterMvSeed = InnerTube.parsePanelSongs(radioResponse, excludeVideoId = "hana_mv")
        assertEquals(listOf("magic_aud", "propose_vid"), afterMvSeed.map { it.videoId })
    }

    @Test
    fun parsePanelSongsSupportsMixContinuationRootAndDedupeSongsHandlesRomanizationMismatch() {
        val continuationPanel = Json.parseToJsonElement(
            """
            {
              "contents": [
                {
                  "playlistPanelVideoWrapperRenderer": {
                    "primaryRenderer": {
                      "playlistPanelVideoRenderer": {
                        "videoId": "searchlight_mv",
                        "title": {"runs": [{"text": "サーチライト"}]},
                        "longBylineText": {"runs": [{"text": "CLAN QUEEN"}]}
                      }
                    },
                    "counterpart": [{
                      "counterpartRenderer": {
                        "playlistPanelVideoRenderer": {
                          "videoId": "searchlight_aud",
                          "title": {"runs": [{"text": "サーチライト"}]},
                          "longBylineText": {"runs": [{"text": "CLAN QUEEN"}]}
                        }
                      }
                    }]
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val parsed = InnerTube.parsePanelSongs(continuationPanel)
        assertEquals(listOf("searchlight_mv"), parsed.map { it.videoId })
        assertEquals("searchlight_aud", parsed.single().counterpartId)

        val queuedAudio = Song("hana_aud", "花になって - Be a flower", listOf("Ryokuoushoku Shakai"), counterpartId = "hana_mv")
        val incomingMv = Song("hana_mv", "花になって - Be a flower", listOf("Ryokuousyoku Shakai"))
        val fresh = Song("new_1", "Another Song", listOf("Someone"))
        val added = listOf(incomingMv, fresh).dedupeSongs(existing = listOf(queuedAudio))
        assertEquals(listOf("new_1"), added.map { it.videoId })

        val encoded = Json.encodeToString(Song.serializer(), queuedAudio)
        assertFalse("counterpartId" in encoded)
        assertFalse("hana_mv" in encoded)
    }
}
