package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.example.ui.theme.FocusRingGlow

/**
 * TV-optimized interactive surface with lightweight spring scale and bright focus ring.
 * Works cleanly with mouse hover, clicks, keyboard arrows, and D-pad + Enter without heavy blur.
 */
@Composable
fun TvFocusableCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    shape: Shape = MaterialTheme.shapes.large,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    selectedContainerColor: Color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
    focusedContainerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    focusedScale: Float = 1.03f,
    focusBorderColor: Color = FocusRingGlow,
    unfocusedBorderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    selectedBorderColor: Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    content: @Composable (isFocusedOrHovered: Boolean) -> Unit,
) {
    val isFocused by interactionSource.collectIsFocusedAsState()
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val highlighted = isFocused || isHovered

    val scale by animateFloatAsState(
        targetValue = when {
            !enabled -> 1f
            isPressed -> 0.985f
            highlighted -> focusedScale
            else -> 1f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "tvCardScale",
    )

    val borderWidth by animateDpAsState(
        targetValue = when {
            highlighted && enabled -> 3.dp
            selected -> 2.dp
            else -> 1.dp
        },
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tvCardBorderWidth",
    )

    val animatedBorderColor by animateColorAsState(
        targetValue = when {
            highlighted && enabled -> focusBorderColor
            selected -> selectedBorderColor
            else -> unfocusedBorderColor
        },
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tvCardBorderColor",
    )

    val animatedContainerColor by animateColorAsState(
        targetValue = when {
            highlighted && selected -> selectedContainerColor.copy(alpha = 0.85f)
            selected -> selectedContainerColor
            highlighted && enabled -> focusedContainerColor
            else -> containerColor
        },
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tvCardContainerColor",
    )

    Surface(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = androidx.compose.material3.ripple(
                    color = focusBorderColor.copy(alpha = 0.35f),
                ),
                onClick = onClick,
            ),
        shape = shape,
        color = animatedContainerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(borderWidth, animatedBorderColor),
    ) {
        content(highlighted)
    }
}
