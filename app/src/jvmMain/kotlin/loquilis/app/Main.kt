package loquilis.app

import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.window.application
import java.awt.Taskbar
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import loquilis.views.Brand
import loquilis.views.Console
import loquilis.views.ConsoleWindow

/**
 * Opens the default library, or what the first argument names: a library file, a take folder (one recorded
 * session, `conversation.json` and `raw.jsonl.gz`), or `--sample` for the bundled take.
 *
 * Everything that touches the process (the Dock, AWT properties, the shutdown hook) is here, in the app. The
 * console itself ([Console], [ConsoleWindow]) touches none of it, so another app can embed it.
 */
fun main(args: Array<String>) {
    // Gradle passes this as true to what it starts, which keeps a Mac app out of the Dock and Cmd-Tab.
    // It has to change before AWT loads.
    System.setProperty("apple.awt.UIElement", "false")
    val icon = readAppIcon()
    showInDock(icon)
    val library = openArgument(args.firstOrNull())
    val console = Console(library.store, library.conversationId)
    // A hook, not a finally: application() ends the process itself when the window closes.
    Runtime.getRuntime().addShutdownHook(
        Thread {
            console.close()
            library.close()
        },
    )
    application {
        val mark = remember { BitmapPainter(icon.toComposeImageBitmap()) }
        val brand = remember { Brand("Loquilis", mark, AppVersion.about()) }
        ConsoleWindow(console.state, onCloseRequest = ::exitApplication, brand = brand)
    }
}

/** The shield. Its source is `app/loquilis-shield.svg`. */
private fun readAppIcon(): BufferedImage =
    checkNotNull(ClassLoader.getSystemResourceAsStream("app-icon.png")) { "app-icon.png is missing" }
        .use(ImageIO::read)

/** A Mac takes its Dock tile from here. The window's own icon only reaches Windows and Linux. */
private fun showInDock(icon: BufferedImage) {
    if (!Taskbar.isTaskbarSupported()) return
    val taskbar = Taskbar.getTaskbar()
    if (taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) taskbar.iconImage = icon
}
