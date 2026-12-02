package com.astrostacker.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.astrostacker.data.model.CaptureSessionRecord
import java.io.File
import java.util.Locale

@Composable
fun ResultPreviewScreen(
    session: CaptureSessionRecord?,
    onExportLocal: (String) -> Unit,
    onUploadSession: (String) -> Unit
) {
    if (session == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Nenhuma captura empilhada ainda.\nCapture uma sequência na aba Captura.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    val t = session.telemetry
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Preview Auto-Stretch (Asinh)",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )

        AsyncImage(
            model = File(session.previewJpgPath),
            contentDescription = "Stretched Astro Preview",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surface)
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Telemetria & Integração", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text("ID: ${t.captureId}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Text("UTC: ${t.timestampUtc}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Text(
                    text = String.format(
                        Locale.US,
                        "Apontamento: Az %.2f° | Alt %.2f° | Roll %.2f° (Acc %d)",
                        t.pointing.azimuthTrueDeg, t.pointing.altitudeDeg, t.pointing.rollDeg, t.pointing.sensorAccuracy
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "Óptica: f=%.2fmm f/%.1f | FOV %.1f°×%.1f°",
                        t.optics.focalLengthMm, t.optics.aperture, t.optics.fovHorizontalDeg, t.optics.fovVerticalDeg
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "Empilhamento: %d frames × %.1fs = %.1fs @ ISO %d (κ=%.1f)",
                        t.stackInfo.frameCount, t.stackInfo.singleExposureSec,
                        t.stackInfo.totalIntegrationSec, t.stackInfo.iso, t.stackInfo.sigmaKappa
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "GPS: %.5f, %.5f (%.1fm)",
                        t.location.latitude, t.location.longitude, t.location.altitudeM
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                session.syncMessage?.let {
                    Text(it, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onExportLocal(session.captureId) },
                modifier = Modifier.weight(1f)
            ) {
                Text("Salvar Documents", fontSize = 12.sp)
            }
            Button(
                onClick = { onUploadSession(session.captureId) },
                modifier = Modifier.weight(1f)
            ) {
                Text("Enviar Wi-Fi", fontSize = 12.sp)
            }
        }
    }
}
