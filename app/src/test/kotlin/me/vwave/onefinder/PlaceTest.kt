package me.vwave.onefinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class PlaceTest {
    private val place = Place(latitude = 50.45, longitude = -0.00001, accuracy = 12f, time = 1_000_000)

    @Test
    fun `belongs to the tracker only around the time it was seen`() {
        assertTrue(place.matches(seen = 1_000_000))
        assertTrue(place.matches(seen = 1_000_000 - 30_000))
        assertFalse("the phone moved on", place.matches(seen = 1_000_000 - 30_001))
        assertFalse("from an earlier visit", place.matches(seen = 1_000_000 + 30_001))
    }

    @Test
    fun `writes coordinates the same way in every language`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("geo:50.450000,-0.000010?q=50.450000,-0.000010(Chipolo%20ONE)", place.geoUri("Chipolo%20ONE"))
        } finally {
            Locale.setDefault(before)
        }
    }
}
