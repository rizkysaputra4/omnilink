package com.omnilink.android.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Connection state derived from the tunnel client's free-form status text. */
enum class LinkState { Idle, Connecting, Connected, Error }

fun linkStateOf(status: String, isConnected: Boolean): LinkState = when {
    isConnected -> LinkState.Connected
    status.contains("failed", true) || status.contains("error", true) -> LinkState.Error
    status.contains("connecting", true) || status.contains("waiting", true) ||
        status.contains("handshake", true) || status.contains("reconnecting", true) -> LinkState.Connecting
    else -> LinkState.Idle
}

/** Turns raw client status strings into short, human-friendly copy. */
fun friendlyStatus(status: String): String {
    val s = status.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim()
    return when {
        s.contains("Connected & Encrypted", true) -> "Connected · end-to-end encrypted"
        s.contains("Waiting for PC", true) -> "Waiting for your PC to come online…"
        s.contains("handshake", true) -> "Securing connection…"
        s.contains("Connecting to relay", true) -> "Connecting to relay…"
        s.contains("Authentication Failed", true) -> "This PC rejected the phone. Pair again."
        s.contains("Reconnecting", true) -> "Connection lost · reconnecting…"
        s.isBlank() -> "Ready"
        else -> s
    }
}

fun LinkState.color(): Color = when (this) {
    LinkState.Connected -> Omni.Success
    LinkState.Connecting -> Omni.Warning
    LinkState.Error -> Omni.Danger
    LinkState.Idle -> Omni.Subtle
}

@Composable
fun StatusDot(state: LinkState, size: Dp = 8.dp) {
    val pulsing = state == LinkState.Connecting
    val transition = rememberInfiniteTransition(label = "dot")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (pulsing) 0.3f else 1f,
        animationSpec = infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "dotAlpha"
    )
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer { this.alpha = alpha }
            .clip(CircleShape)
            .background(state.color())
    )
}

/** Soft pill with a status dot and label. */
@Composable
fun StatusPill(state: LinkState, text: String, modifier: Modifier = Modifier) {
    val c = state.color()
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = c.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, c.copy(alpha = 0.30f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(state)
            Spacer(Modifier.width(8.dp))
            Text(text, color = c, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    Button(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Omni.Accent, contentColor = Omni.OnAccent)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Omni.Border),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = Omni.Card, contentColor = Omni.Text)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = Omni.Muted)
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
    }
}

/** Compact terminal key used in the extra-keys row. */
@Composable
fun KeyChip(
    label: String? = null,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
    tint: Color = Omni.Text,
    background: Color = Omni.Card,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = background,
        border = BorderStroke(1.dp, Omni.Border),
        modifier = Modifier.height(34.dp)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = if (icon != null && label == null) 10.dp else 12.dp),
            contentAlignment = Alignment.Center
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = label ?: "Key",
                    tint = tint,
                    modifier = Modifier.size(16.dp)
                )
            } else if (label != null) {
                Text(
                    label,
                    color = tint,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

/** A terminal key that repeats while held, like on a real keyboard. */
@Composable
fun RepeatingKeyChip(icon: ImageVector, description: String, onKey: () -> Unit) {
    val scope = rememberCoroutineScope()
    val key by rememberUpdatedState(onKey)
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Omni.Card,
        border = BorderStroke(1.dp, Omni.Border),
        modifier = Modifier
            .height(34.dp)
            .semantics {
                contentDescription = description
                onClick { key(); true }
            }
            .pointerInput(Unit) {
                var repeating: Job? = null
                detectTapGestures(
                    onPress = {
                        tryAwaitRelease()
                        repeating?.cancel()
                    },
                    // Not on press: the row scrolls, and a swipe shouldn't type.
                    onLongPress = {
                        repeating = scope.launch {
                            while (isActive) {
                                key()
                                delay(60)
                            }
                        }
                    },
                    onTap = { key() }
                )
            }
    ) {
        Box(Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = Omni.Text, modifier = Modifier.size(16.dp))
        }
    }
}

/** Rounded icon tile used as a visual anchor on empty / onboarding screens. */
@Composable
fun IconTile(
    icon: ImageVector,
    tint: Color = Omni.Accent,
    size: Dp = 72.dp,
    pulse: Boolean = false,
) {
    val transition = rememberInfiniteTransition(label = "tile")
    val ring by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (pulse) 1.25f else 1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "ring"
    )
    val ringAlpha by transition.animateFloat(
        initialValue = if (pulse) 0.35f else 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "ringAlpha"
    )
    Box(contentAlignment = Alignment.Center) {
        if (pulse) {
            Box(
                Modifier
                    .size(size)
                    .scale(ring)
                    .clip(RoundedCornerShape(size * 0.3f))
                    .background(tint.copy(alpha = ringAlpha))
            )
        }
        Box(
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(size * 0.3f))
                .background(tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.46f))
        }
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = Omni.Subtle,
        modifier = modifier
    )
}

@Composable
fun SecurityFooter(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Lock,
            contentDescription = null,
            tint = Omni.Subtle,
            modifier = Modifier.size(13.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "End-to-end encrypted · X25519 + ChaCha20-Poly1305",
            style = MaterialTheme.typography.bodySmall,
            color = Omni.Subtle
        )
    }
}
