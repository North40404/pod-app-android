package com.pod.app.feature.conversations

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pod.app.R

/** 会话列表的置顶小 pin（只展示；不新加点击区域/行高）。 */
@Composable
internal fun ConversationPinIcon(modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val label = stringResource(R.string.chat_pin_description)
    Canvas(modifier = modifier.size(14.dp).semantics { contentDescription = label }) {
        val w = size.width
        val h = size.height
        drawCircle(color = color, radius = w * 0.16f, center = Offset(w * 0.42f, h * 0.30f))
        drawLine(color, Offset(w * 0.24f, h * 0.30f), Offset(w * 0.60f, h * 0.30f), strokeWidth = w * 0.12f, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.42f, h * 0.46f), Offset(w * 0.42f, h * 0.86f), strokeWidth = w * 0.12f, cap = StrokeCap.Round)
    }
}

/** 会话列表的免打扰小铃铛斜线（只展示；灰点由调用方在未读>0时替换红数字 badge）。 */
@Composable
internal fun ConversationMuteIcon(modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val label = stringResource(R.string.chat_mute_description)
    Canvas(modifier = modifier.size(14.dp).semantics { contentDescription = label }) {
        val w = size.width
        val h = size.height
        drawArc(
            color = color,
            startAngle = 200f,
            sweepAngle = 140f,
            useCenter = false,
            topLeft = Offset(w * 0.24f, h * 0.16f),
            size = Size(w * 0.52f, h * 0.52f),
            style = Stroke(width = w * 0.12f, cap = StrokeCap.Round),
        )
        drawLine(color, Offset(w * 0.50f, h * 0.68f), Offset(w * 0.50f, h * 0.84f), strokeWidth = w * 0.14f, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.16f, h * 0.86f), Offset(w * 0.86f, h * 0.14f), strokeWidth = w * 0.14f, cap = StrokeCap.Round)
    }
}
