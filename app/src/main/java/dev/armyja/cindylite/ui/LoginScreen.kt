package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

@Composable
fun LoginScreen(
    busy: String?,
    error: String?,
    sentTo: String?,
    onGoogle: () -> Unit,
    onScan: () -> Unit,
    onEmailCode: (String) -> Unit,
    onEmailLogin: (String, String) -> Unit,
    onCancel: (() -> Unit)?,
    accounts: @Composable () -> Unit = {}
) {
    var showEmail by rememberSaveable { mutableStateOf(sentTo != null) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var email by rememberSaveable { mutableStateOf(sentTo.orEmpty()) }
    val focus = LocalFocusManager.current
    val goBack: () -> Unit = {
        focus.clearFocus()
        if (busy != null) onCancel?.invoke() else showEmail = false
    }
    BackHandler(enabled = busy != null || showEmail, onBack = goBack)
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxSize().background(colors.background)
            .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.widthIn(max = 400.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (busy == null && showEmail) {
                EmailForm(email, { email = it }, sentTo, error, onEmailCode, onEmailLogin, goBack)
            } else {
                DeviceIllustration()
                Spacer(Modifier.height(8.dp))
                Text(
                    "Cindy Lite", Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold, letterSpacing = (-1).sp
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    tr(R.string.wb_login_tagline), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant
                )
                Spacer(Modifier.height(20.dp))
                if (busy != null) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                    Spacer(Modifier.height(16.dp))
                    Text(busy, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        textAlign = TextAlign.Center)
                    if (onCancel != null) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = onCancel) { Text(tr(R.string.wb_cancel)) }
                    }
                } else {
                    LoginError(error)
                    accounts()
                    LoginOption(Icons.Rounded.OpenInBrowser, tr(R.string.wb_login_google), tr(R.string.wb_login_google_hint),
                        primary = true, onClick = onGoogle)
                    Spacer(Modifier.height(8.dp))
                    LoginOption(Icons.Rounded.QrCodeScanner, tr(R.string.wb_login_qr), tr(R.string.wb_login_qr_hint),
                        onClick = onScan)
                    Spacer(Modifier.height(8.dp))
                    LoginOption(Icons.Rounded.MailOutline, tr(R.string.wb_login_email), tr(R.string.wb_login_email_hint),
                        onClick = { showEmail = true })
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { showHelp = true }) {
                        Text(tr(R.string.wb_qr_help))
                    }
                }
            }
        }
    }
    if (showHelp && busy == null) {
        LiteAlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text(tr(R.string.wb_qr_title)) },
            text = {
                Text(tr(R.string.wb_qr_steps), Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                Button(onClick = { showHelp = false; onScan() }) { Text(tr(R.string.wb_scan)) }
            },
            dismissButton = { TextButton(onClick = { showHelp = false }) { Text(tr(R.string.wb_close)) } }
        )
    }
}

@Composable
private fun LoginOption(
    icon: ImageVector, label: String, hint: String, primary: Boolean = false, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        color = if (primary) colors.primary else colors.surface,
        contentColor = if (primary) colors.onPrimary else colors.onSurface,
        border = if (primary) null else BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).background(
                    if (primary) colors.onPrimary.copy(alpha = .14f) else colors.primaryContainer,
                    CircleShape
                ), contentAlignment = Alignment.Center
            ) {
                Icon(icon, null, tint = if (primary) colors.onPrimary else colors.onPrimaryContainer)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                Text(hint, style = MaterialTheme.typography.bodySmall,
                    color = if (primary) colors.onPrimary.copy(alpha = .88f) else colors.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
                tint = LocalContentColor.current.copy(alpha = .68f))
        }
    }
}

@Composable
private fun LoginError(error: String?) {
    if (!error.isNullOrBlank()) {
        val colors = MaterialTheme.colorScheme
        Text(
            error, Modifier.fillMaxWidth().background(colors.errorContainer, RoundedCornerShape(14.dp))
                .padding(14.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer
        )
        Spacer(Modifier.height(16.dp))
    }
}

private val emailPattern = Regex("""[^@\s]+@[^@\s]+\.[^@\s]+""")

@Composable
private fun EmailForm(
    email: String, edit: (String) -> Unit, sentTo: String?, error: String?,
    request: (String) -> Unit, login: (String, String) -> Unit, back: () -> Unit
) {
    val address = email.trim()
    val verifying = !sentTo.isNullOrBlank() && address.equals(sentTo.trim(), ignoreCase = true)
    val focus = LocalFocusManager.current
    val codeFocus = remember { FocusRequester() }
    // Keep a one-time code out of saved instance state and discard it if the address changes.
    var code by remember(address) { mutableStateOf("") }
    var invalid by remember(email) { mutableStateOf(false) }
    val send = {
        invalid = address.length > 254 || !emailPattern.matches(address)
        if (!invalid) {
            focus.clearFocus()
            request(address)
        }
    }
    val verify = {
        if (verifying && code.isNotBlank()) {
            focus.clearFocus()
            login(address, code.trim())
        }
    }
    Column(Modifier.fillMaxWidth()) {
        TextButton(onClick = back, contentPadding = PaddingValues(horizontal = 0.dp)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, null, Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
            Text(tr(R.string.wb_login_other))
        }
        Spacer(Modifier.height(16.dp))
        Text(tr(R.string.wb_email_title), Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(
            if (verifying) tr(R.string.wb_email_sent) else tr(R.string.wb_email_enter),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(24.dp))
        LoginError(error)
        OutlinedTextField(
            value = email, onValueChange = edit, modifier = Modifier.fillMaxWidth(),
            label = { Text(tr(R.string.wb_email_address)) }, singleLine = true, shape = RoundedCornerShape(16.dp),
            isError = invalid,
            supportingText = if (invalid) { { Text(tr(R.string.wb_email_invalid)) } } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email,
                imeAction = if (verifying) ImeAction.Next else ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { send() })
        )
        if (verifying) {
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = code, onValueChange = { code = it.trim() },
                modifier = Modifier.fillMaxWidth().focusRequester(codeFocus),
                label = { Text(tr(R.string.wb_email_code)) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { verify() })
            )
            LaunchedEffect(Unit) { codeFocus.requestFocus() }
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = if (verifying) verify else send, enabled = if (verifying) code.isNotBlank() else address.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = RoundedCornerShape(16.dp)
        ) {
            Text(if (verifying) tr(R.string.wb_sign_in) else tr(R.string.wb_get_code), style = MaterialTheme.typography.titleMedium)
        }
        if (verifying) {
            TextButton(onClick = send, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(tr(R.string.wb_resend_code))
            }
        }
    }
}

@Composable
private fun DeviceIllustration() {
    val glow = MaterialTheme.colorScheme.primary.copy(alpha = .12f)
    Canvas(Modifier.widthIn(max = 238.dp).fillMaxWidth().aspectRatio(256f / 156f)) {
        val ink = Color(0xFF103E39)
        val green = Color(0xFF067461)
        val mint = Color(0xFFB9F9DF)
        val gold = Color(0xFFF8D589)
        fun panel(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color) =
            drawRoundRect(color, Offset(x, y), Size(w, h), CornerRadius(r))
        fun sparkle(x: Float, y: Float, r: Float) {
            drawPath(Path().apply {
                moveTo(x, y - r)
                quadraticTo(x + 1, y - 1, x + r, y)
                quadraticTo(x + 1, y + 1, x, y + r)
                quadraticTo(x - 1, y + 1, x - r, y)
                quadraticTo(x - 1, y - 1, x, y - r)
                close()
            }, gold)
        }
        scale(size.width / 256f, size.height / 156f, pivot = Offset.Zero) {
            drawOval(glow, Offset(24f, 125f), Size(212f, 18f))
            drawCircle(glow, 66f, Offset(110f, 68f))
            panel(97f, 100f, 23f, 32f, 5f, green)
            panel(73f, 126f, 71f, 8f, 4f, ink)
            panel(32f, 22f, 154f, 94f, 14f, ink)
            panel(38f, 28f, 142f, 78f, 9f, mint)
            panel(52f, 42f, 100f, 22f, 11f, Color.White)
            drawCircle(green, 6f, Offset(64f, 53f))
            panel(76f, 50f, 59f, 6f, 3f, green)
            panel(106f, 72f, 60f, 22f, 11f, green)
            repeat(3) { drawCircle(mint, 3f, Offset(125f + 10f * it, 83f)) }
            rotate(9f, Offset(187f, 96f)) {
                panel(159f, 49f, 57f, 94f, 12f, ink)
                panel(163f, 53f, 49f, 86f, 9f, green)
                panel(179f, 57f, 17f, 4f, 2f, ink)
                drawArc(mint, 32f, 296f, false, Offset(176f, 85f), Size(22f, 22f), style = Stroke(6f))
                sparkle(198f, 84f, 7f)
                panel(178f, 132f, 19f, 3f, 2f, mint)
            }
            sparkle(202f, 24f, 18f)
            sparkle(24f, 91f, 10f)
            drawCircle(green, 4f, Offset(24f, 33f))
            drawCircle(gold, 3f, Offset(227f, 66f))
        }
    }
}
