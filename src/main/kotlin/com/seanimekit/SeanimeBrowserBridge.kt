package com.seanimekit

import java.io.Closeable

/**
 * Options passed from Seanime extensions to `ChromeDP.newBrowser(...)`,
 * `ChromeDP.scrape(...)`, `ChromeDP.screenshot(...)`, or `ChromeDP.evaluate(...)`.
 */
data class SeanimeBrowserOptions(
    val timeoutSeconds: Int = 30,
    val waitSelector: String? = null,
    val waitDurationMs: Long? = null,
    val userAgent: String? = null,
    val headless: Boolean = true
)

/**
 * Represents a live browser session created by [SeanimeBrowserBridge.newBrowser].
 * Host apps (such as Android `WebView` or Desktop Playwright/CDP) implement this
 * interface to support extensions that use `ChromeDP`.
 */
interface SeanimeBrowserSession : Closeable {
    suspend fun navigate(url: String)
    suspend fun waitVisible(selector: String)
    suspend fun waitReady(selector: String)
    suspend fun click(selector: String)
    suspend fun sendKeys(selector: String, keys: String)
    suspend fun evaluate(jsCode: String): String?
    suspend fun innerHTML(selector: String): String
    suspend fun outerHTML(selector: String): String
    suspend fun text(selector: String): String
    suspend fun attribute(selector: String, attributeName: String): String?
    suspend fun screenshot(selector: String? = null): ByteArray
    suspend fun executeCDP(method: String, paramsJson: String? = null): String? = null
    override fun close() {}
}

/**
 * Optional host-provided browser automation bridge for extensions that call `ChromeDP`.
 *
 * `seanime-kit` is pure JVM and does not bundle a browser engine; host apps can supply
 * an Android `WebView` or desktop Playwright/CDP implementation here.
 */
interface SeanimeBrowserBridge {
    suspend fun newBrowser(options: SeanimeBrowserOptions = SeanimeBrowserOptions()): SeanimeBrowserSession

    suspend fun scrape(url: String, options: SeanimeBrowserOptions = SeanimeBrowserOptions()): String {
        val session = newBrowser(options)
        return try {
            session.navigate(url)
            if (!options.waitSelector.isNullOrBlank()) {
                session.waitVisible(options.waitSelector)
            }
            if (options.waitDurationMs != null && options.waitDurationMs > 0) {
                kotlinx.coroutines.delay(options.waitDurationMs)
            }
            session.outerHTML("html")
        } finally {
            session.close()
        }
    }

    suspend fun screenshot(url: String, options: SeanimeBrowserOptions = SeanimeBrowserOptions()): ByteArray {
        val session = newBrowser(options)
        return try {
            session.navigate(url)
            if (!options.waitSelector.isNullOrBlank()) {
                session.waitVisible(options.waitSelector)
            }
            if (options.waitDurationMs != null && options.waitDurationMs > 0) {
                kotlinx.coroutines.delay(options.waitDurationMs)
            }
            session.screenshot(null)
        } finally {
            session.close()
        }
    }

    suspend fun evaluate(
        url: String,
        jsCode: String,
        options: SeanimeBrowserOptions = SeanimeBrowserOptions()
    ): String? {
        val session = newBrowser(options)
        return try {
            session.navigate(url)
            if (!options.waitSelector.isNullOrBlank()) {
                session.waitVisible(options.waitSelector)
            }
            if (options.waitDurationMs != null && options.waitDurationMs > 0) {
                kotlinx.coroutines.delay(options.waitDurationMs)
            }
            session.evaluate(jsCode)
        } finally {
            session.close()
        }
    }
}
