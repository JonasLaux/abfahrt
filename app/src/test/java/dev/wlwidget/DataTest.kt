package dev.wlwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DataTest {
    // Real monitor reply for Pilgramgasse, captured 2026-12-03 12:55 CET.
    private val json = javaClass.getResource("/pilgramgasse.json")!!.readText()
    private val diva = "60201018"

    @Test fun lineOptionsListEachLineWithItsDirections() {
        val opts = lineOptions(lines(json), diva, "Pilgramgasse").associateBy { it.line }
        assertEquals(listOf("H" to "Heiligenstadt", "R" to "Hütteldorf"), opts.getValue("U4").dirs)
        assertEquals("ptMetro", opts.getValue("U4").type)
        // 12A serves two platforms in one direction: listed once
        assertEquals(listOf("R" to "Schmelz, Gablenzgasse"), opts.getValue("12A").dirs)
        assertTrue(lineOptions(lines(json), "999", "x").isEmpty())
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

    @Test fun compactRowsKeepLineOrderAndChooseTheSoonestDirectionWhenOnlyOneFits() {
        val now = 1_000_000L
        val metro = Entry(diva, "Pilgramgasse", "U4", "ptMetro", listOf("H" to "Heiligenstadt", "R" to "Hütteldorf"))
        val bus = Entry(diva, "Pilgramgasse", "12A", "ptBusCity", listOf("R" to "Schmelz"))
        val north = DirTimes("Heiligenstadt", listOf(Departure(now - 60_000, true), Departure(now + 120_000, true)))
        val west = DirTimes("Hütteldorf", listOf(Departure(now + 60_000, true)))
        val busTime = DirTimes("Schmelz", listOf(Departure(now, true)))
        val group = listOf(metro, bus)
        val times = mapOf(metro to listOf(north, west), bus to listOf(busTime))

        assertEquals(listOf(metro to west), compactRows(group, times, 1, now))
        assertEquals(listOf(metro to north, metro to west), compactRows(group, times, 2, now))
        assertEquals(listOf(metro to north, metro to west, bus to busTime), compactRows(group, times, 3, now))
        assertEquals(listOf(metro to north), compactRows(group, times, 1, now + 91_000))
    }

    @Test fun upcomingDropsGoneDeparturesAndCountsDownInWholeMinutes() {
        val now = 1_000_000_000L
        val d = DirTimes("x", listOf(-60_000L, -10_000L, 59_000L, 125_000L, 300_000L, 900_000L).map { Departure(now + it, true) })
        val up = upcoming(d, now)
        assertEquals(listOf(0, 0, 2), up.map { minutes(it.at, now) })
    }

    @Test fun sameSnapshotCountsDownAndPromotesTheFollowingTrain() {
        val now = 1_000_000_000L
        val first = Departure(now + 242_000, true)
        val second = Departure(now + 608_000, false)
        val d = DirTimes("x", listOf(first, second))
        assertEquals(4, minutes(first.at, now))
        val change = nextChange(upcoming(d, now), now)!!
        assertEquals(now + 2_001, change)
        assertEquals(4, minutes(first.at, change - 1))
        assertEquals(3, minutes(first.at, change))
        assertEquals(2, minutes(first.at, change + 60_000))
        assertEquals(1, minutes(first.at, first.at - 60_000))
        assertEquals(first.at - 59_999, nextChange(listOf(first), first.at - 60_000))
        assertEquals(0, minutes(first.at, first.at - 59_999))
        assertEquals(first.at + 30_001, nextChange(listOf(first), first.at - 59_999))
        assertEquals(first, upcoming(d, first.at + 30_000).first())
        assertEquals(listOf(second), upcoming(d, first.at + 30_001))
        assertEquals(null, nextChange(upcoming(d, second.at + 30_001), second.at + 30_001))
    }

    @Test fun minuteLabelsChangeAtTheirOwnBoundaries() {
        val now = 1_000_000_000L
        val up = listOf(120_000L, 305_000L, 420_000L).map { Departure(now + it, true) }
        assertEquals(now + 1, nextChange(up, now))
        assertEquals(now + 5_001, nextChange(up, now + 1))
        assertEquals(now + 60_001, nextChange(up, now + 5_001))
        assertEquals(now + 30_001, nextChange(listOf(Departure(now, true), Departure(now + 1_000, true)), now))
    }

    @Test fun tapCooldownIsIndependentOfTheRequestWindow() {
        val tap = 12_345L
        assertEquals(0L, remainingMs(-1, 200, 10_000))
        assertEquals(10_000L, remainingMs(tap, tap, 10_000))
        assertEquals(1L, remainingMs(tap, tap + 9_999, 10_000))
        assertEquals(0L, remainingMs(tap, tap + 10_000, 10_000))
        assertEquals(5_000L, remainingMs(tap, tap + 10_000, 15_000))
        assertEquals(0L, remainingMs(tap, tap + 15_000, 15_000))
        assertEquals(0L, remainingMs(tap, 1_000, 10_000)) // reboot
    }

    @Test fun nearestStationPicksClosestKnownStop() {
        val es = listOf(Entry("1", "A", "42", "ptTram", emptyList()), Entry("2", "B", "42", "ptTram", emptyList()),
            Entry("3", "No position", "42", "ptTram", emptyList()))
        val stops = listOf(Stop("1", "A", 48.20, 16.36), Stop("2", "B", 48.22, 16.34), Stop("9", "Not pinned", 48.219, 16.339))
        assertEquals("1", nearestStation(es, stops, 48.201, 16.361))
        assertEquals("2", nearestStation(es, stops, 48.219, 16.339))
        assertEquals(null, nearestStation(es, emptyList(), 48.2, 16.3))
    }

    @Test fun nearbyStopsAreClosestFirstAndWithinRange() {
        // ~0.001° of latitude is 111 m; 0.01° is 1.1 km, beyond range.
        val stops = listOf(Stop("far", "", 48.21, 16.36), Stop("b", "", 48.202, 16.36), Stop("a", "", 48.2005, 16.36),
            Stop("c", "", 48.2, 16.3655), Stop("d", "", 48.197, 16.36))
        assertEquals(listOf("a", "b", "d"), nearbyStops(stops, 48.2, 16.36).map { it.diva })
        assertEquals(emptyList<Stop>(), nearbyStops(stops, 47.0, 15.0))
    }

    @Test fun bundledStopsHavePositionsInVienna() {
        val rows = java.io.File("src/main/assets/stations.csv").readLines().map { it.split(';') }
        assertTrue(rows.size > 1000 && rows.all { it.size == 4 })
        // The source data places 3 Vienna stops in Lower Austria; they just never show as nearby.
        assertEquals(3, rows.count { it[2].toDouble() !in 47.9..48.4 || it[3].toDouble() !in 16.1..16.7 })
    }

    @Test fun entriesRoundTrip() {
        val es = listOf(Entry(diva, "Pilgramgasse", "U4", "ptMetro", listOf("H" to "Heiligenstadt", "R" to "Hütteldorf")))
        assertEquals(es, entriesFromJson(entriesToJson(es)))
        assertEquals(emptyList<Entry>(), entriesFromJson(null))
    }
}
