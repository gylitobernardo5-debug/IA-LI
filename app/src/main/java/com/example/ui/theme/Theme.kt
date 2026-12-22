package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val NeonDarkColors = darkColorScheme(
    primary = NeonGreen,
    onPrimary = OnNeonGreen,
    primaryContainer = NeonGreenContainer,
    onPrimaryContainer = OnNeonGreenContainer,
    secondary = CoolMintSecondary,
    onSecondary = OnSecondaryDark,
    secondaryContainer = SecondaryContainerDark,
    onSecondaryContainer = OnSecondaryContainerDark,
    tertiary = WarningAmber,
    onTertiary = OnWarningDark,
    tertiaryContainer = WarningContainerDark,
    onTertiaryContainer = OnWarningContainerDark,
    background = DeepBlack,
    onBackground = TextPrimaryWhite,
    surface = CardDarkGreen,
    onSurface = TextPrimaryWhite,
    surfaceVariant = SurfaceElevatedGreen,
    onSurfaceVariant = TextSecondaryGray,
    outline = BorderActiveGreen,
    outlineVariant = HairlineDarkGreen,
    error = AlertRed,
    onError = OnAlertDark,
    errorContainer = AlertContainerDark,
    onErrorContainer = OnAlertContainerDark
)

private val IaIiShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(14.dp)
)

@Composable
fun IaIiTheme(
    @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = NeonDarkColors,
        typography = Typography,
        shapes = IaIiShapes,
        content = content
    )
}
