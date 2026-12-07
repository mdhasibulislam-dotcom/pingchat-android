package com.mdhasibulislam.pingchat.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mdhasibulislam.pingchat.R

/**
 * Blue verified tick shown next to a verified person's name — one shared
 * badge everywhere (own profile, public profile, peer profile, chat list,
 * chat header, people list, story viewer), so the colour and size can
 * never drift apart again. The drawable carries its own blue (#1D9BF0)
 * and white, so tint stays Color.Unspecified — never tinted.
 */
@Composable
fun VerifiedBadge(size: Dp = 18.dp, modifier: Modifier = Modifier) {
    Icon(
        painter = painterResource(R.drawable.ic_verified_badge),
        contentDescription = "Verified",
        tint = Color.Unspecified,
        modifier = modifier.size(size)
    )
}
