package dev.armyja.cindylite.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.armyja.cindylite.BuildConfig
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.update.*
import kotlinx.coroutines.*
import java.io.File

@Composable
internal fun UpdatePreference(releases: ReleaseClient) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val version = BuildConfig.VERSION_NAME
    var latest by remember { mutableStateOf<AppRelease?>(null) }
    var checking by remember { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    var notice by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(-1) }
    var transfer by remember { mutableStateOf<Job?>(null) }
    var ready by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(releases, attempt) {
        checking = true
        notice = 0
        try {
            latest = releases.check(force = attempt > 0)
        } catch (e: Exception) {
            ensureActive()
            latest = null
            notice = R.string.update_unavailable
        } finally {
            checking = false
        }
    }

    fun install(file: File) {
        try {
            context.openUpdateInstaller(file)
        } catch (_: RuntimeException) {
            notice = R.string.update_install_failed
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val file = ready ?: return@rememberLauncherForActivityResult
        if (context.packageManager.canRequestPackageInstalls()) {
            notice = 0
            install(file)
        } else notice = R.string.update_permission
    }

    fun fetch(selected: AppRelease) {
        if (transfer != null) return
        notice = 0
        progress = 0
        val app = context.applicationContext
        transfer = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // A release may have been withdrawn since the settings page was opened.
                val current = releases.check(force = true)
                latest = current
                if (current == null || current.sha256 != selected.sha256 || current.version != selected.version) {
                    ready = null
                    notice = R.string.update_changed
                    return@launch
                }
                val apk = releases.download(current, app.cacheDir, version, app::verifiedUpdate) { progress = it }
                ensureActive()
                ready = apk
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                if (app.packageManager.canRequestPackageInstalls()) install(apk)
                else {
                    val request = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${app.packageName}".toUri())
                    try {
                        permission.launch(request)
                    } catch (_: RuntimeException) {
                        notice = R.string.update_permission
                    }
                }
            } catch (e: Exception) {
                ensureActive()
                ready = null
                notice = if (e is InvalidUpdate) R.string.update_invalid else R.string.update_failed
            } finally {
                progress = -1
                transfer = null
            }
        }.also { it.start() }
    }

    val newer = latest?.takeIf { newerVersion(it.version, version) }
    val detail = when {
        notice != 0 -> tr(notice)
        checking -> tr(R.string.update_checking)
        progress >= 0 -> tr(R.string.update_downloading, progress)
        latest == null -> tr(R.string.update_none)
        else -> tr(R.string.update_latest, latest!!.version)
    }
    val action = when {
        checking -> ""
        progress >= 0 -> tr(R.string.wb_cancel)
        newer != null && ready != null -> tr(R.string.update_install)
        newer != null -> tr(R.string.update_get)
        else -> tr(R.string.update_check)
    }
    Line(Icons.Rounded.SystemUpdate, "Cindy Lite  $version", detail, if (checking) null else ({
        when {
            progress >= 0 -> transfer?.cancel()
            newer == null -> attempt++
            ready != null -> fetch(newer)
            else -> confirm = true
        }
    })) {
        if (action.isNotEmpty()) Text(action, color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge)
    }
    if (confirm && newer != null) {
        LiteAlertDialog(onDismissRequest = { confirm = false },
            title = { Text(tr(R.string.update_to, newer.version)) },
            text = { Text(tr(R.string.update_confirm, newer.size / 1048576.0)) },
            confirmButton = {
                TextButton(onClick = { confirm = false; fetch(newer) }) { Text(tr(R.string.update_download)) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr(R.string.wb_cancel)) } })
    }
}
