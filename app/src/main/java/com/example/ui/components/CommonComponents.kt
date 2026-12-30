package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.GlassDarkBorder
import com.example.ui.theme.GlassDarkHighlight
import com.example.ui.theme.GlassDarkShadow
import com.example.ui.theme.GlassDarkSurface
import com.example.ui.theme.GlassDarkSurfaceStrong
import com.example.ui.theme.GlassLightBorder
import com.example.ui.theme.GlassLightHighlight
import com.example.ui.theme.GlassLightShadow
import com.example.ui.theme.GlassLightSurface
import com.example.ui.theme.GlassLightSurfaceStrong
import com.example.ui.theme.VelvetDarkTint
import com.example.ui.theme.VelvetLightTint

/**
 * Glass/Velvet surface token set. Light theme is subtler; dark theme is deeper.
 * All glass components read from this so intensity stays consistent app-wide.
 *
 * NOTE: dark/light detection follows [MaterialTheme], NOT the system setting,
 * so the app's default light theme also drives the glass look.
 */
private data class GlassTokens(
    val surface: Color,
    val surfaceStrong: Color,
    val border: Color,
    val highlight: Color,
    val shadow: Color,
    val velvetTint: Color
)

@Composable
private fun glassTokens(): GlassTokens {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return if (dark) {
        GlassTokens(
            surface = GlassDarkSurface,
            surfaceStrong = GlassDarkSurfaceStrong,
            border = GlassDarkBorder,
            highlight = GlassDarkHighlight,
            shadow = GlassDarkShadow,
            velvetTint = VelvetDarkTint
        )
    } else {
        GlassTokens(
            surface = GlassLightSurface,
            surfaceStrong = GlassLightSurfaceStrong,
            border = GlassLightBorder,
            highlight = GlassLightHighlight,
            shadow = GlassLightShadow,
            velvetTint = VelvetLightTint
        )
    }
}

@Composable
private fun isDarkTheme(): Boolean =
    MaterialTheme.colorScheme.background.luminance() < 0.5f

/**
 * A frosted-glass surface with soft velvet tint. Use as a container behind buttons or cards.
 * Light theme: lower alpha + soft shadow; Dark theme: deeper frosted layer.
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.medium,
    strong: Boolean = false,
    content: @Composable () -> Unit
) {
    val t = glassTokens()
    val base = if (strong) t.surfaceStrong else t.surface
    Box(
        modifier = modifier
            .shadow(
                elevation = if (isDarkTheme()) 8.dp else 4.dp,
                shape = shape,
                ambientColor = t.shadow,
                spotColor = t.shadow
            )
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        t.highlight,
                        base,
                        t.velvetTint
                    )
                )
            )
            .border(BorderStroke(1.dp, t.border), shape)
    ) {
        content()
    }
}

/**
 * Glass-styled [IconButton]. Wrap any icon button in the app to get the velvet-glass look
 * without touching each screen's layout logic.
 */
@Composable
fun GlassIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    GlassSurface(
        modifier = modifier,
        shape = CircleShape,
        strong = false
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(44.dp)
        ) {
            content()
        }
    }
}

@Composable
fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null
) {
    GlassSurface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        strong = false
    ) {
        Row(
            modifier = Modifier
                .background(containerColor.copy(alpha = 0.72f))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailingContent: @Composable (() -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (trailingContent != null) {
            Spacer(modifier = Modifier.width(8.dp))
            trailingContent()
        }
    }
}

@Composable
fun PrivacyShieldStrip(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier
) {
    GlassSurface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        strong = false
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = "حفاظت محلی داده‌ها",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                )
            }
        }
    }
}

@Composable
fun MetricCard(
    label: String,
    valueText: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    accentColor: Color = MaterialTheme.colorScheme.primary
) {
    GlassSurface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        strong = false
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(containerColor.copy(alpha = 0.55f))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(accentColor.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}