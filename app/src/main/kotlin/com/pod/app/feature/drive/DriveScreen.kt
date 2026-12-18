package com.pod.app.feature.drive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.ui.theme.PodCorners
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing

/**
 * 网盘入口壳（M3 / DRIVE-1）。
 *
 * 1.0 只保留账号网盘入口与明确空态：**不伪造列表、不接服务端文件操作**（文件浏览/上传/分享 1.1）。
 * 与联系人/动态/设置一致的页头 + 居中空态 + 后续版本说明；不持有 ViewModel、不调用 core。
 */
@Composable
fun DriveScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag(SemanticIds.DRIVE_SCREEN)
            .padding(horizontal = PodSpacing.x16),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = PodSpacing.x16, bottom = PodSpacing.x8),
        ) {
            Text(
                text = stringResource(R.string.drive_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = PodSpacing.x8),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(PodSpacing.x56),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tab_drive),
                        contentDescription = stringResource(R.string.drive_icon_description),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(PodSizes.iconLarge),
                    )
                }
            }
            Spacer(modifier = Modifier.height(PodSpacing.x16))
            Text(
                text = stringResource(R.string.drive_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = stringResource(R.string.drive_empty_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x16))
            Surface(
                shape = RoundedCornerShape(PodCorners.bubble),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(PodSpacing.x16),
                    verticalArrangement = Arrangement.spacedBy(PodSpacing.x4),
                ) {
                    Text(
                        text = stringResource(R.string.drive_roadmap_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.drive_roadmap_items),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}
