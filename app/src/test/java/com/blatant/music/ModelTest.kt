package com.blatant.music

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelTest {
    @Test
    fun artistReadsSearchFields() {
        val a = Artist.from(
            JSONObject()
                .put("id", 7)
                .put("name", "Singer")
                .put("picUrl", "https://p1.music.126.net/a.jpg")
                .put("albumSize", 3)
                .put("musicSize", 40),
        )

        assertEquals(7L, a.id)
        assertEquals("Singer", a.name)
        assertEquals("https://p1.music.126.net/a.jpg", a.cover)
        assertEquals(3, a.albumSize)
        assertEquals(40, a.musicSize)
    }

    @Test
    fun artistFallsBackToImg1v1Url() {
        val a = Artist.from(
            JSONObject()
                .put("id", 7)
                .put("name", "Singer")
                .put("img1v1Url", "https://p1.music.126.net/b.jpg"),
        )

        assertEquals("https://p1.music.126.net/b.jpg", a.cover)
        assertEquals(0, a.albumSize)
        assertEquals(0, a.musicSize)
    }

    @Test
    fun artistListSkipsMissingIds() {
        val list = Artist.list(
            JSONArray()
                .put(JSONObject().put("id", 0).put("name", "none"))
                .put(JSONObject().put("id", 2).put("name", "kept")),
        )

        assertEquals(1, list.size)
        assertEquals(2L, list[0].id)
        assertTrue(Artist.list(null).isEmpty())
    }

    @Test
    fun albumReadsArtistObject() {
        val album = Album.from(
            JSONObject()
                .put("id", 10)
                .put("name", "Album")
                .put("picUrl", "https://p1.music.126.net/c.jpg")
                .put("artist", JSONObject().put("id", 7).put("name", "Singer"))
                .put("size", 12)
                .put("publishTime", 123456789L),
        )

        assertEquals(10L, album.id)
        assertEquals("Album", album.name)
        assertEquals("https://p1.music.126.net/c.jpg", album.cover)
        assertEquals("Singer", album.artist)
        assertEquals(7L, album.artistId)
        assertEquals(12, album.count)
        assertEquals(123456789L, album.publishTime)
    }

    @Test
    fun albumFallsBackToArtistsArrayAndTrackCount() {
        val album = Album.from(
            JSONObject()
                .put("id", 10)
                .put("name", "Album")
                .put("blurPicUrl", "https://p1.music.126.net/d.jpg")
                .put("artists", JSONArray().put(JSONObject().put("id", 8).put("name", "Band")))
                .put("trackCount", 5),
        )

        assertEquals("https://p1.music.126.net/d.jpg", album.cover)
        assertEquals("Band", album.artist)
        assertEquals(8L, album.artistId)
        assertEquals(5, album.count)
        assertEquals(0L, album.publishTime)
    }

    @Test
    fun albumListSkipsMissingIds() {
        val list = Album.list(
            JSONArray()
                .put(JSONObject().put("id", 0).put("name", "none"))
                .put(JSONObject().put("id", 3).put("name", "kept")),
        )

        assertEquals(1, list.size)
        assertEquals(3L, list[0].id)
        assertTrue(Album.list(null).isEmpty())
    }

    @Test
    fun songArtistsStillUseDefaults() {
        val song = Song.from(
            JSONObject()
                .put("id", 1)
                .put("name", "Song")
                .put("ar", JSONArray().put(JSONObject().put("id", 2).put("name", "Singer")))
                .put("al", JSONObject().put("id", 3).put("name", "Album"))
                .put("dt", 1000),
        )

        assertEquals(2L, song.artists[0].id)
        assertEquals("Singer", song.artists[0].name)
        assertNull(song.artists[0].cover)
        assertEquals(0, song.artists[0].albumSize)
    }
}
