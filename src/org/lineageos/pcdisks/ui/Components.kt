package org.lineageos.pcdisks.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * The family look shared with Files: content on large rounded surfaces over the surface container
 * background, tonal icons and quiet hover highlights.
 */

val PanelShape = RoundedCornerShape(24.dp)
val RowShape = RoundedCornerShape(16.dp)
val PillShape = RoundedCornerShape(percent = 50)

/** An icon on a tonal shape: a header icon (rounded square) or a row icon (circle). */
@Composable
fun IconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    shape: Shape = CircleShape,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    content: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    Box(modifier.size(size).clip(shape).background(container), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(size * 0.5f))
    }
}

/** The icon at the top of a dialog: a tonal rounded square, red for what erases data. */
@Composable
fun DialogIcon(icon: ImageVector, isDanger: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    IconBadge(
        icon,
        size = 56.dp,
        shape = RoundedCornerShape(18.dp),
        container = if (isDanger) colors.errorContainer else colors.primaryContainer,
        content = if (isDanger) colors.onErrorContainer else colors.onPrimaryContainer,
    )
}

/** A section title over a card: small, semibold, in the primary color. */
@Composable
fun SectionTitle(text: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 8.dp),
    )
}

/** The background of a row: transparent, a quiet tone under the pointer, a stronger one when selected. */
@Composable
fun hoverColor(isHovered: Boolean, isSelected: Boolean = false, rest: Color = Color.Transparent): Color {
    val colors = MaterialTheme.colorScheme
    val target = listOf(isSelected to colors.secondaryContainer, isHovered to colors.surfaceContainerHighest)
        .firstOrNull { it.first }?.second ?: rest
    return animateColorAsState(target, label = "hover").value
}

/** Nothing to show: a large icon in a tinted circle, a title, and an optional action. */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    content: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        IconBadge(icon, size = 96.dp, container = container, content = content)
        Spacer(Modifier.height(20.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 480.dp))
        action?.let {
            Spacer(Modifier.height(20.dp))
            it()
        }
    }
}

/** Waiting for something: a centered progress with what is being read. */
@Composable
fun LoadingState(text: Int, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text(stringResource(text), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A quiet note on a tonal background with an icon: why something is greyed out, what to know. */
@Composable
fun Banner(icon: ImageVector, text: String, container: Color = MaterialTheme.colorScheme.surfaceContainerHigh, content: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(
        Modifier.fillMaxWidth().clip(RowShape).background(container).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = content)
    }
}
