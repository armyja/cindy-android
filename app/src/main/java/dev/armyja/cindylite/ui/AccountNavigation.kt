package dev.armyja.cindylite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.auth.AccountPortrait
import dev.armyja.cindylite.tr

internal enum class ProfilePage { HOME, AUTOMATIONS, PLUGINS, SETTINGS }
internal val LocalProfilePage = compositionLocalOf<MutableState<ProfilePage>> { error("No profile host") }

@Composable
internal fun repositoryAction(vm: LiteModel): () -> Unit {
    val browser = LocalUriHandler.current
    return {
        try {
            browser.openUri("https://github.com/armyja/cindy-android")
        } catch (_: RuntimeException) {
            vm.notices.trySend(tr(R.string.chat_link_error))
        }
    }
}

@Composable
private fun ConfirmSwitch(switch: () -> Unit, dismiss: () -> Unit) {
    LiteAlertDialog(onDismissRequest = dismiss, title = { Text(tr(R.string.accounts_switch)) },
        text = { Text(tr(R.string.accounts_explain)) },
        confirmButton = { TextButton(onClick = { dismiss(); switch() }) { Text(tr(R.string.accounts_switch)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(tr(R.string.wb_cancel)) } })
}

/** A quiet two-person outline for switching accounts; it follows the current theme tint. */
@Composable
internal fun AccountSwitchIcon(
    contentDescription: String?,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 21.dp
) {
    val description = contentDescription
    Canvas(modifier.size(size).then(
        if (description == null) Modifier
        else Modifier.semantics { this.contentDescription = description }
    )) {
        val unit = this.size.minDimension / 24f
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun point(x: Float, y: Float) = Offset(x * unit, y * unit)

        drawCircle(tint, 3.35f * unit, point(9.35f, 8f), style = stroke)
        drawPath(Path().apply {
            moveTo(2.8f * unit, 19.7f * unit)
            cubicTo(3.7f * unit, 15.65f * unit, 5.95f * unit, 13.3f * unit, 9.35f * unit, 13.3f * unit)
            cubicTo(12.75f * unit, 13.3f * unit, 15f * unit, 15.65f * unit, 15.9f * unit, 19.7f * unit)
        }, tint, style = stroke)

        drawCircle(tint, 2.55f * unit, point(16.65f, 8.4f), style = stroke)
        drawPath(Path().apply {
            moveTo(16.95f * unit, 14f * unit)
            cubicTo(18.85f * unit, 14.45f * unit, 20.4f * unit, 16.45f * unit, 21.15f * unit, 19.7f * unit)
        }, tint, style = stroke)
    }
}

/** Account changes discard navigation and any pending confirmation. Tab switches keep the host. */
@Composable
internal fun AccountNavigation(vm: LiteModel, content: @Composable () -> Unit) {
    if (vm.page == Page.START || vm.page == Page.LOGIN) {
        content()
        return
    }
    key(vm.account) {
        val section = rememberSaveable { mutableStateOf(ProfilePage.HOME) }
        CompositionLocalProvider(LocalProfilePage provides section, content = content)
    }
}

internal fun accountSwitchAllowed(page: Page, tab: Tab, section: ProfilePage, sending: Boolean, signingOut: Boolean) =
    page == Page.TASKS && tab == Tab.PROFILE && section == ProfilePage.HOME && !sending && !signingOut

// Keep the login label intact for saved accounts. The profile uses membership fields
// directly, so a name containing the separator never corrupts the address.
internal fun AccountPortrait.profileName(fallback: String): String =
    name.takeUnless { it.isBlank() || it.equals(email, ignoreCase = true) }
        ?: organization?.takeUnless { it.isBlank() || it.equals(email, ignoreCase = true) } ?: fallback

@Composable
internal fun ProfileHeader(person: AccountPortrait, canSwitch: Boolean, onSwitch: () -> Unit) {
    var confirming by remember(person.owner, canSwitch) { mutableStateOf(false) }
    if (confirming && canSwitch) ConfirmSwitch(onSwitch) { confirming = false }
    val colors = MaterialTheme.colorScheme
    val name = person.profileName(tr(R.string.wb_global))
    val email = person.email?.takeIf { it.isNotBlank() }
    val organization = person.organization?.takeUnless {
        it.isBlank() || it.equals(name, true) || it.equals(email, true)
    }
    val addressStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr, lineBreak = LineBreak.Heading)
    val measurer = rememberTextMeasurer()
    val avatar = 44.dp
    val gap = 12.dp
    val button = 48.dp
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp)) {
        val available = constraints.maxWidth - with(LocalDensity.current) { (avatar + gap + button).roundToPx() }
        val wide = email != null && measurer.measure(email, style = addressStyle, softWrap = false).size.width > available
        @Composable fun Address() {
            if (email != null) Text(email, Modifier.fillMaxWidth(), style = addressStyle,
                color = colors.onSurfaceVariant, softWrap = true)
        }
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ProfileAvatar(person, avatar)
                Spacer(Modifier.width(gap))
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (organization != null) Text(organization, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant, overflow = TextOverflow.Ellipsis, maxLines = 1)
                    if (!wide) Address()
                }
                IconButton(onClick = { confirming = true }, enabled = canSwitch, modifier = Modifier.size(button)) {
                    AccountSwitchIcon(tr(R.string.accounts_switch), LocalContentColor.current)
                }
            }
            if (wide) {
                Spacer(Modifier.height(4.dp))
                Address()
            }
        }
    }
}
