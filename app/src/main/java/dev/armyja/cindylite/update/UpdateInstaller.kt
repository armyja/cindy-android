package dev.armyja.cindylite.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import dev.armyja.cindylite.BuildConfig
import java.io.File

class UpdateProvider : FileProvider()

private const val APPLICATION = "dev.armyja.cindylite"
private const val RELEASE_CERT = "4790eb7ef4a839fd5761f32540011991088732ed6031f1975b40f25608ca0a9f"

internal fun acceptsArchive(
    expectedVersion: String, packageName: String, versionName: String?, code: Long,
    installedCode: Long, installedSigner: String?, archiveSigner: String?
): Boolean = packageName == APPLICATION && versionName == expectedVersion && code > installedCode &&
    installedSigner == RELEASE_CERT && archiveSigner == installedSigner

/** The installed package, the official release key and the downloaded APK must all agree. */
@Suppress("DEPRECATION")
internal fun Context.verifiedUpdate(file: File, version: String): Boolean {
    if (packageName != APPLICATION || BuildConfig.BUILD_TYPE != "release") return false
    val flags = PackageManager.GET_SIGNING_CERTIFICATES
    val installed = packageManager.getPackageInfo(packageName, flags)
    val archive = packageManager.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
    return acceptsArchive(version, archive.packageName, archive.versionName, archive.longVersionCode,
        installed.longVersionCode,
        installed.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()?.sha256Hex(),
        archive.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()?.sha256Hex())
}

internal fun Context.openUpdateInstaller(apk: File) {
    val uri = FileProvider.getUriForFile(this, "$packageName.update", apk)
    val install = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startActivity(install)
}
