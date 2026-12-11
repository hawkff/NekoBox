package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The new-issue links About opens: the form to use and its version fields, encoded for the query. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AboutIssueLinksTest {
    @Test
    fun bugReportLinkFillsInTheVersionAndDeviceFields() {
        val link = bugReportLink("2.0.8 (280)", "Android 15 (API 35)", "Google Pixel 8 (shiba) & co #1")
        assertTrue(link, link.startsWith("https://github.com/hawkff/NekoBox/issues/new?template=bug_report.yml&"))
        // Spaces, & and # are encoded, so no value ends early or spills into another parameter.
        assertTrue(link, "app-version=2.0.8%20(280)" in link)
        assertFalse(link, link.contains(' ') || link.contains('#'))
        val uri = Uri.parse(link)
        assertEquals(setOf("template", "app-version", "android-version", "device"), uri.queryParameterNames)
        assertEquals("2.0.8 (280)", uri.getQueryParameter("app-version"))
        assertEquals("Android 15 (API 35)", uri.getQueryParameter("android-version"))
        assertEquals("Google Pixel 8 (shiba) & co #1", uri.getQueryParameter("device"))
    }

    @Test
    fun featureRequestLinkFillsInOnlyTheAppVersion() {
        val uri = Uri.parse(featureRequestLink("2.0.8 (280)"))
        assertEquals("https://github.com/hawkff/NekoBox/issues/new?template=feature_request.yml&app-version=2.0.8%20(280)", uri.toString())
        assertEquals(setOf("template", "app-version"), uri.queryParameterNames)
        assertEquals("2.0.8 (280)", uri.getQueryParameter("app-version"))
    }
}
