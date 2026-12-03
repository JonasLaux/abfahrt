package dev.wlwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DataTest {
    // Real monitor reply for Pilgramgasse, captured 2026-12-03 12:55 CET.
    private val json = javaClass.getResource("/pilgramgasse.json")!!.readText()
    private val diva = "60201018"

    @Test fun lineOptionsListEachLineWithItsDirections() {
        val opts = lineOptions(json, diva, "Pilgramgasse").associateBy { it.line }
        assertEquals(listOf("H" to "Heiligenstadt", "R" to "Hütteldorf"), opts.getValue("U4").dirs)
        assertEquals("ptMetro", opts.getValue("U4").type)
        // 12A serves two platforms in one direction: listed once
        assertEquals(listOf("R" to "Schmelz, Gablenzgasse"), opts.getValue("12A").dirs)
        assertTrue(lineOptions(json, "999", "x").isEmpty())
    }

    @Test fun departuresMergePlatformsSortAndKeepDirectionOrder() {
        val e = Entry(diva, "Pilgramgasse", "12A", "ptBusCity", listOf("R" to "Schmelz"))
        val d = departures(lines(json), e).single()
        assertEquals(14, d.departures.size) // 7 per platform
        assertEquals(d.departures.sortedBy { it.at }, d.departures)

        val both = departures(lines(json), e.copy(line = "U4", dirs = listOf("R" to "Hütteldorf", "H" to "Heiligenstadt")))
        assertEquals(listOf("Hütteldorf", "Heiligenstadt"), both.map { it.towards })
        assertTrue(both.all { it.departures.isNotEmpty() && it.departures.first().realtime })
    }

    @Test fun missingLineGivesEmptyDirection() {
        val d = departures(lines(json), Entry(diva, "Pilgramgasse", "43", "ptTram", listOf("H" to "Neuwaldegg")))
        assertEquals(listOf(DirTimes("Neuwaldegg", emptyList())), d)
    }

    @Test fun upcomingDropsGoneDeparturesAndCountsDownInWholeMinutes() {
        val now = 1_000_000_000L
        val d = DirTimes("x", listOf(-60_000L, -10_000L, 59_000L, 125_000L, 300_000L, 900_000L).map { Departure(now + it, true) })
        val up = upcoming(d, now)
        assertEquals(listOf(0, 0, 2), up.map { minutes(it.at, now) })
    }

    @Test fun entriesRoundTrip() {
        val es = listOf(Entry(diva, "Pilgramgasse", "U4", "ptMetro", listOf("H" to "Heiligenstadt", "R" to "Hütteldorf")))
        assertEquals(es, entriesFromJson(entriesToJson(es)))
        assertEquals(emptyList<Entry>(), entriesFromJson(null))
    }
}
