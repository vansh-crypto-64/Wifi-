package com.example.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.example.model.TransferDirection
import com.example.model.TransferProgress
import com.example.model.formatByteSize
import com.example.model.formatSpeed
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.StatusConnectedGreen
import com.example.ui.theme.StatusErrorRed

@Composable
fun TransferProgressDialog(
    progress: TransferProgress,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    if (!progress.isActive && !progress.isCompleted && progress.errorMessage == null) return

    val animatedFraction by animateFloatAsState(
        targetValue = if (progress.isCompleted) 1f else progress.progressFraction,
        label = "transfer_progress"
    )

    Dialog(onDismissRequest = { if (!progress.isActive) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    val badgeBg = when {
                        progress.errorMessage != null -> StatusErrorRed.copy(alpha = 0.14f)
                        progress.isCompleted -> StatusConnectedGreen.copy(alpha = 0.14f)
                        else -> MaterialTheme.colorScheme.primaryContainer
                    }
                    val badgeTint = when {
                        progress.errorMessage != null -> StatusErrorRed
                        progress.isCompleted -> StatusConnectedGreen
                        else -> MaterialTheme.colorScheme.primary
                    }
                    val icon = when {
                        progress.errorMessage != null -> Icons.Rounded.ErrorOutline
                        progress.isCompleted -> Icons.Rounded.CheckCircle
                        else -> Icons.Rounded.Bolt
                    }

                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(badgeBg),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = badgeTint,
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        val title = when {
                            progress.errorMessage != null -> "Transfer Failed"
                            progress.isCompleted && progress.direction == TransferDirection.SENDING -> "Sent Successfully"
                            progress.isCompleted -> "Received Successfully"
                            progress.direction == TransferDirection.SENDING -> "Sending to ${progress.peerName}"
                            else -> "Receiving from ${progress.peerName}"
                        }
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = progress.errorMessage ?: progress.currentFileName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (progress.errorMessage == null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LinearProgressIndicator(
                            progress = { animatedFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(RoundedCornerShape(8.dp))
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${formatByteSize(progress.bytesTransferred)} / ${formatByteSize(progress.totalBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = formatSpeed(progress.speedBytesPerSec),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (progress.totalFiles > 0) {
                            Text(
                                text = "File ${progress.currentFileIndex} of ${progress.totalFiles}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    if (progress.isActive) {
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.testTag("cancel_transfer_button")
                        ) {
                            Text("Cancel")
                        }
                    } else {
                        Button(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("done_transfer_button")
                        ) {
                            Text("Done")
                        }
                    }
                }
            }
        }
    }
}
