package com.pod.app.ui.accessibility

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId

/** 根容器：让所有 Compose testTag 导出为 uiautomator 可读的 resource-id（Android 12）。 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.podAccessibilityRoot(): Modifier = semantics { testTagsAsResourceId = true }
