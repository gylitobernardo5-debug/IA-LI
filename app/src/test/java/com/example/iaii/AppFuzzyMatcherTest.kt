package com.example.iaii

import com.example.iaii.applications.AppFuzzyMatcher
import com.example.iaii.applications.InstalledApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFuzzyMatcherTest {

    private val sampleApps = listOf(
        InstalledApp("com.whatsapp", "WhatsApp", "whatsapp", "messaging", true),
        InstalledApp("org.telegram.messenger", "Telegram", "telegram", "messaging", true),
        InstalledApp("com.android.chrome", "Chrome", "chrome", "browser", true),
        InstalledApp("com.android.settings", "Definições", "definicoes", "settings", true),
        InstalledApp("mz.co.vodacom.mpesa", "M-Pesa", "m pesa", "finance", true)
    )

    @Test
    fun `matches exact app name from natural Portuguese command`() {
        val result = AppFuzzyMatcher.resolve("abre o whatsapp por favor", sampleApps)
        assertTrue(result is com.example.iaii.applications.AppMatchResult.Exact)
        assertEquals(
            "com.whatsapp",
            (result as com.example.iaii.applications.AppMatchResult.Exact).app.packageName
        )
    }

    @Test
    fun `matches misspelled app name using fuzzy distance`() {
        val result = AppFuzzyMatcher.resolve("entra no watzapp", sampleApps)
        // "watzapp" has distance 2 from "whatsapp"
        assertTrue(result !is com.example.iaii.applications.AppMatchResult.NotFound)
    }

    @Test
    fun `detects ambiguity when natural description matches multiple messaging apps`() {
        val result = AppFuzzyMatcher.resolve(
            "entra naquela aplicação onde eu costumo falar com as pessoas",
            sampleApps
        )
        assertTrue(result is com.example.iaii.applications.AppMatchResult.Ambiguous)
        val candidates = (result as com.example.iaii.applications.AppMatchResult.Ambiguous).candidates
        assertTrue(candidates.size >= 2)
    }

    @Test
    fun `matches accents insensitively for definicoes`() {
        val result = AppFuzzyMatcher.resolve("vai as definicoes", sampleApps)
        assertTrue(result is com.example.iaii.applications.AppMatchResult.Exact)
        assertEquals(
            "com.android.settings",
            (result as com.example.iaii.applications.AppMatchResult.Exact).app.packageName
        )
    }
}
