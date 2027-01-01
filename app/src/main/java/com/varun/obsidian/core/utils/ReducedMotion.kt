package com.varun.obsidian.core.utils

import android.animation.ValueAnimator
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** True when the system removed animations. */
fun isSystemAnimationDisabled(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        !ValueAnimator.areAnimatorsEnabled()
    } else {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
}

/**
 * Process-wide system animation state with a single ContentObserver. Reading the
 * animator setting per composable would register dozens of observers on scrolling lists.
 */
private object SystemMotion {
    private val _disabled = MutableStateFlow(false)
    val disabled: StateFlow<Boolean> = _disabled.asStateFlow()
    @Volatile private var initialized = false
    private var observer: ContentObserver? = null

    fun ensure(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val app = context.applicationContext ?: context
            _disabled.value = isSystemAnimationDisabled(app)
            val contentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    _disabled.value = isSystemAnimationDisabled(app)
                }
            }
            runCatching {
                app.contentResolver.registerContentObserver(
                    Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
                    false,
                    contentObserver,
                )
            }
            observer = contentObserver
            initialized = true
        }
    }
}

/** Register the process-wide system animation observer once during app startup. */
fun initReducedMotion(context: Context) {
    SystemMotion.ensure(context)
}

/**
 * True when animations should be removed: either the system Animator duration scale is
 * off, or the user enabled in-app Reduce effects (which also follows low-RAM auto mode).
 * Both sources are observed so toggling the setting updates open screens without a restart.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    SystemMotion.ensure(context)
    val systemDisabled by SystemMotion.disabled.collectAsState()
    val appReduced by PerformanceMode.reducedEffectsFlow.collectAsState()
    return systemDisabled || appReduced
}
