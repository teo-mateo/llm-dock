package com.hpz.llmdockchat.feature.pi

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.hpz.llmdockchat.core.attachment.IMAGE_UNREADABLE
import com.hpz.llmdockchat.core.attachment.PHOTO_UNREADABLE
import com.hpz.llmdockchat.core.attachment.discardCapture
import com.hpz.llmdockchat.core.attachment.newCaptureUri
import com.hpz.llmdockchat.core.ui.icons.AppIcons
import com.hpz.llmdockchat.core.ui.theme.LlmTheme
import com.hpz.llmdockchat.feature.thread.CaptureOutcome
import com.hpz.llmdockchat.feature.thread.ImageThumbnail
import com.hpz.llmdockchat.feature.thread.PendingCapture

data class PiAttachmentEntries(
    val onPickImage: () -> Unit,
    val onTakePhoto: () -> Unit,
)

@Composable
fun rememberPiAttachmentEntries(
    onImportAttachment: (String, String) -> Unit,
    onAttachmentFailed: (String) -> Unit,
): PiAttachmentEntries {
    val context = LocalContext.current
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onImportAttachment(uri.toString(), IMAGE_UNREADABLE)
    }
    var pending by rememberSaveable(stateSaver = PendingCapture.Saver) {
        mutableStateOf(PendingCapture())
    }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val outcome = pending.consume(saved)
        pending = pending.accept(outcome)
        when (outcome) {
            is CaptureOutcome.Import -> onImportAttachment(outcome.uri, PHOTO_UNREADABLE)
            is CaptureOutcome.Discard -> discardCapture(context, outcome.uri.toUri())
            CaptureOutcome.Unrecoverable -> onAttachmentFailed(PHOTO_UNREADABLE)
        }
    }
    return PiAttachmentEntries(
        onPickImage = {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
        onTakePhoto = {
            val uri = runCatching { newCaptureUri(context) }.getOrNull()
            if (uri == null) {
                onAttachmentFailed("The camera could not be opened.")
            } else {
                pending = pending.copy(destination = uri.toString())
                takePhoto.launch(uri)
            }
        },
    )
}

@Composable
fun PiAttachmentStrip(staged: List<PiStagedImage>, onRemove: (Int) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("pi_attachment_strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        staged.forEachIndexed { index, image ->
            PiAttachmentChip(image = image, onRemove = { onRemove(index) })
        }
    }
}

@Composable
private fun PiAttachmentChip(image: PiStagedImage, onRemove: () -> Unit) {
    val colors = LlmTheme.colors
    val failed = image.state == PiAttachmentState.FAILED
    Box(
        Modifier
            .size(58.dp)
            .then(
                if (failed) Modifier.border(2.dp, colors.red, RoundedCornerShape(10.dp))
                else Modifier,
            )
            .testTag("pi_attachment_chip"),
    ) {
        ImageThumbnail(dataUrl = image.dataUrl, size = 58.dp, onRemove = onRemove)
        if (image.state == PiAttachmentState.UPLOADING) {
            CircularProgressIndicator(
                color = colors.accent,
                strokeWidth = 2.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(18.dp)
                    .testTag("pi_attachment_uploading"),
            )
        }
        if (failed) {
            Text(
                "!",
                color = colors.red,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .align(Alignment.Center)
                    .testTag("pi_attachment_failed"),
            )
        }
    }
}

@Composable
fun PiAttachButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = LlmTheme.colors
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(colors.surfaceHigh)
            .clickable(enabled = enabled, onClick = onClick)
            .testTag("pi_composer_attach"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            AppIcons.Paperclip,
            contentDescription = "Attach",
            tint = if (enabled) colors.muted else colors.subtle,
            modifier = Modifier.size(19.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PiAttachSheet(onDismiss: () -> Unit, onPickImage: () -> Unit, onTakePhoto: () -> Unit) {
    val colors = LlmTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        modifier = Modifier.testTag("pi_composer_attach_sheet"),
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 28.dp)) {
            PiAttachSheetRow(AppIcons.Image, "Photo library", "pi_composer_pick_image", onPickImage)
            PiAttachSheetRow(AppIcons.Camera, "Take photo", "pi_composer_take_photo", onTakePhoto)
        }
    }
}

@Composable
private fun PiAttachSheetRow(icon: ImageVector, label: String, testTag: String, onClick: () -> Unit) {
    val colors = LlmTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 16.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = colors.muted, modifier = Modifier.size(21.dp))
        Text(label, color = colors.fg, style = MaterialTheme.typography.bodyLarge)
    }
}
