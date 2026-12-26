package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class InnerTubeGenresTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun recommendedGenresShelfKeepsNavigationButtonsAsTopics() {
        val shelf = obj(
            """
            {
              "musicCarouselShelfRenderer": {
                "header": {"musicCarouselShelfBasicHeaderRenderer": {"title": {"runs": [{"text": "Recommended genres"}]}}},
                "contents": [
                  {"musicNavigationButtonRenderer": {
                    "buttonText": {"runs": [{"text": "Pop"}]},
                    "clickCommand": {"browseEndpoint": {
                      "browseId": "FEmusic_moods_and_genres_category", "params": "pop-params"
                    }}
                  }},
                  {"musicNavigationButtonRenderer": {
                    "buttonText": {"runs": [{"text": "Rock"}]},
                    "clickCommand": {"browseEndpoint": {
                      "browseId": "FEmusic_moods_and_genres_category", "params": "rock-params"
                    }}
                  }},
                  {"musicNavigationButtonRenderer": {
                    "buttonText": {"runs": [{"text": "Pop"}]},
                    "clickCommand": {"browseEndpoint": {
                      "browseId": "FEmusic_moods_and_genres_category", "params": "pop-params"
                    }}
                  }},
                  {"musicNavigationButtonRenderer": {
                    "buttonText": {"runs": [{"text": "Not a topic"}]},
                    "clickCommand": {"browseEndpoint": {
                      "browseId": "FEmusic_something_else", "params": "other-params"
                    }}
                  }}
                ]
              }
            }
            """.trimIndent(),
        )
        val carousel = shelf["musicCarouselShelfRenderer"]!!
        val parsed = InnerTube(HttpClient()).parseBrowseShelf(carousel)
        assertNotNull(parsed)
        assertEquals("Recommended genres", parsed.title)
        assertEquals(
            listOf(
                DiscoveryTopic("Pop", "pop-params"),
                DiscoveryTopic("Rock", "rock-params"),
            ),
            parsed.topics,
        )
        assertEquals(emptyList(), parsed.tiles)
    }

    @Test
    fun shelfWithoutTilesOrTopicsIsIgnored() {
        val shelf = obj("""{"musicCarouselShelfRenderer": {"contents": [{"continuationItemRenderer": {}}]}}""")
        assertNull(InnerTube(HttpClient()).parseBrowseShelf(shelf["musicCarouselShelfRenderer"]!!))
    }
}
