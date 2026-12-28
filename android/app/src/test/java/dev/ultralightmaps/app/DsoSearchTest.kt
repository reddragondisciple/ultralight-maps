package dev.ultralightmaps.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DsoSearchTest {
    @Test
    fun matchesByIdNameAndConstellationsIncludingRussian() {
        assertTrue(dsoMatchesQuery("M31", "Andromeda Galaxy", "And", "Андромеда", "m31"))
        assertTrue(dsoMatchesQuery("M31", "Andromeda Galaxy", "And", "Андромеда", "andromeda"))
        assertTrue(dsoMatchesQuery("M31", "Andromeda Galaxy", "And", "Андромеда", "And"))
        assertTrue(dsoMatchesQuery("M31", "Andromeda Galaxy", "And", "Андромеда", "андромед"))
        assertTrue(dsoMatchesQuery("M42", "Great Orion Nebula", "Ori", "Орион", "ОРИОН"))
        assertTrue(dsoMatchesQuery("NGC 7000", "North America Nebula", "Cyg", "Лебедь", "лебед"))
        assertFalse(dsoMatchesQuery("M31", "Andromeda Galaxy", "And", "Андромеда", "орион"))
        assertTrue(dsoMatchesQuery("M31", "Andromeda Galaxy", "And", "Андромеда", "  "))
    }
}
