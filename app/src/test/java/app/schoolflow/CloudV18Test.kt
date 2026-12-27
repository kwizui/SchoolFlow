package app.schoolflow

import app.schoolflow.ai.*
import app.schoolflow.auth.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class CloudV18Test {

    @Test
    fun ownerKeyUsesStableGoogleUserIdNotEmailAndLocalChatSyncDefaultsOff() {
        val signedOut = AiSettingsState()
        assertEquals("local", signedOut.currentOwnerKey)
        assertFalse("Local AI chats must stay private by default", signedOut.cloudSyncLocalChatsConsent)

        val userA = AiSettingsState(
            account = AccountState(
                signedIn = true,
                userId = "usr-google-sub-001",
                email = "alice.old@gmail.com",
                displayName = "Alice",
                tier = SubscriptionTier.PRO
            )
        )
        val userARenamedEmail = userA.copy(
            account = userA.account.copy(email = "alice.new@gmail.com")
        )
        assertEquals("user:usr-google-sub-001", userA.currentOwnerKey)
        assertEquals(
            "Changing Google email must NOT change ownerKey or split user data",
            userA.currentOwnerKey,
            userARenamedEmail.currentOwnerKey
        )

        val userB = AiSettingsState(
            account = AccountState(
                signedIn = true,
                userId = "usr-google-sub-002",
                email = "bob@gmail.com",
                tier = SubscriptionTier.FREE
            )
        )
        assertNotEquals(userA.currentOwnerKey, userB.currentOwnerKey)
    }

    @Test
    fun storedSessionTokensRequireAccessRefreshAndUserId() {
        assertFalse(StoredSessionTokens().hasTokens)
        assertFalse(StoredSessionTokens(accessToken = "acc", refreshToken = "ref").hasTokens)
        assertTrue(
            StoredSessionTokens(
                accessToken = "acc",
                refreshToken = "ref",
                userId = "usr-1",
                googleSub = "sub-1",
                deviceId = "dev-1"
            ).hasTokens
        )
    }

    @Test
    fun googleAuthManagerComputesStandardSha256HexNonceDigest() {
        val mgr = GoogleAuthManager()
        val digest = mgr.sha256Hex("abc")
        assertEquals(64, digest.length)
        // Standard NIST FIPS 180-4 SHA-256 test vector for "abc"
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", digest)
    }

    @Test
    fun subscriptionTierQuotasAndExtendedAccessMatchV18Matrix() {
        assertEquals(25, AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.FREE)).localQuotaStatus().dailyLimit)
        assertEquals(80, AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.LITE)).localQuotaStatus().dailyLimit)
        assertEquals(250, AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.PRO)).localQuotaStatus().dailyLimit)
        assertEquals(600, AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.ULTRA)).localQuotaStatus().dailyLimit)
        assertTrue(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.LIFETIME)).localQuotaStatus().isUnlimited)
        assertTrue(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.DEVELOPER), developerServerVerified = true).localQuotaStatus().isUnlimited)

        assertFalse(AiSettingsState().hasExperimentalAccess)
        assertTrue(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.LITE)).hasExperimentalAccess)
        assertTrue(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.PRO)).hasExperimentalAccess)
        assertTrue(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.ULTRA)).hasExperimentalAccess)
        assertTrue(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.PRO)).hasManualReasoningAccess)
        assertFalse(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.LITE)).hasManualReasoningAccess)
    }

    @Test
    fun directGeminiClientForwardsBearerAuthAndProfileHeadersToGateway() = runBlocking {
        var capturedAuth = ""
        var capturedProfile = ""
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val t = thread(start = true, isDaemon = true) {
            server.accept().use { sock ->
                val raw = sock.getInputStream()
                val hdr = StringBuilder()
                var prev4 = 0
                while (true) {
                    val b = raw.read()
                    if (b == -1) break
                    hdr.append(b.toChar())
                    prev4 = (prev4 shl 8) or (b and 0xFF)
                    if (prev4 == 0x0D0A0D0A) break
                }
                var cl = 0
                hdr.toString().lines().forEach { line ->
                    val low = line.lowercase()
                    when {
                        low.startsWith("content-length:") -> cl = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        low.startsWith("authorization:") -> capturedAuth = line.substringAfter(":").trim()
                        low.startsWith("x-schoolflow-profile:") -> capturedProfile = line.substringAfter(":").trim()
                    }
                }
                val body = ByteArray(cl)
                var got = 0
                while (got < cl) {
                    val n = raw.read(body, got, cl - got)
                    if (n <= 0) break
                    got += n
                }
                val sse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Привет из 1.8\"}]}}]}\n\n"
                val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n\r\n$sse"
                sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
            }
        }
        try {
            val mgr = GeminiApiKeyManager(object : GeminiApiKeySource {
                override fun loadConfiguredKeys(): List<String> = emptyList()
            })
            val client = DirectGeminiApiClient(mgr).apply {
                apiBaseUrl = "http://127.0.0.1:$port"
            }
            val req = AiChatRequest(
                mode = AiMode.CLOUD,
                provider = AiProviderType.ANTHROPIC,
                profileId = "anthropic_claude_fable_5_2",
                profileDisplayName = "Claude Fable 5.2",
                modelId = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID,
                systemPrompt = "sys",
                reasoningLevel = ReasoningLevel.HIGH,
                messages = listOf(AiChatInputMessage("user", "hello"))
            )
            val done = client.streamChatWithTools(
                request = req,
                gatewayToken = "sf-access-token-xyz",
                profileIdHeader = "anthropic_claude_fable_5_2"
            ).toList().last() as AiStreamEvent.Done
            assertEquals("Привет из 1.8", done.fullText)
            t.join(5_000)
            assertEquals("Bearer sf-access-token-xyz", capturedAuth)
            assertEquals("anthropic_claude_fable_5_2", capturedProfile)
        } finally {
            runCatching { server.close() }
        }
    }
}
