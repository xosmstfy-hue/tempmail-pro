package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The update story as the owner asked for it: two menu rows gone, one automatic prompt with two buttons, and no
 * download or install anywhere in the app.
 */
class UpdatePromptContractTest {
    private val root = File(".")

    private fun src(name: String) = File(root, "src/main/java/com/bhnsoftech/tempmailpro/$name").readText()

    private fun res(name: String) = File(root, "src/main/res/$name")

    private fun document(name: String): Element = parse(res(name))

    private fun manifest(): Element = parse(File(root, "src/main/AndroidManifest.xml"))

    private fun parse(file: File): Element =
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(file)
            .documentElement

    @Test
    fun theTwoRowsAreGoneFromTheMenu() {
        val main = src("MainActivity.kt")
        assertFalse("the updates row is gone", main.contains("R.id.action_updates"))
        assertFalse("the support row is gone", main.contains("R.id.action_support"))
        assertFalse("and nothing opens the old sheet", main.contains("UpdatesSheet"))
        val ids = res("values/ids.xml").readText()
        assertFalse(ids.contains("action_updates"))
        assertFalse(ids.contains("action_support"))
        assertFalse("the sheet itself is deleted", res("layout/sheet_updates.xml").exists())
        assertFalse("so is its class", File(root, "src/main/java/com/bhnsoftech/tempmailpro/UpdatesSheet.kt").exists())
    }

    @Test
    fun theRemovedRowsLeftNoStringsBehind() {
        val english = res("values/strings.xml").readText()
        listOf("updates_title", "updates_subtitle", "support_title", "support_group_label", "updates_log_title")
            .forEach { assertFalse("$it must be deleted", english.contains("name=\"$it\"")) }
        assertTrue("the prompt keeps its own strings", english.contains("name=\"update_available_title\""))
    }

    @Test
    fun thePromptOffersExactlyTwoActions() {
        val layout = document("layout/dialog_update.xml")
        val buttons = all(layout).filter { it.tagName.endsWith("MaterialButton") }
        assertEquals("update now and later, nothing else", 2, buttons.size)
        assertEquals("@string/update_now", buttons[0].getAttribute("android:text"))
        assertEquals("@string/update_later", buttons[1].getAttribute("android:text"))
        assertTrue("the notes are capped at five visible lines", all(layout).any { it.getAttribute("android:maxLines") == "5" })
    }

    @Test
    fun updateNowOnlyOpensTheReleasePage() {
        val prompt = src("UpdatePrompt.kt")
        assertTrue("the browser is the update path", prompt.contains("Intent.ACTION_VIEW"))
        assertTrue("a missing browser is reported", prompt.contains("R.string.update_failed_open_page"))
        assertFalse("nothing is downloaded", prompt.contains("DownloadManager"))
        assertFalse("nothing is installed", prompt.contains("PackageInstaller"))
        assertFalse("no service is started", prompt.contains("startService"))
    }

    @Test
    fun laterIsRememberedForADay() {
        val main = src("MainActivity.kt")
        assertTrue("the postponement is stored", main.contains("prefs.snooze(release.version)"))
        val prefs = src("Prefs.kt")
        assertTrue(prefs.contains("fun snooze(version: String)"))
        assertTrue(prefs.contains("KEY_UPDATE_SNOOZED_AT"))
    }

    @Test
    fun theCheckIsQuietBackgroundWorkWithOneGate() {
        val checker = src("UpdateChecker.kt")
        assertTrue("the read happens off the main thread", checker.contains("withContext(Dispatchers.IO)"))
        assertTrue("a failure is swallowed", checker.contains("catch (t: Throwable)"))
        assertTrue("the six-hour gate is applied", checker.contains("UpdateGate.due(prefs.updateCheckedAt, now)"))
        assertTrue("the etag is reused", checker.contains("UpdateApi.latest(prefs.updateEtag)"))
        val api = src("UpdateApi.kt")
        assertTrue("the feed is the one GitHub endpoint", api.contains("/releases/latest"))
        assertTrue("with a timeout inside the allowed range", api.contains("TIMEOUT_MS = 12_000"))
        assertTrue("the owner and repository come from build.gradle", api.contains("BuildConfig.UPDATE_OWNER"))
    }

    @Test
    fun theScreenNeverWaitsForTheCheck() {
        val main = src("MainActivity.kt")
        val check = main.indexOf("updateModel.check(this)")
        assertTrue("the check is fired from the view model", check > 0)
        assertFalse("and never inline on the UI thread", main.contains("UpdateChecker(this"))
        assertTrue("a busy screen is not interrupted", main.contains("if (loading || recovering) return"))
        assertTrue("the lock screen wins", main.contains("if (AppLock.isLocked(this)) return"))
        assertTrue("one prompt at a time", main.contains("if (updatePrompt?.isShowing == true) return"))
        assertTrue("and never twice for the same version in a session", main.contains("promptedVersion"))
    }

    @Test
    fun theManifestAsksForTheNetworkAndNothingElse() {
        val permissions = all(manifest()).filter { it.tagName == "uses-permission" }.map { it.getAttribute("android:name") }
        assertTrue(permissions.contains("android.permission.INTERNET"))
        assertTrue(permissions.contains("android.permission.ACCESS_NETWORK_STATE"))
        assertFalse(permissions.contains("android.permission.REQUEST_INSTALL_PACKAGES"))
        // A foreground service is expected now, but only the declared specialUse one.
        val services = manifest().getElementsByTagName("service")
        assertEquals(1, services.length)
        assertEquals("specialUse", (services.item(0) as Element).getAttribute("android:foregroundServiceType"))
    }

    private fun all(element: Element): List<Element> {
        val found = mutableListOf<Element>()

        fun walk(node: org.w3c.dom.Node) {
            if (node is Element) {
                found += node
                for (i in 0 until node.childNodes.length) walk(node.childNodes.item(i))
            }
        }
        walk(element)
        return found
    }
}
