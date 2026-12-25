package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Locks the overflow menu to the agreed look: one rounded card, 52dp rows with a 36dp tonal plate and a
 * 22dp icon, a 14dp ripple, switches on the two toggles, hairlines between groups and the old order.
 */
class HomeMenuContractTest {
    private val res = File("src/main/res")

    private fun document(path: String): Element =
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(File(res, path))
            .documentElement

    private fun Element.elements(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.byId(id: String): Element =
        elements("*").firstOrNull { it.getAttribute("android:id") == "@+id/$id" }
            ?: throw AssertionError("view @id/$id not found")

    private fun Element.attr(name: String): String = getAttribute(name)

    private fun dimens(): Map<String, String> =
        document("values/dimens.xml").elements("dimen").associate {
            it.getAttribute("name") to it.textContent.trim()
        }

    private fun styles(): Map<String, Element> = document("values/styles.xml").elements("style").associateBy { it.getAttribute("name") }

    private fun Element.item(name: String): String? = elements("item").firstOrNull { it.getAttribute("name") == name }?.textContent?.trim()

    @Test
    fun menuTokensMatchTheSpec() {
        val tokens = dimens()
        assertEquals("52dp", tokens["menu_item_height"])
        assertEquals("22dp", tokens["menu_icon"])
        assertEquals("36dp", tokens["menu_icon_plate"])
        assertEquals("12dp", tokens["menu_gap"])
        assertEquals("8dp", tokens["menu_inset"])
        assertEquals("8dp", tokens["menu_elevation"])
        assertEquals("14dp", tokens["corner_menu_item"])
        assertTrue("card corners must be 20-24dp", tokens.getValue("corner_menu").removeSuffix("dp").toInt() in 20..24)
    }

    @Test
    fun cardIsOneRoundedSurfaceWithAHairline() {
        val card = document("layout/popup_home_menu.xml")
        assertEquals("com.google.android.material.card.MaterialCardView", card.tagName)
        assertEquals("@style/Widget.TempMailPro.Card.Menu", card.attr("style"))

        val style = styles().getValue("Widget.TempMailPro.Card.Menu")
        assertEquals("?attr/colorSurfaceContainer", style.item("cardBackgroundColor"))
        assertEquals("@dimen/menu_elevation", style.item("cardElevation"))
        assertEquals("@dimen/corner_menu", style.item("cardCornerRadius"))
        assertEquals("1dp", style.item("strokeWidth"))
        assertEquals("@color/menu_stroke", style.item("strokeColor"))

        val stroke = document("values/colors.xml").elements("color").first { it.getAttribute("name") == "menu_stroke" }
        val alpha =
            stroke.textContent
                .trim()
                .removePrefix("#")
                .take(2)
                .toInt(16)
        assertEquals("outlineVariant at 40%", 0x66, alpha)
    }

    @Test
    fun rowIsAPlateWithAnIconALabelAndASwitch() {
        val row = document("layout/item_home_menu.xml")
        assertEquals("@dimen/menu_item_height", row.attr("android:minHeight"))
        assertEquals("@dimen/menu_gap", row.attr("android:layout_marginHorizontal"))
        assertEquals("@drawable/bg_menu_item", row.attr("android:background"))

        val icon = row.byId("menuIcon")
        assertEquals("@dimen/menu_icon", icon.attr("android:layout_width"))
        assertEquals("@dimen/menu_icon", icon.attr("android:layout_height"))

        val plate = icon.parentNode as Element
        assertEquals("@dimen/menu_icon_plate", plate.attr("android:layout_width"))
        assertEquals("@drawable/bg_menu_icon_plate", plate.attr("android:background"))

        val label = row.byId("menuLabel")
        assertTrue("labels take the remaining width", label.attr("android:layout_weight") == "1")
        assertTrue("labels must follow a text appearance", label.attr("android:textAppearance").isNotEmpty())
        assertEquals("", label.attr("android:textSize"))

        val switch = row.byId("menuSwitch")
        assertEquals("com.google.android.material.materialswitch.MaterialSwitch", switch.tagName)
        assertEquals("gone", switch.attr("android:visibility"))
    }

    @Test
    fun rippleIsRoundedInsideTheCard() {
        val ripple = document("drawable/bg_menu_item.xml")
        assertEquals("ripple", ripple.tagName)
        val mask = ripple.elements("item").first { it.getAttribute("android:id") == "@android:id/mask" }
        val corners = mask.elements("corners").single()
        assertEquals("@dimen/corner_menu_item", corners.attr("android:radius"))
    }

    @Test
    fun rowsKeepTheirOrderAndGroups() {
        val source = File("src/main/java/com/bhnsoftech/tempmailpro/MainActivity.kt").readText()
        val order =
            listOf(
                "action_new_address",
                "action_change_domain",
                "action_switch_address",
                "action_auto_refresh",
                "action_auto_copy",
                "action_notify",
                "action_language",
                "action_theme",
                "action_categories",
                "action_auto_delete",
                "action_app_lock",
                "action_provider_status",
                "action_backup",
                "action_delete_account",
                "action_welcome",
                "action_about",
            )
        val positions = order.map { source.indexOf("R.id.$it") }
        assertTrue("every row must be wired", positions.none { it < 0 })
        assertEquals("rows must stay in their order", positions.sorted(), positions)

        // Four hairlines: [new, domain, addresses] [refresh, copy, alerts] [language, theme, sort, cleanup, lock]
        // [backup, delete] [how it works, about].
        val groups = Regex("group = (\\d)").findAll(source).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("0", "0", "0", "1", "1", "1", "2", "2", "2", "2", "2", "3", "3", "3", "4", "4"),
            groups,
        )
        assertEquals(4, groups.zipWithNext().count { (a, b) -> a != b })
    }

    @Test
    fun togglesUseSwitchesAndTheStoredKeys() {
        val source = File("src/main/java/com/bhnsoftech/tempmailpro/MainActivity.kt").readText()
        assertEquals(5, Regex("toggle = true").findAll(source).count())
        assertTrue("auto refresh reads its stored key", source.contains("checked = prefs.autoRefresh"))
        assertTrue("auto copy reads its stored key", source.contains("checked = prefs.autoCopyCode"))
        assertTrue(source.contains("prefs.autoRefresh = enabled"))
        assertTrue(source.contains("prefs.autoCopyCode = enabled"))
        assertTrue("alerts read their stored key", source.contains("checked = prefs.notifyMail"))
        assertTrue(source.contains("prefs.notifyMail = true"))
        assertTrue("the sort switch reads its stored key", source.contains("checked = prefs.categories"))
        assertTrue("the lock reads its stored key", source.contains("checked = prefs.appLock"))
        assertTrue(source.contains("prefs.appLock = true"))
    }

    @Test
    fun deleteRowIsTheOnlyErrorColouredOne() {
        val source = File("src/main/java/com/bhnsoftech/tempmailpro/MainActivity.kt").readText()
        assertEquals(1, Regex("error = true").findAll(source).count())
        assertTrue(source.contains("R.drawable.ic_menu_delete"))
    }

    @Test
    fun toolbarKeepsRefreshAndPutsTheOverflowInTheActionRow() {
        val items = document("menu/menu_main.xml").elements("item")
        assertEquals(2, items.size)
        assertEquals("@+id/action_refresh", items[0].attr("android:id"))
        assertEquals("ifRoom", items[0].attr("app:showAsAction"))
        assertEquals("@+id/action_more", items[1].attr("android:id"))
        assertEquals("@layout/menu_more_button", items[1].attr("app:actionLayout"))
        assertEquals("always", items[1].attr("app:showAsAction"))

        val button = document("layout/menu_more_button.xml")
        assertEquals("com.google.android.material.button.MaterialButton", button.tagName)
        assertEquals("@dimen/touch_target", button.attr("android:layout_width"))
        assertEquals("@dimen/touch_target", button.attr("android:layout_height"))
        assertEquals("@string/more_options", button.attr("android:contentDescription"))
        assertEquals("@drawable/ic_more_vert", button.attr("app:icon"))
        assertEquals("?attr/colorOnSurfaceVariant", button.attr("app:iconTint"))
    }

    @Test
    fun idsSurviveOutsideTheToolbarMenu() {
        val ids = document("values/ids.xml").elements("item").map { it.getAttribute("name") }
        listOf(
            "action_new_address",
            "action_change_domain",
            "action_switch_address",
            "action_auto_refresh",
            "action_auto_copy",
            "action_notify",
            "action_language",
            "action_theme",
            "action_categories",
            "action_auto_delete",
            "action_app_lock",
            "action_backup",
            "action_delete_account",
            "action_welcome",
            "action_about",
        ).forEach { assertTrue("$it must stay a declared id", it in ids) }
    }
}
