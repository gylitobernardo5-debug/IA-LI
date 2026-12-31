package com.example.iaii

import androidx.test.core.app.ApplicationProvider
import com.example.iaii.engines.CloudflareConnectionState
import com.example.iaii.engines.CloudflareWorkerEngine
import com.example.iaii.navigation.IntentKind
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.ResolvedIntent
import com.example.iaii.storage.PreferencesRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudflareAndIntentTest {

    @Test
    fun cloudflareWorkerUrlValidation_acceptsPublicHttpsAndRejectsUnsafeTargets() {
        assertEquals(
            "https://ia-gg-worker.exemplo.workers.dev",
            CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(" https://ia-gg-worker.exemplo.workers.dev/ ")
        )
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl("http://ia-gg-worker.exemplo.workers.dev"))
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl("https://localhost/chat"))
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl("https://meu-pc.local/chat"))
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl("https://127.0.0.1/chat"))
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl("https://169.254.169.254/latest/meta-data"))
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl("https://192.168.1.10/chat"))
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl("https://10.0.0.5/chat"))
        assertNull(CloudflareWorkerEngine.normalizeAndValidateWorkerUrl(""))
    }

    @Test
    fun cloudflareConnectionStateClassification_mapsAllStates() {
        assertEquals(
            CloudflareConnectionState.CONNECTED,
            CloudflareWorkerEngine.classifyConnectionState(200, "connected")
        )
        assertEquals(
            CloudflareConnectionState.AUTH_ERROR,
            CloudflareWorkerEngine.classifyConnectionState(401, "auth_error")
        )
        assertEquals(
            CloudflareConnectionState.AUTH_ERROR,
            CloudflareWorkerEngine.classifyConnectionState(403, "")
        )
        assertEquals(
            CloudflareConnectionState.RATE_LIMITED,
            CloudflareWorkerEngine.classifyConnectionState(429, "rate_limited")
        )
        assertEquals(
            CloudflareConnectionState.DISCONNECTED,
            CloudflareWorkerEngine.classifyConnectionState(503, "not_configured")
        )
        assertEquals(
            CloudflareConnectionState.UNAVAILABLE,
            CloudflareWorkerEngine.classifyConnectionState(502, "unavailable")
        )
    }

    @Test
    fun intentUnderstanding_handlesMozambicanInformalPortuguese() {
        val openWhatsapp = IntentUnderstanding.understand("GG, mete o WhatsApp.")
        assertTrue("Esperado OpenApp WhatsApp, recebido: $openWhatsapp", openWhatsapp is ResolvedIntent.OpenApp)
        assertEquals("whatsapp", (openWhatsapp as ResolvedIntent.OpenApp).appName.lowercase())

        val findCleaner = IntentUnderstanding.understand("Procura uma aplicação para limpar o telefone.")
        assertTrue("Esperado PlayStoreInstall, recebido: $findCleaner", findCleaner is ResolvedIntent.PlayStoreInstall)
        val installIntent = findCleaner as ResolvedIntent.PlayStoreInstall
        assertTrue(installIntent.appName.contains("limpar", ignoreCase = true))
        assertFalse(installIntent.autoSelectFirst)

        val playYoutubeMusic = IntentUnderstanding.understand("mete música no YouTube")
        assertFalse(
            "Não deve abrir uma app chamada 'música no YouTube': $playYoutubeMusic",
            playYoutubeMusic is ResolvedIntent.OpenApp
        )

        assertEquals(IntentKind.ANDROID_ACTION, IntentUnderstanding.classifyIntent("GG, mete o WhatsApp."))
        assertEquals(IntentKind.SEARCH, IntentUnderstanding.classifyIntent("Procura uma aplicação para limpar o telefone."))
        assertEquals(IntentKind.QUESTION, IntentUnderstanding.classifyIntent("Como está o tempo em Maputo?"))
        assertEquals(IntentKind.CHAT, IntentUnderstanding.classifyIntent("Olá GG, tudo bem?"))
        assertEquals(IntentKind.NEEDS_CONFIRMATION, IntentUnderstanding.classifyIntent("apaga todas as minhas fotos"))
    }

    @Test
    fun commandCorrectionMemory_persistsSanitizesAndClears() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repo = PreferencesRepository(ctx)
        repo.clearCommandCorrections()

        assertTrue(repo.saveCommandCorrection("abre zap", "abre o whatsapp"))
        assertEquals("abre o whatsapp", repo.resolveCommandCorrection("Abre Zap!"))
        assertEquals(1, repo.getAllCommandCorrections().size)

        // Deve rejeitar valores com segredos/tokens
        assertFalse(repo.saveCommandCorrection("meu token", "Bearer abcdefghijklmnopqrstuvwxyz123456"))
        assertFalse(repo.saveCommandCorrection("chave", "api_key=AIzaSyDummyKey123456789012345678"))
        assertEquals(1, repo.getAllCommandCorrections().size)

        assertTrue(repo.clearCommandCorrections())
        assertEquals(0, repo.getAllCommandCorrections().size)
        assertNull(repo.resolveCommandCorrection("abre zap"))
        assertNotNull(repo.settings.value.cloudflareConnectionStatus)
    }
}
