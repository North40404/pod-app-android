package com.pod.app.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import com.pod.app.feature.profile.AvatarDataUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 统一头像：合法 `data:image/...;base64,...` 解码后圆形裁切显示；
 * 空值、emoji/普通字符串、坏 base64 或解码失败一律回退为 [fallbackName] 的首字。
 *
 * 解码在后台调度器执行，状态只在 `avatar` 变化时重跑；纯解析失败不抛异常。
 */
@Composable
fun AvatarImage(
    avatar: String?,
    fallbackName: String,
    size: Dp,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    textStyle: TextStyle = MaterialTheme.typography.titleMedium,
    contentDescription: String? = null,
) {
    val bytes = remember(avatar) { AvatarDataUrl.decodeBytes(avatar) }
    val image by produceState<ImageBitmap?>(initialValue = null, key1 = bytes) {
        value = if (bytes == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    val decoded = image
    if (decoded != null) {
        Image(
            bitmap = decoded,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier.size(size).clip(CircleShape),
        )
    } else {
        Surface(
            shape = CircleShape,
            color = containerColor,
            modifier = modifier.size(size),
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = AvatarDataUrl.initial(fallbackName),
                    style = textStyle,
                    color = contentColor,
                )
            }
        }
    }
}
