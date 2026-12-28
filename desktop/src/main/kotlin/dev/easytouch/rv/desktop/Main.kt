package dev.easytouch.rv.desktop

import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import org.jetbrains.skia.Image as SkiaImage

fun main() = application {
    val controller = DesktopController()
    controller.start()

    val iconPainter = runCatching {
        val stream = DesktopController::class.java.classLoader.getResourceAsStream("icons/app_icon.png")
        stream?.use { BitmapPainter(SkiaImage.makeFromEncoded(it.readBytes()).toComposeImageBitmap()) }
    }.getOrNull()

    Window(
        onCloseRequest = {
            controller.shutdown()
            exitApplication()
        },
        title = "EasyTouch Open",
        icon = iconPainter,
        state = rememberWindowState(size = DpSize(1180.dp, 780.dp)),
    ) {
        DesktopEasyTouchApp(controller)
    }
}
