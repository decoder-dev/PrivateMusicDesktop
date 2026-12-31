package com.dec.privatemusic.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.*

class LocalAudioMetadataTest {
    private val track = Track(41, 0, "Original", "", duration = 1)
    private val remote = track.copy(owner_id = 7)
    private val fixture = OfflineTrack(track, "fixture.wav", 123, 700)
    private val wire = Json { encodeDefaults = true }

    private class RecordingTransport(val respond: (JsonObject) -> JsonElement) : RustTransport {
        val history = mutableListOf<JsonObject>()
        override fun command(raw: String): String {
            val request = Json.parseToJsonElement(raw).jsonObject
            history += request
            return respond(request).toString()
        }
        override fun poll(): String? = null
        override fun free() = Unit
    }

    @Test
    fun editorValidatesLabelsAndConfirmStateUsingNativeUnicodeLimits() {
        val original = LocalAudioLabels(track)
        val edited = original.copy(title = " Изменено ")
        assertNull(edited.validationError())
        assertFalse(original.copy(title = " Original ").canSave(track, true, false))
        assertTrue(edited.canSave(track, true, false))
        assertFalse(edited.canSave(remote, true, false))
        assertFalse(edited.canSave(track, false, false))
        assertFalse(edited.canSave(track, true, true))
        assertNull(original.copy(artist = "🎧".repeat(500)).validationError()) // 2,000 UTF-8 bytes.
        for (invalid in listOf(
            original.copy(title = "   "), original.copy(artist = "one\ntwo"),
            original.copy(album = "x\u0085y"), original.copy(album = "a".repeat(501)),
            original.copy(artist = "🎧".repeat(501)), original.copy(artist = " " + "🎧".repeat(500)),
            original.copy(title = "x\uD800y"), original.copy(artist = "\uDC00"),
        )) {
            assertNotNull(invalid.validationError())
            assertFalse(invalid.canSave(track, true, false))
        }
    }

    @Test
    fun editEncodesOnlyLocalLabelsAndKeepsTheTypedNativeIdentityAndFacts() {
        var current = fixture
        val transport = RecordingTransport { request ->
            when (request["command"]!!.jsonPrimitive.content) {
                "local_audio" -> wire.encodeToJsonElement(listOf(current))
                "download_details" -> Json.parseToJsonElement("""{"format":"WAV","bytes":123,"added":700,"available":true}""")
                "edit_local_audio_metadata" -> {
                    assertEquals(setOf("command", "track_id", "title", "artist", "album"), request.keys)
                    assertEquals(track.key, request["track_id"]!!.jsonPrimitive.content)
                    val changed = current.track.copy(title = request["title"]!!.jsonPrimitive.content,
                        artist = request["artist"]!!.jsonPrimitive.content, album_title = request["album"]!!.jsonPrimitive.contentOrNull)
                    current = current.copy(track = changed)
                    wire.encodeToJsonElement(current)
                }
                else -> error("Unexpected command: ${request["command"]}")
            }
        }
        val api = RustPlayerApi(transport)
        try {
            assertEquals(fixture, api.localAudio().single())
            assertEquals(DownloadDetails("WAV", 123, 700, true), api.downloadDetails(track.key))
            val first = api.editLocalAudioMetadata(track.key, LocalAudioLabels(" Track ", " Автор ", " Сборник "))
            assertEquals(fixture.copy(track = track.copy(title = "Track", artist = "Автор", album_title = "Сборник")), first)
            val second = api.editLocalAudioMetadata(track.key, LocalAudioLabels("Track", "Автор", "  "))
            assertEquals(JsonNull, transport.history.last()["album"])
            assertEquals(first.copy(track = first.track.copy(album_title = null)), second)
            assertEquals(second, api.localAudio().single())
            assertEquals(listOf("local_audio", "download_details", "edit_local_audio_metadata", "edit_local_audio_metadata", "local_audio"),
                transport.history.map { it["command"]!!.jsonPrimitive.content })
        } finally { api.close() }
    }

    @Test
    fun invalidEditsProduceNoCommandAndFailedSaveIsNotPresentedAsSuccess() {
        val transport = RecordingTransport { request ->
            when (request["command"]!!.jsonPrimitive.content) {
                "edit_local_audio_metadata" -> Json.parseToJsonElement("""{"kind":"unavailable","error":"Копия недоступна"}""")
                "download_details" -> JsonNull
                else -> error("Unexpected command")
            }
        }
        val api = RustPlayerApi(transport)
        try {
            for (id in listOf(remote.key, "0_0", "0_-1", "0_+41", "0_041", "garbage")) {
                assertEquals("invalid", assertFailsWith<PlayerException> { api.editLocalAudioMetadata(id, LocalAudioLabels(track)) }.kind)
            }
            assertEquals("invalid", assertFailsWith<PlayerException> { api.editLocalAudioMetadata(track.key, LocalAudioLabels("")) }.kind)
            assertTrue(transport.history.isEmpty())
            assertNull(api.downloadDetails(track.key))
            assertEquals("unavailable", assertFailsWith<PlayerException> { api.editLocalAudioMetadata(track.key, LocalAudioLabels("Edit")) }.kind)
            assertEquals(2, transport.history.size)
        } finally { api.close() }
        val mismatch = RustPlayerApi(RecordingTransport { wire.encodeToJsonElement(fixture.copy(track = remote)) })
        try {
            assertEquals("format", assertFailsWith<PlayerException> { mismatch.editLocalAudioMetadata(track.key, LocalAudioLabels("Edit")) }.kind)
        } finally { mismatch.close() }
    }

    @Test
    fun demoCannotInventImportedFilesOrFormatInformation() {
        val api = DemoCatalogApi()
        assertTrue(api.localAudio().isEmpty())
        assertNull(api.downloadDetails(track.key))
        assertEquals("unavailable", assertFailsWith<PlayerException> { api.editLocalAudioMetadata(track.key, LocalAudioLabels("Edit")) }.kind)
    }
}
