package dev.armyja.cindylite

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.core.net.toUri
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.armyja.cindylite.auth.awaitEmailCaptcha
import dev.armyja.cindylite.ui.*
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase.withLanguage())
    }

    private val vm by viewModels<LiteModel>()
    override fun dump(prefix: String, fd: java.io.FileDescriptor?, writer: java.io.PrintWriter, args: Array<out String>?) {
        if (args?.contains("--lite-avatar") == true) {
            writer.println("lite-avatar=" + profileImageStatus(vm.accountPortrait.value))
        } else if (args?.contains("--lite-sync") == true) {
            writer.println("lite-sync=" + vm.syncDiagnostic())
        } else super.dump(prefix, fd, writer, args)
    }

    override fun onStart() { super.onStart(); vm.onForeground(true) }
    override fun onStop() { vm.onForeground(false); super.onStop() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = resolveDarkTheme(vm.themeMode, isSystemInDarkTheme())
            LiteTheme(dark, vm.animate, vm.fontStep) {
                LaunchedEffect(dark) {
                    val style = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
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
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                        AccountNavigation(vm) {
                            ConversationLinks(vm) {
                                TaskPanes(vm, list = { dual ->
                                    boards.SaveableStateProvider("workbench") {
                                        PageArrival(forward = false) { Workbench(vm, taskScroll, dual) }
                                    }
                                }) { back ->
                                    when (vm.page) {
                                        Page.START -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                                        Page.LOGIN -> {
                                            MembershipPicker(vm)
                                            LoginScreen(
                                                vm.busy, vm.loginError, vm.sentTo,
                                                onGoogle = {
                                                    vm.google { url ->
                                                        startActivity(Intent(Intent.ACTION_VIEW, url.toUri())
                                                            .addCategory(Intent.CATEGORY_BROWSABLE))
                                                    }
                                                },
                                                onScan = {
                                                    scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                                        .setOrientationLocked(false).setBeepEnabled(false)
                                                        .setPrompt(tr(R.string.lite_scan_prompt)))
                                                },
                                                onEmailCode = { email -> scope.launch {
                                                    vm.code(email) { awaitEmailCaptcha(this@MainActivity) }
                                                } },
                                                onEmailLogin = vm::email,
                                                onCancel = if (vm.signingOut) null else vm::cancelLogin,
                                                accounts = { SavedAccounts(vm) }
                                            )
                                        }
                                        Page.TASKS -> Unit
                                        Page.ROOM -> ChatArrival(vm.visit) { ConversationScreen(vm) }
                                        Page.CREATE -> PageArrival(forward = true) { Column { CreateTask(vm) } }
                                        Page.CHAT -> vm.selected?.let { task ->
                                            ChatArrival(vm.visit) {
                                                ChatScreen(task, vm.displayedMessages, vm.reply.timeline, vm.draft, vm.connected && !vm.verifyingLink, vm.sending,
                                                    vm.loading, vm.hasOlder, vm::editDraft, back, vm::refresh,
                                                    { vm.refreshHistory(older = true) }, vm::send, vm::stop,
                                                    vm.computer?.name.orEmpty(), readOnly = vm.readingBuddy || task.archived,
                                                    readOnlyHint = tr(if (vm.readingBuddy) R.string.chat_readonly else R.string.lite_chat_archived),
                                                    taskController = vm)
                                            }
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
