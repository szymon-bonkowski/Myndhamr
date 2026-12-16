package io.github.szymonbonkowski.myndhamr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.szymonbonkowski.myndhamr.domain.GuideSnapshot

@Composable
internal fun CaptureGuidance(
    guide: State<GuideSnapshot>,
    status: String,
    active: Boolean,
    reviewing: Boolean,
    onStart: (Boolean) -> Unit,
    onKeyframe: () -> Unit,
    onReview: () -> Unit,
    onContinue: () -> Unit,
    onFinish: () -> Unit,
    onCancel: () -> Unit,
    onReopen: () -> Unit,
    onExport: () -> Unit,
) {
    var manualOnly by remember { mutableStateOf(false) }
    val snapshot = guide.value
    val ink = Color(0xFFEAF1FF)
    val muted = Color(0xFFA8B5C9)
    val panel = Color(0xE8172232)
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF80CBC4), surface = panel)) {
        Column(Modifier.fillMaxWidth().background(Color(0xCC0B1220)).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(if (active) "MOVE AROUND THE OBJECT" else "MYNDHAMR · OBJECT CAPTURE", color = ink, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                    Text(if (active) snapshot.message else status, color = muted, style = MaterialTheme.typography.bodySmall)
                }
                if (active) Text("${snapshot.percent}%", color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
            }
            if (active || reviewing) {
                OrbitMap(snapshot, Modifier.fillMaxWidth().height(80.dp))
                if (!reviewing) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(onClick = onKeyframe, modifier = Modifier.weight(1f)) { Text("Manual keyframe") }
                    OutlinedButton(onClick = onReview, modifier = Modifier.weight(1f)) { Text("Review coverage") }
                }
                if (!reviewing) Text("${snapshot.automatic} automatic · ${snapshot.manual} manual · 24 sectors", color = muted, style = MaterialTheme.typography.bodySmall)
                if (reviewing) {
                    Text(snapshot.preflight + " · " + snapshot.details + "\nCoverage estimates views only. Reconstruction may still fail.", color = if (snapshot.preflight == "BLOCK") Color(0xFFFFB4AB) else ink, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Cancel scan") }
                        OutlinedButton(onClick = onContinue, modifier = Modifier.weight(1f)) { Text("Continue") }
                        Button(onClick = onFinish, modifier = Modifier.weight(1f)) { Text(if (snapshot.preflight == "BLOCK") "Save interrupted" else "Finish") }
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("Guided capture", color = ink)
                    Switch(checked = manualOnly, onCheckedChange = { manualOnly = it })
                    Text("Manual only", color = muted)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(onClick = { onStart(!manualOnly) }, modifier = Modifier.weight(1f)) { Text("Start scan") }
                    OutlinedButton(onClick = onReopen, modifier = Modifier.weight(1f)) { Text("Reopen") }
                    OutlinedButton(onClick = onExport, modifier = Modifier.weight(1f)) { Text("Export") }
                }
            }
        }
    }
}

@Composable
private fun OrbitMap(snapshot: GuideSnapshot, modifier: Modifier = Modifier) {
    val ring = Color(0xFF52627A)
    val covered = Color(0xFF80CBC4)
    val ink = Color(0xFFEAF1FF)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(76.dp)) {
            val c = center
            val radius = size.minDimension * .40f
            drawCircle(ring, radius, style = Stroke(1.5.dp.toPx()))
            drawCircle(ring, radius * .55f, style = Stroke(1.5.dp.toPx()))
            drawCircle(Color(0xFFFFD180), 3.dp.toPx(), c)
            drawLine(Color(0xFFFFD180), androidx.compose.ui.geometry.Offset(c.x - 6.dp.toPx(), c.y), androidx.compose.ui.geometry.Offset(c.x + 6.dp.toPx(), c.y), 1.dp.toPx())
            drawLine(Color(0xFFFFD180), androidx.compose.ui.geometry.Offset(c.x, c.y - 6.dp.toPx()), androidx.compose.ui.geometry.Offset(c.x, c.y + 6.dp.toPx()), 1.dp.toPx())
            for (i in 0 until 12) {
                val angle = Math.toRadians(i * 30.0 - 90.0)
                val x = c.x + kotlin.math.cos(angle).toFloat() * radius
                val y = c.y + kotlin.math.sin(angle).toFloat() * radius
                val low = i
                val high = i + 12
                drawCircle(if (low in snapshot.covered) covered else ring, 3.dp.toPx(), androidx.compose.ui.geometry.Offset(x,y))
                drawCircle(if (high in snapshot.covered) covered else ring, 3.dp.toPx(), androidx.compose.ui.geometry.Offset(c.x + kotlin.math.cos(angle).toFloat()*radius*.55f,c.y + kotlin.math.sin(angle).toFloat()*radius*.55f))
                fun marker(bin: Int?) = if (bin == high) androidx.compose.ui.geometry.Offset(c.x+(x-c.x)*.55f,c.y+(y-c.y)*.55f) else androidx.compose.ui.geometry.Offset(x,y)
                if (snapshot.current == low || snapshot.current == high) drawCircle(Color(0xFFFFD180), 4.dp.toPx(), marker(snapshot.current), style=Stroke(1.5.dp.toPx()))
                if (snapshot.target == low || snapshot.target == high) drawCircle(ink, 5.dp.toPx(), marker(snapshot.target), style=Stroke(1.dp.toPx()))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Outer · low     Inner · high", color = ink, style = MaterialTheme.typography.labelSmall)
            Text("Clockwise from start · center reticle on object", color = Color(0xFFA8B5C9), style = MaterialTheme.typography.bodySmall)
            Text("Teal · covered   Amber · here   White · next", color = Color(0xFFA8B5C9), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun AimReticle() {
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(Color.Black.copy(alpha=.45f), 12.dp.toPx(), style=Stroke(3.dp.toPx()))
        drawCircle(Color.White, 12.dp.toPx(), style=Stroke(1.dp.toPx()))
        drawCircle(Color.White, 1.5.dp.toPx())
    }
}
