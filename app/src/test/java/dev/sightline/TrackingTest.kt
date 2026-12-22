package dev.sightline
import dev.sightline.game.*
import org.junit.Assert.*
import org.junit.Test

class TrackingTest {
    @Test fun distance() {
        assertEquals(5f, rangeMeters(1500f,16,48f), .001f)
        assertEquals(5f, rangeMeters(1500f,25,75f), .001f)
    }
    @Test fun consecutive() {
        val c = Confirmation()
        assertTrue(c.accept(setOf(0,1)).isEmpty())
        assertEquals(setOf(1), c.accept(setOf(1,2)))
        c.accept(emptySet())
        assertTrue(c.accept(setOf(1)).isEmpty())
    }
}
