package dev.armyja.cindylite

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.armyja.cindylite.auth.awaitEmailCaptcha
import dev.armyja.cindylite.ui.*
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm by viewModels<LiteModel>()
    override fun onStart() { super.onStart(); vm.onForeground(true) }
    override fun onStop() { vm.onForeground(false); super.onStop() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LiteTheme(vm.dark, vm.animate) {
                val darkMode = vm.dark
                LaunchedEffect(darkMode) {
                    val style = if (darkMode) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
                    enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                }
                val scope = rememberCoroutineScope()
                val snack = remember { SnackbarHostState() }
                val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
                    result.contents?.let(vm::qr)
                }
                // A round trip through a conversation should not clear project filters or collapsed groups.
                val boards = key(vm.account, vm.scopeId) { rememberSaveableStateHolder() }
                val taskScroll = key(vm.scopeId) { rememberLazyListState() }

                LaunchedEffect(vm) { for (text in vm.notices) snack.showSnackbar(text) }
                BackHandler(vm.page in listOf(Page.CHAT, Page.CREATE, Page.ROOM) ||
                    (vm.page == Page.TASKS && vm.tab != Tab.TASKS)) { vm.back() }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                            if (vm.computer != null && vm.issue != null && vm.page != Page.ROOM && (vm.page != Page.TASKS || vm.tab in listOf(Tab.TASKS, Tab.INBOX))) {
                                Issue(vm.issue.orEmpty(), vm::refresh)
                            }
                            CompositionLocalProvider(LocalTaskJump provides vm::jump) {
                                when (vm.page) {
                                    Page.START -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                                    Page.LOGIN -> LoginScreen(
                                        vm.busy, vm.loginError, vm.sentTo,
                                        onGoogle = {
                                            vm.google { url ->
                                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                                    .addCategory(Intent.CATEGORY_BROWSABLE))
                                            }
                                        },
                                        onScan = {
                                            scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                                .setOrientationLocked(false).setBeepEnabled(false)
                                                .setPrompt("请扫描电脑上 Cindy 国际版的登录二维码"))
                                        },
                                        onEmailCode = { email -> scope.launch {
                                            vm.code(email) { awaitEmailCaptcha(this@MainActivity) }
                                        } },
                                        onEmailLogin = vm::email,
                                        onCancel = if (vm.signingOut) null else vm::cancelLogin
                                    )
                                    Page.TASKS -> boards.SaveableStateProvider("workbench") {
                                        PageArrival(forward = false) { Workbench(vm, taskScroll) }
                                    }
                                    Page.ROOM -> PageArrival(forward = true) { ConversationScreen(vm) }
                                    Page.CREATE -> PageArrival(forward = true) { Column { CreateTask(vm) } }
                                    Page.CHAT -> vm.selected?.let { task ->
                                        PageArrival(forward = true) {
                                            ChatScreen(task, vm.messages, vm.live, vm.draft, vm.connected && !vm.verifyingLink, vm.sending,
                                                vm.loading, vm.hasOlder, { vm.draft = it }, vm::back, vm::refresh,
                                                { vm.refreshHistory(older = true) }, vm::send, vm::stop,
                                                vm.computer?.name.orEmpty(), readOnly = vm.readingBuddy, taskController = vm)
                                        }
                                    }
                                }
                            }
                        }
                        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
                    }
                }
            }
        }
    }
}
