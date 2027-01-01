package dev.armyja.lint

import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.ConstantEvaluator
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UReferenceExpression

/** Check resolved API owners, not names in strings, comments or unrelated classes. */
class LiteDetector : Detector(), SourceCodeScanner {
    companion object {
        private val implementation = Implementation(LiteDetector::class.java, Scope.JAVA_FILE_SCOPE)
        val BACKGROUND = Issue.create(
            "LiteBackgroundWork", "Blocking or unscoped work",
            "Use cancellable, lifecycle-owned work. Avoid sleeping, fixed-rate jobs and explicit wake locks.",
            Category.PERFORMANCE, 9, Severity.ERROR, implementation
        )
        val WEBVIEW = Issue.create(
            "LiteWebViewIsolation", "WebView escapes its sandbox",
            "Keep file and content access off. Use the origin-bound message port for plugin pages.",
            Category.SECURITY, 10, Severity.ERROR, implementation
        )
        val APPROVAL = Issue.create(
            "LiteInteractionApproval", "Direct interaction decision",
            "Use the session-bound interaction handlers. They check the live request before writing.",
            Category.SECURITY, 10, Severity.ERROR, implementation
        )
        private const val TASKS = "dev.armyja.cindylite.tasks."
        // Grant access to the reviewed write methods only. A second helper in
        // the same class must not silently gain permission to resolve a card.
        private val approvalHandlers = mapOf(
            TASKS + "TaskQuestions" to "resolve",
            TASKS + "TaskPermissions" to "decide",
            TASKS + "PlanReviews" to "decide",
            TASKS + "SetupInteractions" to "decide",
            TASKS + "ConfirmationInteractions" to "decide"
        )
    }

    override fun getApplicableReferenceNames() = listOf("GlobalScope")

    override fun visitReference(context: JavaContext, reference: UReferenceExpression, referenced: PsiElement) {
        if ((referenced as? PsiClass)?.qualifiedName == "kotlinx.coroutines.GlobalScope") {
            context.report(BACKGROUND, reference, context.getNameLocation(reference), "Use a lifecycle-owned scope")
        }
    }

    override fun getApplicableMethodNames() = listOf(
        "sleep", "newWakeLock", "scheduleAtFixedRate", "runBlocking", "invoke",
        "addJavascriptInterface", "setAllowFileAccess", "setAllowContentAccess",
        "setAllowFileAccessFromFileURLs", "setAllowUniversalAccessFromFileURLs",
        "setWebContentsDebuggingEnabled", "setBlockNetworkLoads", "proceed"
    )

    override fun visitMethodCall(context: JavaContext, node: UCallExpression, method: PsiMethod) {
        val owner = method.containingClass?.qualifiedName ?: return
        fun firstArgument() = node.valueArguments.firstOrNull()?.let { ConstantEvaluator.evaluate(context, it) }
        fun report(issue: Issue, message: String) =
            context.report(issue, node, context.getNameLocation(node), message)
        val blocking = when (method.name) {
            "sleep" -> owner == "java.lang.Thread" || owner == "android.os.SystemClock"
            "newWakeLock" -> owner == "android.os.PowerManager"
            "scheduleAtFixedRate" -> owner == "java.util.Timer" || owner.startsWith("java.util.concurrent.")
            "runBlocking" -> owner.startsWith("kotlinx.coroutines.")
            else -> false
        }
        if (blocking) report(BACKGROUND, "Replace ${method.name} with cancellable, scoped work")

        val unsafe = when (method.name) {
            "addJavascriptInterface" -> owner == "android.webkit.WebView"
            "setWebContentsDebuggingEnabled" -> owner == "android.webkit.WebView" && firstArgument() != false
            "setAllowFileAccess", "setAllowContentAccess", "setAllowFileAccessFromFileURLs",
            "setAllowUniversalAccessFromFileURLs" -> owner == "android.webkit.WebSettings" && firstArgument() != false
            "setBlockNetworkLoads" -> owner == "android.webkit.WebSettings" && firstArgument() != true
            "proceed" -> owner == "android.webkit.SslErrorHandler"
            else -> false
        }
        if (unsafe) report(WEBVIEW, "Do not weaken WebView isolation via ${method.name}")

        if (method.name != "invoke") return
        val receiver = method.containingClass ?: return
        if (owner != TASKS + "TaskRpc" &&
            !context.evaluator.implementsInterface(receiver, TASKS + "TaskRpc", false)) return
        if (firstArgument() != "maker:resolve-interaction") return
        val caller = generateSequence(node.uastParent) { it.uastParent }.filterIsInstance<UMethod>().firstOrNull()
        if (caller == null || approvalHandlers[caller.containingClass?.qualifiedName] != caller.name) {
            report(APPROVAL, "Resolve through the scoped interaction handler")
        }
    }
}
