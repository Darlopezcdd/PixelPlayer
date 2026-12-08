package com.theveloper.pixelplay.presentation.utils

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val PressSpringSpec = spring<Float>(
    dampingRatio = 0.72f,
    stiffness = Spring.StiffnessMediumLow
)

private val ReleaseSpringSpec = spring<Float>(
    dampingRatio = 0.65f,
    stiffness = Spring.StiffnessMedium
)

private class PressScaleNode(
    var interactionSource: InteractionSource,
    var scaleDownTo: Float
) : Modifier.Node(), DrawModifierNode {

    private val scaleAnim = Animatable(1f)
    private var collectJob: Job? = null

    override fun onAttach() {
        startCollecting()
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
    }

    fun update(interactionSource: InteractionSource, scaleDownTo: Float) {
        val sourceChanged = this.interactionSource != interactionSource
        this.interactionSource = interactionSource
        this.scaleDownTo = scaleDownTo
        if (sourceChanged && isAttached) {
            startCollecting()
        }
    }

    private fun startCollecting() {
        collectJob?.cancel()
        collectJob = coroutineScope.launch {
            var pressCount = 0
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        pressCount++
                        launch {
                            scaleAnim.animateTo(scaleDownTo, PressSpringSpec)
                        }
                    }
                    is PressInteraction.Release,
                    is PressInteraction.Cancel -> {
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                        if (pressCount == 0) {
                            launch {
                                scaleAnim.animateTo(1f, ReleaseSpringSpec)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        val currentScale = scaleAnim.value
        if (currentScale == 1f) {
            drawContent()
        } else {
            scale(scale = currentScale, pivot = center) {
                this@draw.drawContent()
            }
        }
    }
}

private data class PressScaleElement(
    val interactionSource: InteractionSource,
    val scaleDownTo: Float
) : ModifierNodeElement<PressScaleNode>() {
    override fun create() = PressScaleNode(interactionSource, scaleDownTo)

    override fun update(node: PressScaleNode) {
        node.update(interactionSource, scaleDownTo)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "pressScale"
        properties["scaleDownTo"] = scaleDownTo
    }
}

/**
 * High-performance tactile press-scale modifier backed by [ModifierNodeElement] and M3E springs.
 * Runs exclusively in the draw phase without `Modifier.composed`, preserving full LazyColumn
 * skippability and silky 60/120fps scrolling even on older devices.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.pressClickEffect(
    interactionSource: MutableInteractionSource? = null,
    scaleDownTo: Float = 0.96f,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
): Modifier {
    val actualInteractionSource = interactionSource ?: remember { MutableInteractionSource() }
    return this
        .then(PressScaleElement(actualInteractionSource, scaleDownTo))
        .combinedClickable(
            interactionSource = actualInteractionSource,
            indication = LocalIndication.current,
            onClick = onClick,
            onLongClick = onLongClick
        )
}
