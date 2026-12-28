package dev.omnilink

import androidx.compose.ui.graphics.Color
import com.google.protobuf.ByteString
import dev.omnilink.protocol.v1.wallpaper
import dev.omnilink.protocol.v1.wallpaperFile
import dev.omnilink.ui.Palette
import dev.omnilink.ui.Palette.Companion.contrast
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpapersTest {
    private fun file(fill: Int, bytes: Long = 1000) = wallpaperFile {
        sha256 = ByteString.copyFrom(ByteArray(32) { fill.toByte() })
        size = bytes
    }

    private val koi = wallpaper {
        theme = "koi-pond"
        name = "2-koi-pond-night"
        still = file(1)
        loop = file(2)
    }
    private val stillName = "01".repeat(32)
    private val loopName = "02".repeat(32)

    @Test
    fun asksForWhatItLacksStillFirst() {
        assertEquals(listOf(koi.still.sha256, koi.loop.sha256), lacking(koi) { false })
        assertEquals(listOf(koi.loop.sha256), lacking(koi) { it == stillName })
        assertEquals(emptyList<ByteString>(), lacking(koi) { true })
        assertEquals("too large", emptyList<ByteString>(), lacking(wallpaper { still = file(1, 65L * 1024 * 1024) }) { false })
    }

    @Test
    fun showsTheOldOneUntilTheNewOneArrives() {
        val old = Scene("old/one", File("old"), null, Look())
        fun with(vararg have: String) = choose(koi, "koi", Look(), old) { name -> File(name).takeIf { name in have } }
        assertEquals(old, with())
        assertEquals(Scene("koi", File(stillName), null, Look()), with(stillName))
        assertEquals(Scene("koi", File(stillName), File(loopName), Look()), with(stillName, loopName))
        assertNull("the computer has none", choose(wallpaper {}, "", Look(), old) { null })
    }

    @Test
    fun looksSurviveStorage() {
        val look = Look(0.83f, side = true, mist = true)
        assertEquals(look, Look.parse(look.toString()))
        for (bad in listOf(null, "", "1", "2,true,false", "NaN,true,false", "x,true,false")) assertNull(bad, Look.parse(bad))
        assertTrue(Look.default("koi-pond", "1-koi-pond-day").side)
        assertEquals(Look(), Look.default("matte-black", "0-ship-at-sea"))
    }

    @Test
    fun aTurnedPondFillsATallScreenAtFullSize() {
        val c = crop(2560, 1080, 1080, 2400, side = true, x = 0.5f)
        assertEquals(1f, c.width, 0.001f)
        assertEquals(2400 / 2560f, c.height, 0.001f)
        assertEquals((1 - c.height) / 2, c.y, 0.001f)
    }

    @Test
    fun aCropIsNeverStretchedAndStaysInside() {
        for (side in listOf(false, true)) for (x in listOf(0f, 0.4f, 1f)) for ((w, h) in listOf(5120 to 2882, 1536 to 1024, 900 to 1600)) {
            val c = crop(w, h, 1080, 2400, side, x, 1.06f)
            val (cw, ch) = if (side) h to w else w to h
            assertEquals("$w x $h $side", 1080 / 2400f, c.width * cw / (c.height * ch), 0.001f)
            assertTrue("$c", c.x >= 0 && c.y >= 0 && c.x + c.width <= 1.001f && c.y + c.height <= 1.001f)
        }
        assertEquals("the right end", 1f, crop(5120, 2882, 1080, 2400, false, 1f).let { it.x + it.width }, 0.001f)
    }

    @Test
    fun onlyABrightPictureIsBroughtDown() {
        assertEquals("a pond at night", 1f, exposure(0.2f, 0.06f), 0f)
        assertEquals("mountains in mist", 0.23f, exposure(0.2f, 0.7f), 0.01f)
        assertEquals("never below the room there is", 0.2f, exposure(0.2f, 1f), 0f)
    }

    /** The shader keeps every channel on the readable side of the veil's limit, so its grey is the worst case. */
    @Test
    fun textReadsOnTheBrightestPicture() {
        val palettes = listOf(
            Palette.Default,
            Palette.from("#0e1a1b", "#e6dfcf", "#e8673a", "#de5634")!!, // koi-pond
            Palette.from("#fffcf0", "#100f0f", "#205ea6", "#d14d41")!!, // flexoki-light
        )
        for (p in palettes) {
            val veil = p.veil()
            val worst = Color(veil.limit, veil.limit, veil.limit)
            for (text in listOf(p.paper, p.dim, p.mint, p.coral, p.amber, p.cream)) assertTrue("$text", contrast(text, worst) >= 4.5f)
            assertTrue("room: ${veil.room}", veil.room > 0.02f)
            assertTrue("leaves some picture: ${veil.limit}", if (p.light) veil.limit < 0.98f else veil.limit > 0.1f)
        }
    }
}
