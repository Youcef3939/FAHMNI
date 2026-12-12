package com.example.fahimni

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

enum class AvatarState { TALK, POINT_LEFT, POINT_RIGHT, STOP, CONFIRM, THINK }

/** The avatar picture is decorative only: no content description, TalkBack skips it. */
@Composable
fun FahimniAvatar(state: AvatarState, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scale = remember { Animatable(1f) }

    // Short bounce (300 ms) when the state changes, unless animations are off in system settings.
    LaunchedEffect(state) {
        val animationsOn = Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) != 0f
        if (animationsOn) {
            scale.animateTo(1.15f, tween(150))
            scale.animateTo(1f, tween(150))
        }
    }

    val picture = when (state) {
        AvatarState.TALK -> R.drawable.avatar_talk
        AvatarState.POINT_LEFT, AvatarState.POINT_RIGHT -> R.drawable.avatar_point
        AvatarState.STOP -> R.drawable.avatar_stop
        AvatarState.CONFIRM -> R.drawable.avatar_confirm
        AvatarState.THINK -> R.drawable.avatar_think
    }

    Image(
        painter = painterResource(picture),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier
            .size(96.dp)
            .graphicsLayer {
                // The point picture shows the avatar pointing right; mirror it for POINT_LEFT.
                scaleX = if (state == AvatarState.POINT_LEFT) -scale.value else scale.value
                scaleY = scale.value
            },
    )
}
