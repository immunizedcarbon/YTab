package de.ytab.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import java.util.Locale

internal val VideoCorner = 8.dp
internal val VideoThumbnailShape = RoundedCornerShape(VideoCorner)

val Brand: Color
    @Composable
    get() =
        if (MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xff992722) else Accent
val Accent = Color(0xffe53935)

@Composable
fun YTabTheme(theme: String, content: @Composable () -> Unit) {
    val black = theme == "black_theme"
    val night = black || theme == "dark_theme" || theme != "light_theme" && isSystemInDarkTheme()
    val base = if (black) Color.Black else Color(0xff222222)
    MaterialTheme(
        colorScheme =
            if (night)
                darkColorScheme(
                    primary = Color(0xffff6262),
                    background = base,
                    surface = base,
                    onBackground = Color.White,
                    onSurface = Color.White,
                    onSurfaceVariant = Color(0xffbdbdbd),
                    outlineVariant = Color(0x1fffffff),
                    surfaceContainer = if (black) Color.Black else Color(0xff313131),
                    surfaceContainerHigh = if (black) Color.Black else Color(0xff313131),
                    surfaceContainerHighest = if (black) Color.Black else Color(0xff383838),
                    surfaceTint = Color.Transparent,
                    secondary = Color(0xffff6262),
                    surfaceContainerLow = if (black) Color(0xff151515) else Color(0xff292929),
                    surfaceVariant = Color(0xff444444),
                    secondaryContainer = Color(0xff565656),
                    outline = Color(0xff999999),
                    onPrimary = Color.Black,
                )
            else
                lightColorScheme(
                    primary = Color(0xffbf2823),
                    background = Color(0xffeeeeee),
                    surface = Color(0xffeeeeee),
                    surfaceContainer = Color.White,
                    surfaceContainerHigh = Color.White,
                    surfaceContainerHighest = Color.White,
                    surfaceTint = Color.Transparent,
                    secondary = Color(0xffbf2823),
                    surfaceContainerLow = Color(0xfff8f8f8),
                    surfaceVariant = Color(0xffdddddd),
                    onSurfaceVariant = Color(0xff505050),
                    outlineVariant = Color(0x1f000000),
                    secondaryContainer = Color(0xffe1e1e1),
                    onPrimary = Color.White,
                ),
        content = {
            Surface(
                color = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.onBackground,
                content = content,
            )
        },
    )
}

fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600)
        String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}
