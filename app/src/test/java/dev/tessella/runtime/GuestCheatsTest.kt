package dev.tessella.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuestCheatsTest {
    @Test
    fun savedLineRoundTrips() {
        val cheat = GuestCheats.Saved("Dinheiro", "libgame.so+0x1a2b", GuestCheats.Width.INT, 99999, true)
        assertEquals(cheat, GuestCheats.Saved.parse(cheat.line()))
    }

    @Test
    fun nameCannotBreakTheFormat() {
        val cheat = GuestCheats.Saved("a|b", "0x00100000", GuestCheats.Width.SHORT, -5, false)
        val parsed = GuestCheats.Saved.parse(cheat.line())!!
        assertEquals("a/b", parsed.name)
        assertEquals(-5L, parsed.value)
        assertEquals(GuestCheats.Width.SHORT, parsed.width)
    }

    @Test
    fun commentsAndBrokenLinesAreSkipped() {
        assertNull(GuestCheats.Saved.parse("# nome|lugar|largura|valor|congelado"))
        assertNull(GuestCheats.Saved.parse("x|y|3|1|0"))
        assertNull(GuestCheats.Saved.parse("x|y|4|abc|0"))
        assertNull(GuestCheats.Saved.parse("só texto"))
    }

    @Test
    fun aspectNamesParse() {
        assertEquals(GuestScreen.Aspect.WIDE_21_9, GuestScreen.Aspect.of("21:9"))
        assertEquals(GuestScreen.Aspect.SUPER_32_9, GuestScreen.Aspect.of("32:9"))
        assertNull(GuestScreen.Aspect.of("4:3"))
    }
}
