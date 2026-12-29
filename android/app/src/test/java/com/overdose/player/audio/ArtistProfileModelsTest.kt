package com.overdose.player.audio

import org.junit.Assert.*
import org.junit.Test

class ArtistProfileModelsTest {
    private data class StubTrack(
        val key: String,
        val artist: String,
        val title: String,
        val album: String = "",
        val year: Int = 2024
    )

    @Test fun groupsMultiArtistFeaturesAndPreservesCommaNames() {
        val tracks = listOf(
            StubTrack("1", "OG Buda feat. MAYOT", "Track A", "Album 1"),
            StubTrack("2", "og buda", "Track B", "Album 1"),
            StubTrack("3", "OG Buda", "Track C", "Album 2"),
            StubTrack("4", "Tyler, The Creator", "EARFQUAKE", "IGOR")
        )
        val grouped = groupItemsByArtist(tracks, { it.artist }, { it.key })
        assertTrue(grouped.containsKey("OG Buda"))
        assertEquals(3, grouped["OG Buda"]?.size)
        assertEquals(1, grouped["MAYOT"]?.size)
        assertTrue(grouped.containsKey("Tyler, The Creator"))
        assertEquals(1, grouped["Tyler, The Creator"]?.size)
    }

    @Test fun sortsArtistAlbumsNewestFirst() {
        val tracks = listOf(
            StubTrack("1", "Artist", "Old 1", "Older", 2020),
            StubTrack("2", "Artist", "New 1", "Newer", 2025),
            StubTrack("3", "Artist", "Single", "", 2026)
        )
        val albums = groupItemsByAlbum(tracks, { it.album }, { it.year })
        assertEquals(listOf("Newer", "Older"), albums.map { it.first })
    }

    @Test fun aggregatesCachedRztRatingsAndFindsBestRelease() {
        val releases = listOf(
            Triple("Artist", "Album One", false),
            Triple("Artist", "Song One", true),
            Triple("Artist", "Song Two", true)
        )
        val scores = mapOf(
            rztReleaseLookupKey("Artist", "Album One", false) to Triple(84, 80, 82),
            rztReleaseLookupKey("Artist", "Song One", true) to Triple(72, 70, null)
        )

        val summary = aggregateArtistScores(releases) { artist, title, isTrack ->
            scores[rztReleaseLookupKey(artist, title, isTrack)]
        }
        assertEquals(2, summary.ratedCount)
        assertEquals(3, summary.totalReleases)
        assertEquals(78, summary.avgReviewed)
        assertEquals(75, summary.avgUnreviewed)
        assertEquals(82, summary.avgFounder)
        assertEquals("Album One", summary.bestTitle)
        assertEquals(84, summary.bestScore)
        assertFalse(summary.bestIsTrack)
    }

    @Test fun validatesRztArtistUrls() {
        assertTrue(validArtistUrl("https://risazatvorchestvo.com/author/saluki"))
        assertTrue(validArtistUrl("https://www.risazatvorchestvo.com/artist/og-buda"))
        assertFalse(validArtistUrl("https://risazatvorchestvo.com/album/wild-east"))
        assertFalse(validArtistUrl("https://risazatvorchestvo.com/"))
        assertFalse(validArtistUrl("http://risazatvorchestvo.com/author/saluki"))
        assertFalse(validArtistUrl("https://evil.example/author/saluki"))
    }
}
