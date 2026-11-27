package com.example.ui.components

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.model.FileCategory

@Composable
fun FileThumbnailBadge(
    category: FileCategory,
    uri: Uri?,
    modifier: Modifier = Modifier
) {
    val containerColor = when (category) {
        FileCategory.PHOTO -> MaterialTheme.colorScheme.primaryContainer
        FileCategory.VIDEO -> MaterialTheme.colorScheme.tertiaryContainer
        FileCategory.AUDIO -> MaterialTheme.colorScheme.secondaryContainer
        FileCategory.APK -> MaterialTheme.colorScheme.secondaryContainer
        FileCategory.DOCUMENT -> MaterialTheme.colorScheme.primaryContainer
        FileCategory.OTHER -> MaterialTheme.colorScheme.surfaceVariant
    }
    val iconTint = when (category) {
        FileCategory.PHOTO -> MaterialTheme.colorScheme.onPrimaryContainer
        FileCategory.VIDEO -> MaterialTheme.colorScheme.onTertiaryContainer
        FileCategory.AUDIO -> MaterialTheme.colorScheme.onSecondaryContainer
        FileCategory.APK -> MaterialTheme.colorScheme.onSecondaryContainer
        FileCategory.DOCUMENT -> MaterialTheme.colorScheme.onPrimaryContainer
        FileCategory.OTHER -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val icon = when (category) {
        FileCategory.PHOTO -> Icons.Rounded.Image
        FileCategory.VIDEO -> Icons.Rounded.VideoFile
        FileCategory.AUDIO -> Icons.Rounded.AudioFile
        FileCategory.APK -> Icons.Rounded.Android
        FileCategory.DOCUMENT -> Icons.Rounded.Description
        FileCategory.OTHER -> Icons.Rounded.InsertDriveFile
    }

    Box(
        modifier = modifier
            .size(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        if ((category == FileCategory.PHOTO || category == FileCategory.VIDEO) && uri != null) {
            AsyncImage(
                model = uri,
                contentDescription = stringResource(R.string.cd_file_thumbnail),
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize()
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
