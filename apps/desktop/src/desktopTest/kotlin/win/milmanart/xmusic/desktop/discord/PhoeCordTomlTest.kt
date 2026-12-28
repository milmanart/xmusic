package win.milmanart.xmusic.desktop.discord

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoeCordTomlTest {
    @Test
    fun readsOurPluginSettingsAndPluginsOff() {
        val text = """
            # top comment
            plugins_off = ["no_track", "xmusic_only_presence"]

            [plugins.xmusic_only_presence]
            allowed_app_ids = ["1576693200893120772", "123"]
            keep_custom_status = false
            debug_log = true
        """.trimIndent()
        val s = PhoeCordToml.inspect(text)
        assertFalse(s.unsupported)
        assertTrue(s.hasPluginTable)
        assertEquals(setOf("no_track", "xmusic_only_presence"), s.pluginsOff)
        assertEquals(listOf("1576693200893120772", "123"), s.allowedAppIds)
        assertEquals(false, s.keepCustomStatus)
        assertEquals(true, s.debugLog)
    }

    @Test
    fun stripsPluginTablesAndPluginsOffEntryPreservingOthers() {
        val text = "plugins_off = [\n  \"no_track\",\n  \"xmusic_only_presence\",\n  \"other\"\n]\n\n[plugins.xmusic_only_presence]\nallowed_app_ids = [\"1576693200893120772\"]\n\n[plugins.xmusic_only_presence.sub]\nx = 1\n\n[plugins.no_track]\nenabled = false\n# kept comment\n"
        val r = PhoeCordToml.stripPlugin(text)
        assertTrue(r.ok, r.reason)
        val stripped = r.text!!
        assertFalse(stripped.contains("xmusic_only_presence"))
        assertTrue(stripped.contains("\"no_track\""))
        assertTrue(stripped.contains("\"other\""))
        assertTrue(stripped.contains("[plugins.no_track]"))
        assertTrue(stripped.contains("kept comment"))
        val after = PhoeCordToml.inspect(stripped)
        assertFalse(after.unsupported)
        assertFalse(after.hasPluginTable)
        assertFalse(after.pluginsOff.contains("xmusic_only_presence"))
        assertTrue(after.pluginsOff.contains("no_track"))
    }

    @Test
    fun handlesBomCrlfQuotedTableAndComments() {
        val crlf = "\uFEFFplugins_off = [\"xmusic_only_presence\"] # comment\r\n\r\n[plugins.\"xmusic_only_presence\"]\r\nenabled = true # on\r\n"
        val s = PhoeCordToml.inspect(crlf)
        assertTrue(s.hasPluginTable)
        assertEquals(true, s.enabledInTable)
        assertTrue(s.pluginsOff.contains("xmusic_only_presence"))
        val r = PhoeCordToml.stripPlugin(crlf)
        assertTrue(r.ok)
        assertFalse(r.text!!.contains("xmusic_only_presence"))
    }

    @Test
    fun failsClosedOnInlineTableOrMalformedInput() {
        val inline = "plugins = { xmusic_only_presence = { enabled = true } }\n"
        val s = PhoeCordToml.inspect(inline)
        assertTrue(s.unsupported)
        val r = PhoeCordToml.stripPlugin(inline)
        assertFalse(r.ok)
        assertEquals("CONFIG_UNSUPPORTED_TOML", r.reason)
        val danglingArray = "plugins_off = [\n \"xmusic_only_presence\"\n"
        val r2 = PhoeCordToml.stripPlugin(danglingArray)
        assertFalse(r2.ok)
        assertNull(r2.text)
    }
}
