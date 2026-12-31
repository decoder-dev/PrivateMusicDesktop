package com.dec.privatemusic.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.setContent
import java.awt.EventQueue
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JMenuBar
import javax.swing.KeyStroke
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** Actual Swing menu and action listeners from the shipped Compose window; no X/Wayland display required. */
class DesktopMenuTest {
    @Test fun platformAcceleratorsAndEnabledCommandsMatchTheDisplayedQueue() = EventQueue.invokeAndWait {
        for (mac in listOf(false, true)) {
            for ((hasTrack, canNext) in listOf(false to false, true to false, true to true)) {
                val calls = mutableListOf<MediaCommand>()
                val recomposer = Recomposer(EmptyCoroutineContext)
                val bar = JMenuBar()
                val composition = bar.setContent(recomposer) {
                    CompositionLocalProvider(LocalDensity provides Density(1f), LocalLayoutDirection provides LayoutDirection.Ltr) {
                        DesktopPlaybackMenu({ DesktopPlayback(hasTrack = hasTrack, canNext = canNext) }, mac) { calls.add(it) }
                    }
                }
                try {
                    val menu = bar.getMenu(0)
                    assertEquals("Воспроизведение", menu.text)
                    val modifiers = InputEvent.SHIFT_DOWN_MASK or (if (mac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK)
                    val commands = listOf(MediaCommand.Toggle, MediaCommand.Next, MediaCommand.Previous)
                    val enabled = listOf(hasTrack, canNext, hasTrack)
                    val keys = listOf(KeyEvent.VK_P, KeyEvent.VK_N, KeyEvent.VK_B)
                    for (i in commands.indices) {
                        val item = menu.getItem(i)
                        assertEquals(KeyStroke.getKeyStroke(keys[i], modifiers), item.accelerator)
                        assertEquals(enabled[i], item.isEnabled)
                        item.doClick(0)
                    }
                    assertEquals(commands.filterIndexed { index, _ -> enabled[index] }, calls)
                } finally {
                    composition.dispose()
                    recomposer.cancel()
                }
            }
        }
    }
}
