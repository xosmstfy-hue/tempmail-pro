package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Locks the new-mail alerts: one runtime permission and nothing else, a quiet per-address notification that
 * opens that address, a unique 15-minute poll that is cancelled with the setting, and a first run that only
 * records the watermark.
 */
class NotificationsContractTest {
    private val source = File("src/main/java/com/bhnsoftech/tempmailpro")

    private fun text(name: String) = File(source, name).readText()

    private fun manifest(): Element =
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
            .documentElement

    @Test
    fun theAppAsksForNotificationsAndNothingElse() {
        val permissions =
            (0 until manifest().getElementsByTagName("uses-permission").length)
                .map { manifest().getElementsByTagName("uses-permission").item(it) as Element }
                .map { it.getAttribute("android:name") }
        assertEquals(
            listOf(
                "android.permission.INTERNET",
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.RECEIVE_BOOT_COMPLETED",
                "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
                "android.permission.USE_BIOMETRIC",
                "android.permission.USE_FINGERPRINT",
            ),
            permissions,
        )
        // The only service is the 24-hour inbox watch; nothing installs packages.
        val services = manifest().getElementsByTagName("service")
        assertEquals("exactly one foreground service", 1, services.length)
        val service = services.item(0) as Element
        assertEquals("specialUse", service.getAttribute("android:foregroundServiceType"))
        assertEquals("no file provider is needed either", 0, manifest().getElementsByTagName("provider").length)
    }

    @Test
    fun theChannelIsQuietAndNamedFromStrings() {
        val notifications = text("MailNotifications.kt")
        assertTrue(notifications.contains("""const val CHANNEL = "new_mail""""))
        assertTrue(notifications.contains("NotificationManagerCompat.IMPORTANCE_DEFAULT"))
        assertTrue(notifications.contains("R.string.channel_new_mail"))
        assertTrue(notifications.contains("R.string.channel_new_mail_desc"))
        assertTrue("the channel is created once", notifications.contains("getNotificationChannelCompat(CHANNEL) != null"))
    }

    @Test
    fun theNotificationNamesTheAddressAndOpensIt() {
        val notifications = text("MailNotifications.kt")
        assertTrue(notifications.contains("setContentTitle(account.address)"))
        assertTrue(notifications.contains("R.string.mail_alert"))
        assertTrue(notifications.contains("R.string.mail_alert_more"))
        assertTrue(notifications.contains("R.drawable.ic_notification"))
        assertTrue(notifications.contains("const val EXTRA_SWITCH_TO"))
        assertTrue(notifications.contains("Intent.FLAG_IMMUTABLE"))

        val main = text("MainActivity.kt")
        assertTrue("a tap switches to the address first", main.contains("applySwitchTo(intent)"))
        assertTrue(main.contains("getStringExtra(MailNotifications.EXTRA_SWITCH_TO)"))
    }

    @Test
    fun thePollIsUniquePeriodicAndNeedsANetwork() {
        val poll = text("MailPoll.kt")
        assertTrue(poll.contains("PeriodicWorkRequestBuilder<MailPollWorker>(MailAlerts.INTERVAL_MINUTES"))
        assertTrue(poll.contains("enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)"))
        assertTrue(poll.contains("NetworkType.CONNECTED"))
        assertTrue("turning alerts off cancels the job", poll.contains("cancelUniqueWork(WORK)"))
        assertTrue(poll.contains("if (!Prefs(context).notifyMail)"))
    }

    @Test
    fun theFirstRunOnlyRecordsTheWatermark() {
        val worker = text("MailPollWorker.kt")
        assertTrue(worker.contains("if (since > 0L) MailNotifications.show(context, account, fresh)"))
        assertTrue(worker.contains("SavedAccounts.withNotifiedAt("))
        assertTrue("every saved inbox is refreshed", worker.contains("SavedAccounts.withUnread("))
        assertTrue("every read goes through the shared fetch", worker.contains("InboxFetch.fetch(prefs, accounts, account)"))
        val fetch = File("src/main/java/com/bhnsoftech/tempmailpro/InboxFetch.kt").readText()
        assertTrue("an expired token is refreshed per address", fetch.contains("SavedAccounts.withToken(current, account.address, fresh)"))
        assertTrue(worker.contains("if (!prefs.notifyMail || !MailNotifications.allowed(context)) return Result.success()"))
    }

    @Test
    fun theToggleAsksForThePermissionAndSchedules() {
        val main = text("MainActivity.kt")
        assertTrue(main.contains("R.id.action_notify -> toggleNotifications()"))
        assertTrue(main.contains("notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)"))
        assertTrue(main.contains("ActivityResultContracts.RequestPermission()"))
        assertTrue(main.contains("prefs.notifyMail = true"))
        assertTrue(main.contains("MailPoll.sync(this)"))
        assertTrue(main.contains("R.drawable.ic_menu_bell"))
    }
}
