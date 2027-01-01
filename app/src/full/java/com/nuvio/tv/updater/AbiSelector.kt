package com.nuvio.tv.updater

import android.content.Context
import android.os.Build
import com.nuvio.tv.data.remote.dto.GitHubAssetDto
import java.util.zip.ZipFile

internal object AbiSelector {

    private val knownAbis = listOf(
        "arm64-v8a",
        "armeabi-v7a",
        "x86_64",
        "x86"
    )

    /**
     * The ABI of the installed APK: an ABI split carries native libraries for one ABI only, the universal APK for
     * all of them. Returns that single ABI, or null for the universal APK (or when it can't be read).
     */
    fun installedApkAbi(context: Context): String? = runCatching {
        val abis = ZipFile(context.applicationInfo.sourceDir).use { zip ->
            zip.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("lib/") }
                .mapNotNull { it.split('/').getOrNull(1) }
                .filter { it in knownAbis }
                .toSet()
        }
        abis.singleOrNull()
    }.getOrNull()

    /**
     * Picks the same kind of APK that is installed: the split for [installedAbi] when there is one, otherwise the
     * universal build (versioned name first, then the fixed-name copy). Falls back to the best device ABI match.
     */
    fun chooseBestApkAsset(assets: List<GitHubAssetDto>, installedAbi: String?): GitHubAssetDto? {
        // Sorted so the choice never depends on the order GitHub lists the assets in.
        val apkAssets = assets
            .filter { it.name.endsWith(".apk", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
        if (apkAssets.isEmpty()) return null
        if (apkAssets.size == 1) return apkAssets.first()

        if (installedAbi != null) {
            apkAssets.firstOrNull { it.name.contains(installedAbi, ignoreCase = true) }?.let { return it }
        }

        val universal = apkAssets.filter { it.name.contains("universal", ignoreCase = true) }
        if (universal.isNotEmpty()) {
            // "CinemaOS-TV-1.2.3-universal.apk" carries the version; "Cinemaos-TV-Universal.apk" never does.
            return universal.firstOrNull { asset -> asset.name.any(Char::isDigit) } ?: universal.first()
        }

        for (abi in Build.SUPPORTED_ABIS?.toList().orEmpty()) {
            apkAssets.firstOrNull { it.name.contains(abi, ignoreCase = true) }?.let { return it }
        }
        return apkAssets.firstOrNull { asset ->
            knownAbis.none { abi -> asset.name.contains(abi, ignoreCase = true) }
        } ?: apkAssets.first()
    }
}
