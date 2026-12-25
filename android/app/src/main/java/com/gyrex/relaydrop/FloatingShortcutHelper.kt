package com.gyrex.relaydrop

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast

object FloatingShortcutHelper {
    const val ACTION_TOGGLE_FLOATING_PANEL = "com.gyrex.relaydrop.action.TOGGLE_FLOATING_PANEL"
    const val DYNAMIC_SHORTCUT_ID = "floating_panel_dynamic"
    const val PINNED_SHORTCUT_ID = "floating_panel_pinned"

    fun buildToggleIntent(context: Context): Intent =
        Intent(ACTION_TOGGLE_FLOATING_PANEL).apply {
            setClassName(context.packageName, FloatingPanelShortcutActivity::class.java.name)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
        }

    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun requiredMediaReadPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    fun hasMediaReadPermissions(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        else -> true
    }

    fun openOverlayPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            val fallback = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun ensureDynamicShortcut(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val dynamic = buildShortcutInfo(context, DYNAMIC_SHORTCUT_ID)
        runCatching { manager.setDynamicShortcuts(listOf(dynamic)) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val hasPinned = manager.pinnedShortcuts.any { it.id == PINNED_SHORTCUT_ID }
                if (hasPinned) {
                    manager.updateShortcuts(listOf(buildShortcutInfo(context, PINNED_SHORTCUT_ID)))
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun requestPinShortcut(context: Context) {
        ensureDynamicShortcut(context)
        val shortLabel = context.getString(R.string.shortcut_floating_panel_short)
        val toggleIntent = buildToggleIntent(context)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(ShortcutManager::class.java)
            if (manager == null || !manager.isRequestPinShortcutSupported) {
                Toast.makeText(
                    context,
                    "当前桌面不支持直接添加，请长按应用图标将「悬浮面板」拖到桌面",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val shortcut = buildShortcutInfo(context, PINNED_SHORTCUT_ID)
            val ok = manager.requestPinShortcut(shortcut, null)
            if (ok) {
                Toast.makeText(context, "请在系统弹窗中确认添加到主屏幕", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    context,
                    "未能发起添加，可长按应用图标拖出「悬浮面板」",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val installIntent = Intent("com.android.launcher.action.INSTALL_SHORTCUT").apply {
            putExtra(Intent.EXTRA_SHORTCUT_INTENT, toggleIntent)
            putExtra(Intent.EXTRA_SHORTCUT_NAME, shortLabel)
            putExtra(
                Intent.EXTRA_SHORTCUT_ICON_RESOURCE,
                Intent.ShortcutIconResource.fromContext(context, R.drawable.ic_shortcut_floating_panel)
            )
            putExtra("duplicate", false)
        }
        context.sendBroadcast(installIntent)
        Toast.makeText(context, "已发送桌面快捷方式创建请求", Toast.LENGTH_SHORT).show()
    }

    private fun buildShortcutInfo(context: Context, id: String): ShortcutInfo {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) {
            error("ShortcutInfo requires API 25+")
        }
        val shortLabel = context.getString(R.string.shortcut_floating_panel_short)
        val longLabel = context.getString(R.string.shortcut_floating_panel_long)
        return ShortcutInfo.Builder(context, id)
            .setShortLabel(shortLabel)
            .setLongLabel(longLabel)
            .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut_floating_panel))
            .setIntent(buildToggleIntent(context))
            .build()
    }
}
