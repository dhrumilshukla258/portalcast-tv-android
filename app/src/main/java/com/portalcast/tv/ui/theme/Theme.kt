package com.portalcast.tv.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme

/**
 * The looks a viewer can pick, the same three as the web app (webui src/themes/theme.ts), saved
 * with the account as `preferences.theme` so the choice follows them to every device. On the TV
 * a theme is its colours and its focus; the layout stays the TV's own.
 */
enum class ThemeId(val key: String, val label: String, val description: String) {
    Classic("classic", "Classic", "Navy and blue, the original look."),
    Minimal("minimal", "Minimal", "Black and white, Apple TV style."),
    Console("console", "Console", "Midnight blue with an ice-blue focus ring.");

    companion object {
        fun of(key: String?): ThemeId? = entries.firstOrNull { it.key == key }
    }
}

/** One theme's colours (values from the webui's theme stylesheets). */
@Immutable
data class Palette(
    val background: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val primary: Color,
    val onPrimary: Color,
    /** An unfocused primary button: still reads as the main action. */
    val primaryIdle: Color,
    val secondary: Color,
    val text: Color,
    val textMuted: Color,
    val error: Color,
    val focus: Color,
    val glassScrim: Color,
    /** The side panel's fill, top to bottom (it ends in [background]). */
    val panelTop: Color,
    val panelMid: Color,
)

private val ClassicPalette = Palette(
    background = Color(0xFF05080F),     // design-system.md: background (black with a blue cast)
    surface = Color(0xFF121A2B),
    surfaceVariant = Color(0xFF1E293B),
    primary = Color(0xFF38BDF8),        // sky-400
    onPrimary = Color(0xFF082F49),
    primaryIdle = Color(0xFF0369A1),    // sky-700
    secondary = Color(0xFFA78BFA),      // violet-400
    text = Color(0xFFF1F5F9),
    textMuted = Color(0xFF94A3B8),
    error = Color(0xFFF87171),
    focus = Color(0xFFFFFFFF),
    glassScrim = Color(0xB30A0F1C),     // background 70 %, behind dialogs/panels
    panelTop = Color(0xFF111A2D),
    panelMid = Color(0xFF0A1120),
)

// Apple's dark greys, white as the accent: a focused button turns white with black text.
private val MinimalPalette = Palette(
    background = Color(0xFF000000),
    surface = Color(0xFF1C1C1E),
    surfaceVariant = Color(0xFF2C2C2E),
    primary = Color(0xFFF5F5F7),
    onPrimary = Color(0xFF000000),
    primaryIdle = Color(0xFF3A3A3C),
    secondary = Color(0xFF8E8E93),
    text = Color(0xFFFFFFFF),
    textMuted = Color(0xFFA1A1A6),
    error = Color(0xFFFF453A),
    focus = Color(0xFFFFFFFF),
    glassScrim = Color(0xB3000000),
    panelTop = Color(0xFF1C1C1E),
    panelMid = Color(0xFF0E0E0F),
)

private val ConsolePalette = Palette(
    background = Color(0xFF071121),
    surface = Color(0xFF101C30),
    surfaceVariant = Color(0xFF14243C),
    primary = Color(0xFF90CAFF),
    onPrimary = Color(0xFF08172B),
    primaryIdle = Color(0xFF203452),
    secondary = Color(0xFFB4DDFF),
    text = Color(0xFFF4F7FF),
    textMuted = Color(0xFFAFBED4),
    error = Color(0xFFF87171),
    focus = Color(0xFFB4DDFF),
    glassScrim = Color(0xB3071121),
    panelTop = Color(0xFF14243C),
    panelMid = Color(0xFF0B1729),
)

fun paletteOf(id: ThemeId): Palette = when (id) {
    ThemeId.Classic -> ClassicPalette
    ThemeId.Minimal -> MinimalPalette
    ThemeId.Console -> ConsolePalette
}

/**
 * The colours every screen draws with. Each one reads the current theme from a snapshot state,
 * so a screen that drew a colour is drawn again when the theme changes (rare) and at no other
 * time; nothing per frame. Set the theme with [use].
 */
object AppColors {
    var theme by mutableStateOf(ThemeId.Classic)
        private set
    private var p by mutableStateOf(ClassicPalette)

    fun use(id: ThemeId) {
        if (id == theme) return
        theme = id
        p = paletteOf(id)
    }

    val Background get() = p.background
    val Surface get() = p.surface
    val SurfaceVariant get() = p.surfaceVariant
    val Primary get() = p.primary
    val OnPrimary get() = p.onPrimary
    val PrimaryIdle get() = p.primaryIdle
    val Secondary get() = p.secondary
    val Text get() = p.text
    val TextMuted get() = p.textMuted
    val Error get() = p.error
    val Focus get() = p.focus
    val GlassScrim get() = p.glassScrim
    val PanelTop get() = p.panelTop
    val PanelMid get() = p.panelMid

    val Rating = Color(0xFFFBBF24)      // the star before a rating, every theme

    // Glass, matching the webui's panels (bg-white/10, border-white/10, rounded-xl/2xl).
    // No live blur: RenderEffect needs API 31 and blur is costly on TV GPUs; translucent fill
    // over the dimmed backdrop plus a thin light border reads the same at no cost.
    val GlassFill = Color(0x14FFFFFF)          // white 8 %
    val GlassFillFocused = Color(0x2EFFFFFF)   // white 18 %
    val GlassBorder = Color(0x1AFFFFFF)        // white 10 %
}

@Composable
fun PortalcastTheme(content: @Composable () -> Unit) {
    val palette = paletteOf(AppColors.theme)
    val scheme = remember(palette) {
        darkColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            secondary = palette.secondary,
            background = palette.background,
            onBackground = palette.text,
            surface = palette.surface,
            onSurface = palette.text,
            surfaceVariant = palette.surfaceVariant,
            onSurfaceVariant = palette.textMuted,
            error = palette.error,
            border = palette.focus,
        )
    }
    MaterialTheme(colorScheme = scheme) {
        Box(Modifier.fillMaxSize().background(palette.background)) {
            content()
        }
    }
}
