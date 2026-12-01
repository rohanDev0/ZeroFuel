package com.music.zenith

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * The home-screen icon choices. Each is an `<activity-alias>` in the manifest
 * carrying the launcher intent filter; exactly one is enabled at a time.
 *
 * The glass icons are adaptive icons whose foreground already holds the finished
 * icon in its own shape (Apple squircle, Samsung squircle or Pixel circle), so
 * [previewRes] — that foreground — shows the variant as designed rather than
 * through the device's launcher mask. ZeroFuel keeps the original
 * `LauncherDefault` alias so existing installs move to the new artwork; Ice Cool
 * lives on a fresh alias and Dawn keeps its own.
 */
enum class AppIcon(val alias: String, val iconRes: Int, val labelRes: Int, val previewRes: Int? = null) {
    ZeroFuel("LauncherDefault", R.mipmap.ic_launcher_zerofuel, R.string.app_name),
    IceCool("LauncherIceCool", R.mipmap.ic_launcher, R.string.app_icon_ice_cool),
    SunsetDawn("LauncherGlassLight", R.mipmap.ic_liquid_glass, R.string.app_icon_liquid_glass);

    private fun component(context: Context) =
        ComponentName(context.packageName, "com.music.zenith.$alias")

    companion object {
        /**
         * Icons that were removed leave no alias to enable. If one of them was
         * the pick and ZeroFuel had been switched off, no launcher entry would be
         * left on the home screen: bring ZeroFuel back.
         */
        fun repairLauncher(context: Context) {
            val pm = context.packageManager
            val anyEnabled = entries.any {
                pm.getComponentEnabledSetting(it.component(context)) ==
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            val defaultOff = pm.getComponentEnabledSetting(ZeroFuel.component(context)) in setOf(
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED,
            )
            if (!anyEnabled && defaultOff) apply(context, ZeroFuel)
        }

        fun current(context: Context): AppIcon {
            val pm = context.packageManager
            return entries.firstOrNull {
                pm.getComponentEnabledSetting(it.component(context)) ==
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } ?: ZeroFuel
        }

        /** Enables [icon] before disabling the rest so there is never a moment with no launcher entry. */
        fun apply(context: Context, icon: AppIcon) {
            val pm = context.packageManager
            pm.setComponentEnabledSetting(
                icon.component(context),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
            entries.filter { it != icon }.forEach {
                pm.setComponentEnabledSetting(
                    it.component(context),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }
}
