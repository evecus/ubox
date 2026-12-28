package com.me.ubox.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * 播放页挂上它即不支持后台播放: 应用退到后台 (含熄屏) 回调 [onBackground], 回来回调 [onForeground].
 * 看的是 Activity 的生命周期, 应用内页面切换不会触发.
 */
@Composable
fun BackgroundPauseEffect(onBackground: () -> Unit, onForeground: () -> Unit) {
    val activity = LocalContext.current.findActivity()
    val background by rememberUpdatedState(onBackground)
    val foreground by rememberUpdatedState(onForeground)
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> background()
                Lifecycle.Event.ON_START -> foreground()
                else -> Unit
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
}

private fun Context.findActivity(): ComponentActivity? {
    var context: Context = this
    while (context is ContextWrapper) {
        if (context is ComponentActivity) return context
        context = context.baseContext
    }
    return null
}
