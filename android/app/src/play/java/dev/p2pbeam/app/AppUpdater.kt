package dev.p2pbeam.app

import android.app.Activity

/**
 * Play Store flavor stub: in-app APK updater is disabled for Google Play distribution.
 */
object AppUpdater {
    fun checkSilentlyIfDue(@Suppress("UNUSED_PARAMETER") activity: Activity) = Unit

    fun checkManual(@Suppress("UNUSED_PARAMETER") activity: Activity) = Unit
}
