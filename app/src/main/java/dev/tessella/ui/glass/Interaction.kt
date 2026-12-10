package dev.tessella.ui.glass

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role

/**
 * Clique que funciona igual com toque, D-pad (centro/Enter) e botão A do
 * controle. O A é tratado aqui e consumido no KeyDown, para o sistema não
 * gerar o DPAD_CENTER de fallback e clicar duas vezes. Sem ripple: o estado
 * visual é responsabilidade do [GlassPanel] (anel de foco, seleção).
 */
fun Modifier.tessellaClickable(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    role: Role = Role.Button,
    onClick: () -> Unit,
): Modifier = this
    .onKeyEvent { event ->
        if (!enabled || event.key != Key.ButtonA) return@onKeyEvent false
        if (event.type == KeyEventType.KeyUp) onClick()
        true
    }
    .clickable(
        interactionSource = interactionSource,
        indication = null,
        enabled = enabled,
        role = role,
        onClick = onClick,
    )
