package win.milmanart.xmusic.innertube

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CaptionSelectionTest {
    @Test
    fun selectsOriginalInsteadOfEarlierTranslations() {
        val response = Json.parseToJsonElement(
            """{"videoDetails":{"defaultAudioLanguage":"ja"},
               "captions":{"playerCaptionsTracklistRenderer":{"captionTracks":[
                 {"languageCode":"es"},{"languageCode":"ru"},{"languageCode":"ja"}
               ]}}}""",
        )

        assertEquals(listOf("ja"), originalCaptionTracks(response).map { it["languageCode"].str })
    }

    @Test
    fun usesSingleAudioRecognitionAsOriginalWhenLanguageMetadataIsAbsent() {
        val response = Json.parseToJsonElement(
            """{"captions":{"playerCaptionsTracklistRenderer":{"captionTracks":[
                 {"languageCode":"es"},{"languageCode":"ja","kind":"asr"},{"languageCode":"ja"}
               ]}}}""",
        )

        assertEquals(listOf("ja"), originalCaptionTracks(response).map { it["languageCode"].str })
        assertEquals(null, originalCaptionTracks(response).first()["kind"].str)
    }

    @Test
    fun excludesAutomaticCaptionsWhenTheyAreTheOnlyOriginalTrack() {
        val response = Json.parseToJsonElement(
            """{"videoDetails":{"defaultAudioLanguage":"en"},"captions":{"playerCaptionsTracklistRenderer":{
                "captionTracks":[{"languageCode":"en","kind":"asr"},{"languageCode":"en","vssId":"a.en"},
                {"languageCode":"ko"}]}}}""",
        )
        assertTrue(originalCaptionTracks(response).isEmpty())
    }

    @Test
    fun usesOfficialLyricsAndKeepsTheirOwnTimestamps() {
        val response = Json.parseToJsonElement(
            """{"timedLyricsModel":{"lyricsData":{"sourceMessage":"LyricFind","timedLyricsData":[
                {"lyricLine":"첫 줄","cueRange":{"startTimeMilliseconds":"200","endTimeMilliseconds":"800"}},
                {"lyricLine":"둘째 줄","cueRange":{"startTimeMilliseconds":"800","endTimeMilliseconds":"1300"}}
            ]}}}""",
        )
        val lyrics = requireNotNull(parseTrackLyrics(response))
        assertEquals("첫 줄\n둘째 줄", lyrics.text)
        assertEquals("LyricFind", lyrics.source)
        assertEquals(listOf(200L, 800L), lyrics.cues.map { it.startMs })
    }

    @Test
    fun ignoresTranslatedOnlyTracksWhenOriginalIsUnknown() {
        val response = Json.parseToJsonElement(
            """{"captions":{"playerCaptionsTracklistRenderer":{"captionTracks":[
                 {"languageCode":"es"}
               ]}}}""",
        )

        assertTrue(originalCaptionTracks(response).isEmpty())
    }

    @Test
    fun doesNotInferOriginalFromDubbedAudio() {
        val response = Json.parseToJsonElement(
            """{"captions":{"playerCaptionsTracklistRenderer":{"captionTracks":[
                 {"languageCode":"es","kind":"asr"}
               ],"audioTracks":[{},{}]}}}""",
        )

        assertTrue(originalCaptionTracks(response).isEmpty())
    }
}

