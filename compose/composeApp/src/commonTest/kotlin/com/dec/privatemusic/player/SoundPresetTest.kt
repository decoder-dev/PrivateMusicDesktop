package com.dec.privatemusic.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class SoundPresetTest {
    @Test fun demoPortablePresetPreservesOnlySoundControls() {
        val api = DemoPlayerApi()
        api.setEqualizer(List(10) { 2f })
        api.setNormalization(true)
        api.setAudioProcessing(AudioProcessing(preamp = -2f, compression = true))
        api.setOutputDevice("Local route")
        api.saveSoundPreset("  Вечер  ")
        val id = api.soundPresets().single().id
        assertFailsWith<PlayerException> { api.saveSoundPreset("вечер") }
        api.setEqualizer(null)
        api.setPlaybackPreferences(highQuality = false)
        api.setOutputDevice("Other route")
        api.applySoundPreset(id)
        assertEquals(List(10) { 2f }, api.equalizer())
        assertEquals(false, api.audioPreferences().high_quality)
        assertEquals("Other route", api.audioPreferences().output_device)
        assertTrue(api.audioPreferences().normalization)
        val exported = api.exportSoundPreset(id)
        assertFalse(exported.contains("Other route"))
        assertFalse(exported.contains("high_quality"))
        api.deleteSoundPreset(id)
        api.importSoundPreset(exported)
        assertTrue(api.soundPresets().single().id > id)
        assertFailsWith<PlayerException> { api.applySoundPreset(id) }
        assertFailsWith<PlayerException> { api.importSoundPreset(exported.replace("\"version\":1", "\"version\":2")) }
    }

    @Test fun presetSaveIsOrderedAfterPendingEqualizerChangeAndErrorsAreVisible() = runTest {
        val api = DemoPlayerApi()
        val vm = PlayerViewModel(api, backgroundScope)
        vm.start()
        vm.setEqualizer(List(10) { 4f })
        vm.saveSoundPreset("Тест")
        runCurrent()
        assertEquals(List(10) { 4f }, vm.soundPresetPage.value.items.single().settings.equalizer)
        assertTrue(vm.soundPresetPage.value.loaded)
        vm.saveSoundPreset("Тест")
        runCurrent()
        assertEquals(1, vm.soundPresetPage.value.items.size)
        assertNotNull(vm.soundPresetPage.value.error)
        assertFalse(vm.soundPresetBusy.value)
        vm.close()
    }
}
