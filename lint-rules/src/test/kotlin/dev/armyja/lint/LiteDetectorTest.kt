package dev.armyja.lint

import com.android.tools.lint.checks.infrastructure.LintDetectorTest
import com.android.tools.lint.checks.infrastructure.TestMode

class LiteDetectorTest : LintDetectorTest() {
    override fun getDetector() = LiteDetector()
    override fun getIssues() = LiteIssueRegistry().issues

    fun testBoundedWorkRejectsCallsButNotStringsOrNamesakes() {
        lint().files(kotlin("""
            package sample
            class Timer { fun sleep(n: Long) {} }
            fun exercise() {
                Timer().sleep(1L)
                val label = "Thread.sleep(3)"
                java.lang.Thread
                    .sleep(42L)
                android.os.SystemClock.sleep(10L)
            }
        """)).testModes(TestMode.DEFAULT).run().expectErrorCount(2)
    }

    fun testWebViewSettingsCheckTheArgumentAndReceiver() {
        lint().files(kotlin("""
            package sample
            import android.webkit.WebView
            fun configure(web: WebView, option: Boolean) {
                web.settings.allowFileAccess = false
                web.settings.allowContentAccess = true
                web.settings.blockNetworkLoads = true
                web.settings.setAllowFileAccess(option)
                web.addJavascriptInterface(Any(), "server")
            }
        """)).testModes(TestMode.DEFAULT).run().expectErrorCount(3)
    }

    fun testDecisionsRequireAScopedHandlerEvenWithAConstantChannel() {
        lint().files(kotlin("""
            package dev.armyja.cindylite.tasks
            fun interface TaskRpc {
                suspend fun invoke(channel: String, args: Any): Any?
            }
            const val CHANNEL = "maker:" + "resolve-interaction"
            class TaskPermissions {
                suspend fun decide(rpc: TaskRpc) = rpc.invoke(CHANNEL, "verified")
            }
            suspend fun show(rpc: TaskRpc) {
                rpc.invoke("maker:get-pending-interactions", "read")
                rpc.invoke(CHANNEL, "unverified")
            }
        """)).testModes(TestMode.DEFAULT).run().expectErrorCount(1)
    }

    fun testConfirmationWritesStayInTheReviewedMethodIncludingConcreteLinks() {
        lint().files(kotlin("""
            package dev.armyja.cindylite.tasks
            fun interface TaskRpc {
                suspend fun invoke(channel: String, args: Any): Any?
            }
            class Link : TaskRpc {
                override suspend fun invoke(channel: String, args: Any): Any? = null
            }
            class Unrelated { fun invoke(channel: String, args: Any) {} }
            const val RESOLVE = "maker:resolve-interaction"
            class ConfirmationInteractions {
                suspend fun decide(rpc: TaskRpc) = rpc.invoke(RESOLVE, "verified")
                suspend fun snapshot(rpc: TaskRpc) = rpc.invoke(RESOLVE, "unsafe")
            }
            suspend fun bypass(link: Link) {
                link.invoke(RESOLVE, "unsafe")
                Unrelated().invoke(RESOLVE, "not an RPC")
            }
        """)).testModes(TestMode.DEFAULT).run().expectErrorCount(2)
    }

    fun testScopeAndBlockingAreResolvedAgainstCoroutines() {
        lint().files(
            kotlin("""
                package kotlinx.coroutines
                object GlobalScope { fun launch() {} }
                fun runBlocking(block: () -> Unit) = block()
            """).to("src/kotlinx/coroutines/Builder.kt"),
            kotlin("""
                package sample
                import kotlinx.coroutines.GlobalScope
                import kotlinx.coroutines.runBlocking
                fun work() {
                    GlobalScope.launch()
                    runBlocking {}
                }
            """)
        ).testModes(TestMode.DEFAULT).run().expectErrorCount(2)
    }
}
