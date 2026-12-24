package com.aharou.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors

@Composable
internal fun LoadingSkeleton(modifier: Modifier = Modifier, chat: Boolean = false) {
    val block = Modifier.background(MaterialTheme.semanticColors.subtleBorder, RoundedCornerShape(Radius.sm))
    Column(
        modifier = modifier.clipToBounds().progressSemantics().fadeOnChange(chat).padding(vertical = Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.xl)
    ) {
        repeat(4) { index ->
            if (chat && index % 2 == 0) {
                Spacer(Modifier.align(Alignment.End).fillMaxWidth(0.55f).height(Spacing.xxl).then(block))
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!chat) Spacer(Modifier.size(Spacing.xxl).then(block))
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Spacer(Modifier.fillMaxWidth(if (chat) 0.88f else 0.55f).height(Spacing.md).then(block))
                        Spacer(Modifier.fillMaxWidth(if (chat) 0.62f else 0.82f).height(Spacing.sm).then(block))
                    }
                }
            }
        }
    }
}
