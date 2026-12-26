package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class ArtistPageTest {
    @Test
    fun artistPageKeepsFullBioAndNavigableShelves() {
        val bio = "Artist biography. ".repeat(45).trim()
        val response = Json.parseToJsonElement("""
            {
              "header":{"musicImmersiveHeaderRenderer":{
                "title":{"simpleText":"Artist"},
                "monthlyListenerCount":{"runs":[{"text":"150K monthly listeners"}]},
                "description":{"simpleText":"Short preview"}
              }},
              "contents":[
                {"musicDescriptionShelfRenderer":{"description":{"runs":[{"text":"$bio"}]}}},
                {"musicShelfRenderer":{
                  "title":{"runs":[{"text":"Songs","navigationEndpoint":{"browseEndpoint":{"browseId":"VLPLall"}}}]},
                  "contents":[{"musicResponsiveListItemRenderer":{
                    "playlistItemData":{"videoId":"track"},
                    "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"simpleText":"Title"}}}]
                  }}]
                }},
                {"musicCarouselShelfRenderer":{"contents":[
                  {"musicTwoRowItemRenderer":{"title":{"simpleText":"Album"},"navigationEndpoint":{"browseEndpoint":{"browseId":"MPREone"}}}},
                  {"musicTwoRowItemRenderer":{"title":{"simpleText":"Similar"},"navigationEndpoint":{"browseEndpoint":{"browseId":"UCtwo"}}}}
                ]}}
              ]
            }
        """.trimIndent())
        val http = HttpClient()
        try {
            val artist = InnerTube(http).parseArtist(response, "UCone")
            assertEquals(bio, artist.description)
            assertEquals("150K monthly listeners", artist.audience)
            assertEquals("VLPLall", artist.allSongsId)
            assertEquals(listOf("UCone"), artist.songs.single().artistIds)
            assertEquals(listOf(Tile.Kind.ALBUM, Tile.Kind.ARTIST), artist.shelves.single().tiles.map { it.kind })
        } finally {
            http.close()
        }
    }
}
