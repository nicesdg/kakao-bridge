package com.injeolmi.kakaobridge

/**
 * Notify-only flavor stub. This build contains NO AccessibilityService:
 * no service declaration in the manifest, no accessibility config XML,
 * and no screen-reading code. Direct-control endpoints exist in the
 * shared BridgeServer but always answer 501 here.
 */
object AccessibilityControl {
    val WHITELIST: Set<String> = emptySet()

    @Volatile var foregroundPackage: String? = null

    fun isEnabled(): Boolean = false

    sealed class Result {
        data class Ok(val detail: String = "") : Result()
        data class Err(val code: String, val http: Int = 409) : Result()
    }

    private fun unsupported(): Result = Result.Err("accessibility_not_in_this_build", 501)

    fun launch(pkg: String): Result = unsupported()
    fun screenTexts(expectedPackage: String?): Pair<Result, List<String>> = unsupported() to emptyList()
    fun clickText(pkg: String, text: String): Result = unsupported()
    fun clickContains(pkg: String, text: String): Result = unsupported()
    fun scroll(pkg: String, direction: String): Result = unsupported()
    fun tap(pkg: String, xRatio: Double, yRatio: Double): Result = unsupported()
    fun inputText(pkg: String, text: String, hint: String?, index: Int, append: Boolean): Result = unsupported()
    data class NodeInfo(val text: String, val desc: String, val cls: String,
                        val bounds: String, val clickable: Boolean,
                        val editable: Boolean, val scrollable: Boolean)
    fun screenNodes(expectedPackage: String?): Pair<Result, List<NodeInfo>> = unsupported() to emptyList()
    fun back(): Result = unsupported()
    fun kakaoOpenRoom(room: String): Result = unsupported()
    fun kakaoSend(room: String, text: String): Result = unsupported()
}
