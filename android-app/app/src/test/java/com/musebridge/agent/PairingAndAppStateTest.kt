package com.musebridge.agent

import com.musebridge.agent.protocol.BridgeErrorCodes
import com.musebridge.agent.safety.KeyValueStore
import com.musebridge.agent.ui.AppConnectionState
import com.musebridge.agent.ui.AppStateStore
import com.musebridge.agent.ui.AuditOutcomeKind
import com.musebridge.agent.ui.PairingConfig
import com.musebridge.agent.ui.PairingConfigParser
import com.musebridge.agent.ui.PairingParseResult
import com.musebridge.agent.ui.classifyAuditOutcome
import com.musebridge.agent.ui.maskToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingAndAppStateTest {

    private class InMemoryKeyValueStore : KeyValueStore {
        private val booleans = mutableMapOf<String, Boolean>()
        private val strings = mutableMapOf<String, String>()
        private val stringSets = mutableMapOf<String, Set<String>>()

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            booleans[key] ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            booleans[key] = value
        }

        override fun getString(key: String, defaultValue: String?): String? =
            strings[key] ?: defaultValue

        override fun putString(key: String, value: String?) {
            if (value == null) {
                strings.remove(key)
            } else {
                strings[key] = value
            }
        }

        override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
            stringSets[key]?.toSet() ?: defaultValue?.toSet()

        override fun putStringSet(key: String, value: Set<String>) {
            stringSets[key] = value.toSet()
        }

        override fun remove(key: String) {
            booleans.remove(key)
            strings.remove(key)
            stringSets.remove(key)
        }
    }

    @Test
    fun parsesStandaloneAndroidAppConfig() {
        val raw = """
            {
              "wsUrl": "wss://bridge.example.com/ws/device",
              "deviceId": "phone-01",
              "deviceToken": "super-secret-device-token"
            }
        """.trimIndent()

        val result = PairingConfigParser.parse(raw)
        assertTrue(result is PairingParseResult.Success)
        val config = (result as PairingParseResult.Success).config
        assertEquals("wss://bridge.example.com/ws/device", config.wsUrl)
        assertEquals("phone-01", config.deviceId)
        assertEquals("super-secret-device-token", config.deviceToken)
        assertFalse(config.toString().contains("super-secret-device-token"))
    }

    @Test
    fun parsesFullPairCliJsonBundle() {
        val raw = """
            {
              "androidAppConfig": {
                "wsUrl": "ws://127.0.0.1:8787/ws/device",
                "deviceId": "uuid-1234",
                "deviceToken": "tok-abcdef123456"
              },
              "museConnector": {
                "transport": "streamable_http",
                "url": "http://127.0.0.1:8787/mcp",
                "bearerToken": "mcp-token-ignored"
              }
            }
        """.trimIndent()

        val result = PairingConfigParser.parse(raw)
        assertTrue(result is PairingParseResult.Success)
        val config = (result as PairingParseResult.Success).config
        assertEquals("ws://127.0.0.1:8787/ws/device", config.wsUrl)
        assertEquals("uuid-1234", config.deviceId)
        assertEquals("tok-abcdef123456", config.deviceToken)
    }

    @Test
    fun rejectsInvalidPairingPayloadsWithoutLeakingSecrets() {
        val secret = "do-not-leak-token-value"
        val invalidPayloads = listOf(
            "",
            "not-json",
            "[]",
            """{"androidAppConfig":"bad"}""",
            """{"wsUrl":"https://bridge.example.com/ws/device","deviceId":"d1","deviceToken":"$secret"}""",
            """{"wsUrl":"wss:///ws/device","deviceId":"d1","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://bad host/ws/device","deviceId":"d1","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"   ","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"phone 01","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"phone\t01","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"phone\n01","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"phone\u000001","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"phone\u007F01","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"小米手机01","deviceToken":"$secret"}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":"d1","deviceToken":""}""",
            """{"wsUrl":"wss://ok.example/ws/device","deviceId":123,"deviceToken":"$secret"}""",
        )

        for (payload in invalidPayloads) {
            val result = PairingConfigParser.parse(payload)
            assertTrue("Expected failure for: $payload", result is PairingParseResult.Error)
            val error = (result as PairingParseResult.Error).message
            assertFalse("Error leaked secret token: $error", error.contains(secret))
        }
    }

    @Test
    fun appStateStorePersistsImportsAndClearsCredentialsWhileKeepingDeviceId() {
        val kv = InMemoryKeyValueStore()
        kv.putString(AppStateStore.DEFAULT_DEVICE_ID_KEY, "initial-device-id")

        val store = AppStateStore(kv)
        assertEquals("initial-device-id", store.currentState().deviceId)
        assertFalse(store.currentState().isConfigured)

        val validJson = """
            {
              "wsUrl": "wss://relay.example.com/ws/device",
              "deviceId": "imported-device-id",
              "deviceToken": "secret-token-xyz9"
            }
        """.trimIndent()
        val imported = store.importPairingJson(validJson)
        assertTrue(imported is PairingParseResult.Success)
        assertEquals("imported-device-id", kv.getString(AppStateStore.DEFAULT_DEVICE_ID_KEY, null))

        // Invalid import must not clobber existing persisted state.
        val badImport = store.importPairingJson("""{"wsUrl":"ftp://invalid","deviceId":"x","deviceToken":"y"}""")
        assertTrue(badImport is PairingParseResult.Error)

        val reloaded = AppStateStore(kv)
        val state = reloaded.currentState()
        assertTrue(state.isConfigured)
        assertEquals("wss://relay.example.com/ws/device", state.wsUrl)
        assertEquals("imported-device-id", state.deviceId)
        assertEquals("secret-token-xyz9", state.deviceToken)
        assertFalse(state.toString().contains("secret-token-xyz9"))

        reloaded.clearCredentials()
        val cleared = reloaded.currentState()
        assertFalse(cleared.isConfigured)
        assertEquals("", cleared.wsUrl)
        assertEquals("", cleared.deviceToken)
        assertEquals("imported-device-id", cleared.deviceId)
        assertFalse(
            AppConnectionState("wss://a", "d", "secret-token-xyz9")
                .toString()
                .contains("secret-token-xyz9"),
        )
    }

    @Test
    fun maskTokenHandlesShortEmptyAndLongValues() {
        assertEquals("", maskToken("   "))
        assertEquals("••••", maskToken("1234"))
        assertEquals("••••••••", maskToken("12345678"))
        assertEquals("abcd••••wxyz", maskToken("abcd123456wxyz"))
        assertEquals(
            PairingConfig("wss://a", "d", "tok").copy(deviceId = "d2").deviceId,
            "d2",
        )
    }

    @Test
    fun classifyAuditOutcomeHandlesSuccessAllBridgeErrorCodesAndNeutral() {
        assertEquals(AuditOutcomeKind.SUCCESS, classifyAuditOutcome("ok"))
        assertEquals(AuditOutcomeKind.SUCCESS, classifyAuditOutcome("OK"))
        assertEquals(AuditOutcomeKind.SUCCESS, classifyAuditOutcome(" success "))

        assertEquals(8, BridgeErrorCodes.ALL.size)
        for (code in BridgeErrorCodes.ALL) {
            assertEquals(
                "Expected ERROR for canonical code $code",
                AuditOutcomeKind.ERROR,
                classifyAuditOutcome(code),
            )
            assertEquals(
                "Expected ERROR for lowercase code $code",
                AuditOutcomeKind.ERROR,
                classifyAuditOutcome(code.lowercase()),
            )
        }

        assertEquals(AuditOutcomeKind.ERROR, classifyAuditOutcome("blocked"))
        assertEquals(AuditOutcomeKind.ERROR, classifyAuditOutcome("failed_to_send"))
        assertEquals(AuditOutcomeKind.ERROR, classifyAuditOutcome("network error"))

        assertEquals(AuditOutcomeKind.NEUTRAL, classifyAuditOutcome(""))
        assertEquals(AuditOutcomeKind.NEUTRAL, classifyAuditOutcome("   "))
        assertEquals(AuditOutcomeKind.NEUTRAL, classifyAuditOutcome("pending"))
    }
}
