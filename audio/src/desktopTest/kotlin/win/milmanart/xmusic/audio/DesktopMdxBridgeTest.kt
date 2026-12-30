package win.milmanart.xmusic.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopMdxBridgeTest {

    @Test
    fun mdxConstantsMatchTheStandard48kGrid() {
        assertEquals(2_787, MdxNative.TRIM_48)
        assertEquals(278_640, MdxNative.STEP_48)
        assertEquals(MdxNative.STEP_48 + 2 * MdxNative.TRIM_48, MdxNative.CHUNK_48)
        assertEquals(284_214, MdxNative.CHUNK_48)
        assertEquals(4 * 2560 * 256, MdxNative.SPEC_FLOATS)
        assertEquals(2_621_440, MdxNative.SPEC_FLOATS)
    }

    @Test
    fun hostBridgeZeroHandleIsSafeNoOp() {
        assertFalse(XCoreHostBridge.feed(0L, 0L, 100L, ByteArray(8), 0, 8))
        assertFalse(XCoreHostBridge.feed(0L, -1L, 100L, ByteArray(8), 0, 8))
        assertFalse(XCoreHostBridge.feed(0L, 0L, 100L, ByteArray(8), 4, 8))
        assertFalse(XCoreHostBridge.feed(0L, 0L, 100L, ByteArray(8), 0, 0))
        assertEquals(5L, XCoreHostBridge.decode(0L, 5L, 20L))
        assertEquals(0L, XCoreHostBridge.decode(0L, -5L, 20L))
        assertFalse(XCoreHostBridge.read(0L, 0L, ShortArray(8), 4))
        assertFalse(XCoreHostBridge.read(0L, 0L, ShortArray(4), 4))
        assertFalse(XCoreHostBridge.read(0L, 0L, ShortArray(8), 0))
        XCoreHostBridge.evict(0L, 0L, 10L)
        XCoreHostBridge.evict(0L, 999L, -5L)
        val info = LongArray(11) { 7L }
        XCoreHostBridge.info(0L, info)
        assertTrue(info.all { it == 7L })
        val shortInfo = LongArray(3) { 9L }
        XCoreHostBridge.info(0L, shortInfo)
        assertTrue(shortInfo.all { it == 9L })
        XCoreHostBridge.release(0L)
    }
}
