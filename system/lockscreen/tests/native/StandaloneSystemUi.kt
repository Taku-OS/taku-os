package com.android.systemui.taku.lockscreen
// Standalone harness substitutes only platform wiring; production drawing is compiled unchanged.
class TakuUnlockSlideSection { companion object { const val CORNER_DP = 48f } }
fun android.app.WallpaperManager.getWallpaperFile(which: Int, userId: Int): android.os.ParcelFileDescriptor? = null
fun android.app.WallpaperManager.getWallpaperInfo(which: Int, userId: Int): android.app.WallpaperInfo? = null
