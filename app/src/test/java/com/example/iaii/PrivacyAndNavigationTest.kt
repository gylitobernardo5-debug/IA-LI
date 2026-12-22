package com.example.iaii

import com.example.iaii.accessibility.PrivacySanitizer
import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.navigation.NavigationDecision
import com.example.iaii.navigation.SmartNavigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyAndNavigationTest {

    private fun element(
        id: Int,
        text: String,
        role: String = "Botao",
        isPassword: Boolean = false,
        isSelected: Boolean = false
    ) = ScreenElement(
        id = id,
        text = text,
        contentDescription = "",
        viewId = "",
        role = role,
        isClickable = true,
        isLongClickable = false,
        isEditable = isPassword,
        isScrollable = false,
        isCheckable = false,
        isChecked = false,
        isSelected = isSelected,
        isEnabled = true,
        isPassword = isPassword,
        isListItem = false,
        depth = 1,
        bounds = ScreenBounds(0, 0, 100, 50)
    )

    @Test
    fun `sanitizer redacts password fields, emails, OTP codes and card numbers`() {
        val snap = ScreenSnapshot(
            packageName = "com.example.bank",
            windowTitle = "Codigo OTP 482910",
            isDialog = false,
            elements = listOf(
                element(1, "segredo123", role = "CampoTexto", isPassword = true),
                element(2, "user@example.com", role = "Texto"),
                element(3, "4532 1234 5678 9012", role = "Texto")
            ),
            tabs = emptyList(),
            canScrollUp = false,
            canScrollDown = false,
            canScrollLeft = false,
            canScrollRight = false,
            fingerprint = "fp1",
            capturedAtMs = 0L
        )
        val clean = PrivacySanitizer.sanitizeSnapshot(snap)
        assertEquals("[CAMPO_PROTEGIDO]", clean.elements[0].text)
        assertEquals("[EMAIL_OCULTO]", clean.elements[1].text)
        assertEquals("[CARTAO_OCULTO]", clean.elements[2].text)
        assertTrue(clean.windowTitle.contains("[CODIGO_OCULTO]"))
    }

    @Test
    fun `navigator scrolls down when target not visible and stops when repeated`() {
        val nav = SmartNavigator(maxSteps = 4)
        val page1 = ScreenSnapshot(
            packageName = "com.android.settings",
            windowTitle = "Definições",
            isDialog = false,
            elements = listOf(element(1, "Rede e Internet")),
            tabs = emptyList(),
            canScrollUp = false,
            canScrollDown = true,
            canScrollLeft = false,
            canScrollRight = false,
            fingerprint = "page_a",
            capturedAtMs = 0L
        )
        val first = nav.decideNext(page1, "Segurança")
        assertTrue(first is NavigationDecision.Scroll)
        assertEquals("down", (first as NavigationDecision.Scroll).direction)

        val repeat = nav.decideNext(page1, "Segurança")
        assertTrue(repeat is NavigationDecision.Exhausted)
    }

    @Test
    fun `navigator switches tabs before giving up`() {
        val nav = SmartNavigator(maxSteps = 4)
        val tabs = listOf(
            com.example.iaii.accessibility.TabInfo(0, 2, "Geral", true, 10),
            com.example.iaii.accessibility.TabInfo(1, 2, "Privacidade", false, 11)
        )
        val snap = ScreenSnapshot(
            packageName = "com.app.test",
            windowTitle = "Conta",
            isDialog = false,
            elements = listOf(element(10, "Geral", "Tab", isSelected = true), element(11, "Privacidade", "Tab")),
            tabs = tabs,
            canScrollUp = false,
            canScrollDown = false,
            canScrollLeft = false,
            canScrollRight = true,
            fingerprint = "tab_1",
            capturedAtMs = 0L
        )
        val decision = nav.decideNext(snap, "Palavra-passe")
        assertTrue(decision is NavigationDecision.SwitchTab)
        assertEquals("Privacidade", (decision as NavigationDecision.SwitchTab).label)
    }

    @Test
    fun `navigator finds target immediately when already on screen`() {
        val nav = SmartNavigator(maxSteps = 4)
        val snap = ScreenSnapshot(
            packageName = "com.android.settings",
            windowTitle = "Definições",
            isDialog = false,
            elements = listOf(element(1, "Wi-Fi"), element(2, "Segurança e privacidade")),
            tabs = emptyList(),
            canScrollUp = false,
            canScrollDown = true,
            canScrollLeft = false,
            canScrollRight = false,
            fingerprint = "fp_ok",
            capturedAtMs = 0L
        )
        val decision = nav.decideNext(snap, "seguranca")
        assertTrue(decision is NavigationDecision.Found)
        assertFalse(snap.isDialog)
    }
}
