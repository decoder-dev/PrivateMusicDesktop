package com.dec.privatemusic.desktop

import com.dec.privatemusic.player.DemoPlayerApi
import com.dec.privatemusic.player.Track
import java.awt.EventQueue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Robot
import java.awt.event.KeyEvent
import java.awt.event.WindowEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import javax.swing.JFrame
import kotlin.concurrent.thread
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/** Run with -Dpm.desktop.windowSmoke=1 under a real/virtual X display. No network or audio required. */
class DesktopWindowTest {
    @Test(timeout = 90_000) fun shippedWindowRespondsToKeyboardAndReflectsTheNewTrackAndPauseState() {
        assumeTrue(System.getProperty("pm.desktop.windowSmoke") == "1")
        assertTrue(System.getProperty("os.name").startsWith("Linux") && !GraphicsEnvironment.isHeadless(),
            "An explicitly requested Linux window smoke requires a usable X display.")
        val oldDemo = System.getProperty("pm.compose.demo")
        System.setProperty("pm.compose.demo", "1")
        val fake = DemoPlayerApi()
        val fixtures = listOf("Fixture A", "Fixture B").mapIndexed { i, label ->
            Track(i.toLong() + 1, 0, label, "Local QA", duration = 60)
        }
        runBlocking { fake.playTracks(fixtures, 0) }
        val checked = CompletableFuture<Unit>()
        thread(isDaemon = true, name = "desktop-window-smoke") {
            try {
                waitFor { edt { frame()?.title?.contains("Fixture A") == true && frame()?.jMenuBar != null } }
                val robot = Robot().apply { autoDelay = 35 }
                edt { frame()!!.apply { toFront(); requestFocus() } }
                // A bare letter must reach the text field rather than act as a transport shortcut.
                robot.keyPress(KeyEvent.VK_N); robot.keyRelease(KeyEvent.VK_N); robot.waitForIdle()
                edt { assertTrue(frame()!!.title.contains("Fixture A")) }
                fun shortcut(key: Int) {
                    robot.keyPress(KeyEvent.VK_CONTROL); robot.keyPress(KeyEvent.VK_SHIFT)
                    robot.keyPress(key); robot.keyRelease(key)
                    robot.keyRelease(KeyEvent.VK_SHIFT); robot.keyRelease(KeyEvent.VK_CONTROL)
                    robot.waitForIdle()
                }
                shortcut(KeyEvent.VK_N)
                waitFor { edt { frame()?.title?.contains("Fixture B") == true } }
                edt { assertEquals(false, frame()!!.jMenuBar.getMenu(0).getItem(1).isEnabled) }
                shortcut(KeyEvent.VK_P)
                waitFor { edt { frame()?.title?.contains("Пауза") == true } }
                shortcut(KeyEvent.VK_B)
                waitFor { edt { frame()?.title?.contains("Fixture A") == true } }
                checked.complete(Unit)
            } catch (failure: Throwable) {
                checked.completeExceptionally(failure)
            } finally {
                EventQueue.invokeLater { frame()?.let { it.dispatchEvent(WindowEvent(it, WindowEvent.WINDOW_CLOSING)) } }
            }
        }
        try {
            launchDesktop({ fake }, exitOnClose = false)
            checked.get(5, SECONDS)
            println("DESKTOP_WINDOW_SMOKE_OK: next, pause, previous, title, clean window close")
        } finally {
            if (oldDemo == null) System.clearProperty("pm.compose.demo") else System.setProperty("pm.compose.demo", oldDemo)
        }
    }

    private fun frame() = Frame.getFrames().filterIsInstance<JFrame>().firstOrNull {
        it.isShowing && it.title.contains(APP_TITLE)
    }

    private fun waitFor(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + SECONDS.toNanos(20)
        while (!predicate()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for the displayed player state" }
            Thread.sleep(35)
        }
    }

    private fun <T> edt(block: () -> T): T = FutureTask(block).let {
        EventQueue.invokeAndWait(it)
        it.get()
    }
}
