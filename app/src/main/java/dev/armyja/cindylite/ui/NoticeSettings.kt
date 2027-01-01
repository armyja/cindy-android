package dev.armyja.cindylite.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.notify.NoticeBackground
import dev.armyja.cindylite.notify.NoticePermissionState
import dev.armyja.cindylite.notify.NoticePermissions
import dev.armyja.cindylite.notify.NoticeProblem
import dev.armyja.cindylite.notify.NoticeRuntime
import dev.armyja.cindylite.tr

/** Settings entry for the optional user-enabled background notification connection. */
@Composable
internal fun NoticeSettings(vm: LiteModel) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current.applicationContext
    val status = NoticeRuntime.status
    var requesting by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        requesting = false
        val session = vm.noticeSession()
        when {
            session == null -> NoticeBackground.reject(context, NoticeProblem.AUTH_LOST)
            granted -> NoticeBackground.enable(context, session)
            else -> NoticeBackground.reject(context, NoticeProblem.PERMISSION_DENIED)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        Text(
            tr(R.string.notice_section),
            Modifier.padding(start = 4.dp, top = 9.dp, bottom = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant
        )
        Surface(shape = RoundedCornerShape(16.dp)) {
            Column {
                val detail = when {
                    status.problem != null -> tr(when (status.problem!!) {
                        NoticeProblem.PERMISSION_DENIED -> R.string.notice_problem_permission
                        NoticeProblem.NOTIFICATIONS_DISABLED -> R.string.notice_problem_disabled
                        NoticeProblem.START_FAILED -> R.string.notice_problem_start
                        NoticeProblem.AUTH_LOST -> R.string.notice_problem_auth
                        NoticeProblem.STREAM_STOPPED -> R.string.notice_problem_stopped
                    })
                    status.starting -> tr(R.string.notice_status_starting)
                    status.enabled -> tr(R.string.notice_status_running)
                    else -> tr(R.string.notice_enable_description)
                }
                NoticeSettingRow(
                    icon = Icons.Rounded.Notifications,
                    title = tr(R.string.notice_enable_title),
                    detail = detail,
                    checked = status.enabled,
                    enabled = !requesting && !status.starting,
                    detailColor = if (status.problem != null) colors.error else colors.onSurfaceVariant,
                    onToggle = { want ->
                        if (!want) {
                            NoticeBackground.disable(context)
                        } else {
                            val session = vm.noticeSession()
                            if (session == null) {
                                NoticeBackground.reject(context, NoticeProblem.AUTH_LOST)
                            } else when (NoticePermissions.state(context)) {
                                NoticePermissionState.READY -> NoticeBackground.enable(context, session)
                                NoticePermissionState.DISABLED ->
                                    NoticeBackground.reject(context, NoticeProblem.NOTIFICATIONS_DISABLED)
                                NoticePermissionState.NEED_PERMISSION -> {
                                    if (Build.VERSION.SDK_INT >= 33) {
                                        requesting = true
                                        try {
                                            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        } catch (_: RuntimeException) {
                                            requesting = false
                                            NoticeBackground.reject(context, NoticeProblem.PERMISSION_DENIED)
                                        }
                                    } else {
                                        NoticeBackground.reject(context, NoticeProblem.PERMISSION_DENIED)
                                    }
                                }
                            }
                        }
                    }
                )
                HorizontalDivider(Modifier.padding(start = 48.dp), color = colors.outlineVariant)
                NoticeSettingRow(
                    icon = Icons.Rounded.Lock,
                    title = tr(R.string.notice_preview_title),
                    detail = tr(R.string.notice_preview_description),
                    checked = status.preview,
                    enabled = !requesting,
                    detailColor = colors.onSurfaceVariant,
                    onToggle = { NoticeBackground.setPreview(context, it) }
                )
            }
        }
    }
}

@Composable
private fun NoticeSettingRow(
    icon: ImageVector,
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean,
    detailColor: Color,
    onToggle: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onToggle)
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.size(13.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = detailColor, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.size(8.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
