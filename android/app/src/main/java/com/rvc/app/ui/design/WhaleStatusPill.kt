package com.rvc.app.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object WhaleStatusPillPolicy {
    enum class Health { Normal, Warn, Danger, Idle }

    fun color(health: Health): Long = when (health) {
        Health.Normal -> 0xFF36C982
        Health.Warn -> 0xFFFFB547
        Health.Danger -> 0xFFE85D67
        Health.Idle -> 0xFF8B93A6
    }
}

@Composable
fun WhaleStatusPill(
    label: String,
    health: WhaleStatusPillPolicy.Health = WhaleStatusPillPolicy.Health.Idle,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(WhaleTokens.CornerRadius.pill.dp)
    val tint = Color(WhaleStatusPillPolicy.color(health))
    Row(
        modifier = modifier
            .background(tint.copy(alpha = .13f), shape)
            .border(1.dp, tint.copy(alpha = .45f), shape)
            .then(onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier)
            .padding(horizontal = WhaleTokens.Spacing.sm.dp, vertical = WhaleTokens.Spacing.xs.dp),
        horizontalArrangement = Arrangement.spacedBy(WhaleTokens.Spacing.xs.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier.background(tint, RoundedCornerShape(WhaleTokens.CornerRadius.pill.dp)).padding(3.dp),
        )
        Text(label)
    }
}
