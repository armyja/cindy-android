package dev.armyja.lint

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API

class LiteIssueRegistry : IssueRegistry() {
    override val api = CURRENT_API
    override val minApi = CURRENT_API
    override val issues = listOf(LiteDetector.BACKGROUND, LiteDetector.WEBVIEW, LiteDetector.APPROVAL)
    override val vendor = Vendor(
        "Cindy Lite", "dev.armyja.cindylite", "https://github.com/armyja/cindy-android/issues"
    )
}
