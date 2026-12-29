package com.omnilink.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Sent by the PC as JSON; field names match `SystemStats` in omnilink-core. */
data class GpuStats(val name: String?, val util: Int, val mem_used: Long, val mem_total: Long, val temp: Int?)
data class PcStats(val cpu: Float, val mem_used: Long, val mem_total: Long, val gpus: List<GpuStats>?)

private fun gb(bytes: Long): String {
    val gb = bytes / 1073741824.0
    return String.format(Locale.US, if (gb < 9.95) "%.1f" else "%.0f", gb)
}
private fun percent(used: Long, total: Long) = if (total > 0) used * 100f / total else 0f

@Composable
fun StatsBar(stats: PcStats?, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Omni.Card)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (stats == null) {
            Text("Reading PC usage…", color = Omni.Muted, style = MaterialTheme.typography.bodySmall)
            return@Row
        }
        val m = Modifier.weight(1f)
        Meter("CPU", stats.cpu, "", m)
        Meter("RAM", percent(stats.mem_used, stats.mem_total), "${gb(stats.mem_used)}/${gb(stats.mem_total)} GB", m)
        val gpu = stats.gpus?.firstOrNull()
        if (gpu != null) {
            Meter("GPU", gpu.util.toFloat(), gpu.temp?.let { "$it°C" }.orEmpty(), m)
            Meter("VRAM", percent(gpu.mem_used, gpu.mem_total), "${gb(gpu.mem_used)}/${gb(gpu.mem_total)} GB", m)
        }
    }
}

@Composable
private fun Meter(label: String, value: Float, detail: String, modifier: Modifier) {
    val color = when {
        value >= 90f -> Omni.Danger
        value >= 70f -> Omni.Warning
        else -> Omni.Accent
    }
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Omni.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, modifier = Modifier.weight(1f))
            Text("${value.toInt()}%", color = Omni.Text, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
        Spacer(Modifier.height(5.dp))
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Omni.Border)) {
            Box(Modifier.fillMaxWidth((value / 100f).coerceIn(0f, 1f)).fillMaxHeight().background(color))
        }
        Spacer(Modifier.height(4.dp))
        Text(detail, color = Omni.Muted, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
