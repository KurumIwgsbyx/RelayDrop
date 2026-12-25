package com.gyrex.relaydrop

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

class FloatingPanelShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)

        if (intent?.action == Intent.ACTION_CREATE_SHORTCUT) {
            FloatingShortcutHelper.ensureDynamicShortcut(this)
            @Suppress("DEPRECATION")
            val result = Intent().apply {
                putExtra(
                    Intent.EXTRA_SHORTCUT_INTENT,
                    FloatingShortcutHelper.buildToggleIntent(this@FloatingPanelShortcutActivity)
                )
                putExtra(
                    Intent.EXTRA_SHORTCUT_NAME,
                    getString(R.string.shortcut_floating_panel_short)
                )
                putExtra(
                    Intent.EXTRA_SHORTCUT_ICON_RESOURCE,
                    Intent.ShortcutIconResource.fromContext(
                        this@FloatingPanelShortcutActivity,
                        R.drawable.ic_shortcut_floating_panel
                    )
                )
            }
            setResult(RESULT_OK, result)
            finish()
            return
        }

        if (!FloatingShortcutHelper.canDrawOverlays(this) &&
            !RelayConfig.isPasteServiceEnabled(this)
        ) {
            Toast.makeText(this, "请先授予 RelayDrop 悬浮窗权限", Toast.LENGTH_SHORT).show()
            FloatingShortcutHelper.openOverlayPermissionSettings(this)
            finish()
            return
        }

        FloatingPanelService.toggle(this)
        // Delay finish() to let onStartCommand re-assert foreground status,
        // preventing Samsung Freecess from freezing the process in the gap.
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 150)
    }

    override fun finish() {
        super.finish()
        disableTransitions()
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
