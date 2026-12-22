package dev.sightline

import dev.sightline.game.*
import org.junit.Assert.*
import org.junit.Test

class RecognitionTest {
    private val image = Pixels(200,260)
    private val joints = MutableList<Point?>(33) { null }.apply {
        this[2] = Point(90f,50f); this[5] = Point(110f,50f)
        this[11] = Point(70f,90f); this[12] = Point(130f,90f)
        this[23] = Point(80f,190f); this[24] = Point(120f,190f)
        this[13] = Point(45f,135f); this[14] = Point(155f,135f)
        this[15] = Point(45f,175f); this[16] = Point(155f,175f)
        this[25] = Point(80f,250f); this[26] = Point(120f,250f)
    }

    // Median colors of bare forehead, hair and arm samples that were accepted as ORANGE bands
    // in public sample photos. There was no band in any of them.
    private val bareSkinAndHair = intArrayOf(0x5e3522,0x80492f,0x9c5e3d,0xa3613f,0x744823,0xb6662d,0x70391b)

    private fun paint(x: Int,y: Int,band: Band) = paint(x,y,band.rgb)
    private fun paint(x: Int,y: Int,rgb: Int) {
        for (row in y-8..y+8) for (col in x-10..x+10) image.data[row*200+col] = rgb
    }
    private fun scan(wrists: Boolean = true) = Pose(joints).bands(image,wrists)!!
    private val gate = IdentityGate()
    private fun confirm(i: Int,c: Candidate = scan()) = gate.accept(listOf(c),i*50L).single().confirmed

    @Test fun paletteAndRejections() {
        for (color in Band.entries) assertEquals(color,Band.of(color.rgb))
        assertEquals(Band.RED,Band.of(0xff0010))
        for (color in listOf(0x333333,0xffffff,0x120000,0xe1c4aa,0xff4000)) assertNull(Band.of(color))
    }

    @Test fun bareSkinAndHairAreNeverAPlayer() {
        for (skin in bareSkinAndHair) for (wrists in listOf(false,true)) {
            paint(100,38,skin); paint(45,166,skin); paint(155,166,skin)
            val gate = IdentityGate()
            val results = (1..4).map { gate.accept(listOf(scan(wrists)),it*50L).single() }
            assertEquals("#%06x".format(skin),"No band",results.last().status)
            assertTrue(results.none { it.confirmed })
        }
    }

    @Test fun bareForearmsDoNotVetoAHeadband() {
        paint(100,38,Band.GREEN)
        for (skin in bareSkinAndHair) {
            paint(45,166,skin); paint(155,166,skin)
            assertEquals("#%06x".format(skin),Band.GREEN.ordinal,scan().id)
            assertEquals("Head",scan().source)
        }
    }

    @Test fun vividOrangeBandStillIdentifiesInShade() {
        // App orange, a redder safety orange, and app orange at half and 35% brightness.
        for (orange in listOf(Band.ORANGE.rgb,0xff6e00,0x7f4917,0x593310)) assertEquals(Band.ORANGE,Band.of(orange))
        paint(45,166,0x7f4917); paint(155,166,0x7f4917)
        assertEquals(Band.ORANGE.ordinal,scan().id)
        assertEquals("Both wrists",scan().source)
    }

    @Test fun matchingBandsAreOnePerson() {
        paint(100,38,Band.PINK); paint(45,166,Band.PINK); paint(155,166,Band.PINK)
        assertEquals(3,scan().samples.size)
        assertEquals(Band.PINK.ordinal,scan().id)
        assertFalse(confirm(1))
        assertTrue(confirm(2))
        assertEquals("Head",scan(false).source)
    }

    @Test fun hiddenHeadBothWristsAndNoHeadOnlyMatch() {
        joints[2] = null; joints[5] = null
        paint(45,166,Band.GREEN); paint(155,166,Band.GREEN)
        assertNull(scan(false).id)
        assertEquals("Both wrists",scan().source)
        assertFalse(confirm(1))
        assertTrue(confirm(2))
    }

    @Test fun oneWristNeedsFourConsecutiveFrames() {
        paint(45,166,Band.CYAN)
        for (i in 1..3) assertFalse(confirm(i))
        assertTrue(confirm(4))
        assertFalse(confirm(5,scan().copy(source = "Right wrist")))
        assertFalse(confirm(25))
    }

    @Test fun rejectMixedColorsAndDuplicates() {
        paint(100,38,Band.PINK); paint(45,166,Band.BLUE)
        assertNull(scan().id)
        val head = scan(false)
        assertFalse(confirm(1,head))
        val people = gate.accept(listOf(head,head.copy(center=Point(180f,80f))),100)
        assertTrue(people.all { !it.confirmed && it.status == "Duplicate ID" })
        assertFalse(confirm(3,head))
    }

    @Test fun losingSightClearsIdentity() {
        paint(100,38,Band.PURPLE)
        assertFalse(confirm(1))
        assertTrue(confirm(2))
        assertTrue(gate.accept(emptyList(),150).isEmpty())
        assertFalse(confirm(4))
        assertFalse(confirm(5,scan().copy(center=Point(600f,100f))))
        image.data.fill(0)
        assertNull(scan().id)
    }

    @Test fun ignoresColorsAwayFromJoints() {
        paint(40,50,Band.YELLOW)
        assertNull(scan().id)
        assertNull(image.sample(Point(-5f,-10f),10f,10f))
        assertNull(Pose(List(33){null}).bands(image,true))
    }

    @Test fun requiresFourOutfitViewsAndRejectsTies() {
        val views = listOf(Band.RED,Band.GREEN,Band.BLUE,Band.YELLOW).map {
            image.data.fill(it.rgb)
            Outfit.read(Pose(joints),image)!!
        }
        var g = Gallery()
        for (view in views) {
            assertNull(g.identify(view))
            g = g.add(view)
        }
        for (view in views) assertEquals(0,g.identify(view))
        image.data.fill(0)
        assertNull(g.identify(Outfit.read(Pose(joints),image)!!))
        repeat(4) { g = g.add(views.first()) }
        assertNull(g.identify(views.first()))
    }
}
