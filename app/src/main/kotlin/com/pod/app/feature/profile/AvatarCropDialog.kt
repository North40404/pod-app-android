package com.pod.app.feature.profile

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pod.app.R
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import kotlin.math.roundToInt

/** 圆形取景 + 拖动/缩放；几何与旧 Web `openCropper` 同口径（cover、zoom 1–4、导出 128 JPEG）。 */
@Composable
fun AvatarCropDialog(
    bitmap: Bitmap,
    onDismiss: () -> Unit,
    onCropped: (String) -> Unit,
    onEncodeFailed: () -> Unit,
) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    var zoom by remember(bitmap) { mutableFloatStateOf(AvatarCropTransform.MIN_ZOOM) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    var stagePx by remember(bitmap) { mutableFloatStateOf(0f) }

    fun transform(): AvatarCropTransform = AvatarCropTransform(
        naturalWidth = bitmap.width,
        naturalHeight = bitmap.height,
        viewport = stagePx,
        zoom = zoom,
        offsetX = offset.x,
        offsetY = offset.y,
    ).clamped()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().podAccessibilityRoot(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.profile_crop_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(CircleShape)
                        .background(Color.Black)
                        .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                        .onSizeChanged { size ->
                            stagePx = size.width.toFloat()
                            val clamped = AvatarCropTransform(
                                naturalWidth = bitmap.width,
                                naturalHeight = bitmap.height,
                                viewport = stagePx,
                                zoom = zoom,
                                offsetX = offset.x,
                                offsetY = offset.y,
                            ).clamped()
                            zoom = clamped.zoom
                            offset = Offset(clamped.offsetX, clamped.offsetY)
                        }
                        .pointerInput(bitmap) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                val next = transform().movedBy(dragAmount.x, dragAmount.y)
                                offset = Offset(next.offsetX, next.offsetY)
                            }
                        }
                ) {
                    val crop = transform().cropRect() ?: return@Canvas
                    val srcSize = crop.size.roundToInt().coerceAtLeast(1)
                    val maxOffset = (bitmap.width - srcSize).coerceAtLeast(0)
                    val maxTop = (bitmap.height - srcSize).coerceAtLeast(0)
                    drawImage(
                        image = image,
                        srcOffset = IntOffset(
                            crop.left.roundToInt().coerceIn(0, maxOffset),
                            crop.top.roundToInt().coerceIn(0, maxTop),
                        ),
                        srcSize = IntSize(srcSize, srcSize),
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                        filterQuality = FilterQuality.High,
                    )
                }
                Text(
                    text = stringResource(R.string.profile_crop_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.profile_crop_zoom),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = zoom,
                    onValueChange = { raw ->
                        val quantized = (raw * 100f).roundToInt().coerceIn(100, 400) / 100f
                        val next = transform().zoomedTo(quantized)
                        zoom = next.zoom
                        offset = Offset(next.offsetX, next.offsetY)
                    },
                    valueRange = AvatarCropTransform.MIN_ZOOM..AvatarCropTransform.MAX_ZOOM,
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.AVATAR_CROP_ZOOM),
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag(SemanticIds.AVATAR_CROP_CANCEL),
                    ) { Text(stringResource(R.string.profile_crop_cancel)) }
                    Button(
                        onClick = {
                            val crop = transform().cropRect()
                            val dataUrl = crop?.let { AvatarImageCodec.encodeJpegDataUrl(bitmap, it) }
                            if (dataUrl == null) onEncodeFailed() else onCropped(dataUrl)
                        },
                        modifier = Modifier.testTag(SemanticIds.AVATAR_CROP_CONFIRM),
                    ) { Text(stringResource(R.string.profile_crop_confirm)) }
                }
            }
        }
    }
}
