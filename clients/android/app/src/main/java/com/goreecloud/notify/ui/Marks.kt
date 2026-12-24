package com.goreecloud.notify.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.R
import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.ui.material3.GoreeCloudTheme

/** The colors, icon and name of a level. Color never stands alone. The ground is a quiet surface for ordinary text. */
data class LevelLook(val color: Color, val onColor: Color, val ground: Color, @param:DrawableRes val icon: Int, val name: String?)

@Composable
fun look(level: AlertLevel): LevelLook = when (level) {
    AlertLevel.Critical -> LevelLook(GoreeCloudTheme.colors.negative, GoreeCloudTheme.colors.onNegative, colorResource(R.color.critical_ground), R.drawable.gc_keyline_rounded_stroke_octagon_alert, stringResource(R.string.level_critical))
    AlertLevel.Warning -> LevelLook(GoreeCloudTheme.colors.warning, GoreeCloudTheme.colors.onWarning, colorResource(R.color.warning_ground), R.drawable.gc_keyline_rounded_stroke_triangle_alert, stringResource(R.string.level_warning))
    AlertLevel.Info -> LevelLook(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary, colorResource(R.color.info_ground), R.drawable.gc_keyline_rounded_stroke_bell, null)
}

/** A round mark: filled while something is new, pale once it was read. */
@Composable
fun Mark(look: LevelLook, size: Dp, filled: Boolean = true, description: String? = look.name) =
    Box(Modifier.size(size).background(if (filled) look.color else look.ground, CircleShape), contentAlignment = Alignment.Center) {
        Icon(painterResource(look.icon), description, Modifier.size(size * 0.56f), if (filled) look.onColor else look.color)
    }
