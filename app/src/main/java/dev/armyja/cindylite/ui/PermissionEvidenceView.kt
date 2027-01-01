package dev.armyja.cindylite.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.PERMISSION_TOOL_GROUP_AVATAR
import dev.armyja.cindylite.tasks.PERMISSION_TOOL_PLUGIN_INSTALL
import dev.armyja.cindylite.tasks.validatedPermissionReviewUrl as permissionReviewUrl
import dev.armyja.cindylite.tasks.validatedAvatarBytes
import dev.armyja.cindylite.tasks.PermissionChoice
import dev.armyja.cindylite.tasks.TaskPermission
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val MAX_PERMISSION_AVATAR_EDGE = 1024
internal const val MAX_PERMISSION_AVATAR_PIXELS = 1024 * 1024
internal const val MAX_PERMISSION_AVATAR_PREVIEW_EDGE = 512

/** Empty or unsafe scopes never offer a session-wide allowance; high-risk requests never do either. */
internal fun permissionSessionScope(request: TaskPermission): List<String>? {
    if (request.highRisk || !request.risk.isNullOrBlank()) return null
    val scopes = request.sessionScope
    if (scopes.isEmpty()) return null
    if (scopes.any { it.isBlank() || it.length > 512 || it.any(Char::isISOControl) || it.any { ch -> ch.code in 0x202A..0x202E || ch.code in 0x2066..0x2069 } }) return null
    return scopes
}

internal fun permissionSessionChoiceAvailable(request: TaskPermission): Boolean = permissionSessionScope(request) != null

/** A link can be opened only for the same card/link while ready and not expired. */
internal fun permissionReviewLinkOpenAllowed(
    request: TaskPermission,
    expectedUrl: String?,
    ready: Boolean,
    expired: Boolean
): Boolean = expectedUrl != null && !expired && ready &&
    permissionReviewUrl(request.reviewUrl) == expectedUrl

internal fun permissionAvatarRequired(request: TaskPermission): Boolean = request.toolName == PERMISSION_TOOL_GROUP_AVATAR

internal fun permissionInstallSummary(request: TaskPermission): String? =
    if (request.toolName == PERMISSION_TOOL_PLUGIN_INSTALL) request.installSummary?.takeIf { it.isNotBlank() } else null

/** The three decisions are intentionally independent; a session choice never authorizes a single request implicitly. */
internal fun permissionChoiceReady(
    request: TaskPermission,
    choice: PermissionChoice,
    ready: Boolean,
    avatarReady: Boolean,
    stage: PermissionChoice? = null,
    armed: Boolean = false
): Boolean {
    if (!ready) return false
    if (choice == PermissionChoice.DENY) return true
    if (!avatarReady) return false
    val risky = request.highRisk || !request.risk.isNullOrBlank()
    return when (choice) {
        PermissionChoice.ONCE -> if (risky) stage == PermissionChoice.ONCE && armed else stage == null
        PermissionChoice.SESSION -> permissionSessionChoiceAvailable(request) &&
            stage == PermissionChoice.SESSION && armed
        PermissionChoice.DENY -> true
    }
}

internal fun permissionAvatarBoundsAllowed(width: Int, height: Int): Boolean =
    width in 1..MAX_PERMISSION_AVATAR_EDGE && height in 1..MAX_PERMISSION_AVATAR_EDGE &&
        width.toLong() * height.toLong() <= MAX_PERMISSION_AVATAR_PIXELS

internal fun permissionAvatarSampleSize(
    width: Int,
    height: Int,
    maxEdge: Int = MAX_PERMISSION_AVATAR_PREVIEW_EDGE
): Int {
    if (width <= 0 || height <= 0 || maxEdge <= 0) return 1
    val largest = maxOf(width, height)
    var sample = 1
    while (largest / sample > maxEdge && sample <= 1 shl 29) sample = sample shl 1
    return sample
}

internal sealed interface PermissionAvatarPreview {
    data object NotRequired : PermissionAvatarPreview
    data object Loading : PermissionAvatarPreview
    data class Ready(val image: ImageBitmap) : PermissionAvatarPreview
    data object Failed : PermissionAvatarPreview
}

/** Decoding happens off the main thread with bounded bytes, dimensions and sampled pixels. */
private suspend fun decodePermissionAvatar(encoded: String?): ImageBitmap? = try {
    withContext(Dispatchers.Default) {
        val bytes = validatedAvatarBytes(encoded) ?: return@withContext null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outMimeType != "image/jpeg" ||
            !permissionAvatarBoundsAllowed(bounds.outWidth, bounds.outHeight)) return@withContext null
        val options = BitmapFactory.Options().apply {
            inSampleSize = permissionAvatarSampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return@withContext null
        if (!permissionAvatarBoundsAllowed(bitmap.width, bitmap.height) ||
            maxOf(bitmap.width, bitmap.height) > MAX_PERMISSION_AVATAR_PREVIEW_EDGE) {
            bitmap.recycle()
            return@withContext null
        }
        bitmap.asImageBitmap()
    }
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    null
} catch (_: OutOfMemoryError) {
    null
}

@Composable
internal fun rememberPermissionAvatarPreview(request: TaskPermission): PermissionAvatarPreview {
    val required = permissionAvatarRequired(request)
    val state by produceState<PermissionAvatarPreview>(
        initialValue = if (required) PermissionAvatarPreview.Loading else PermissionAvatarPreview.NotRequired,
        request
    ) {
        if (!required) {
            value = PermissionAvatarPreview.NotRequired
            return@produceState
        }
        value = PermissionAvatarPreview.Loading
        val decoded = decodePermissionAvatar(request.avatarJpeg)
        currentCoroutineContext().ensureActive()
        value = if (decoded != null) PermissionAvatarPreview.Ready(decoded) else PermissionAvatarPreview.Failed
    }
    return if (required) state else PermissionAvatarPreview.NotRequired
}

@Composable
internal fun PermissionAvatarEvidence(
    preview: PermissionAvatarPreview,
    description: String?,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (preview) {
            PermissionAvatarPreview.NotRequired -> Unit
            PermissionAvatarPreview.Loading -> Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(tr(R.string.permission_avatar_loading), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            PermissionAvatarPreview.Failed -> {
                Text(tr(R.string.permission_avatar_title), style = MaterialTheme.typography.labelMedium,
                    color = colors.error)
                Text(tr(R.string.permission_avatar_failed), style = MaterialTheme.typography.bodySmall,
                    color = colors.error)
            }
            is PermissionAvatarPreview.Ready -> {
                Text(tr(R.string.permission_avatar_title), style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant)
                Image(
                    bitmap = preview.image,
                    contentDescription = description?.takeIf { it.isNotBlank() }
                        ?: tr(R.string.permission_avatar_title),
                    modifier = Modifier.size(112.dp).clip(CircleShape),
                    contentScale = ContentScale.Crop
                )
            }
        }
    }
}

@Composable
internal fun PermissionSessionScopeEvidence(scopes: List<String>, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr(R.string.permission_session_scope_title), style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold, color = colors.primary)
        for (line in scopes) {
            Text("• $line", style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = colors.onSurface)
        }
    }
}
