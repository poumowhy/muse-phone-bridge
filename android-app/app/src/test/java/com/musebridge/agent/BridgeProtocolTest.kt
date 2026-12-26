package com.musebridge.agent

import com.musebridge.agent.protocol.BridgeErrorCodes
import com.musebridge.agent.protocol.BridgeJson
import com.musebridge.agent.protocol.DeviceInfoPayload
import com.musebridge.agent.protocol.DeviceStateEvent
import com.musebridge.agent.protocol.DeviceStatusPayload
import com.musebridge.agent.protocol.PressKeys
import com.musebridge.agent.protocol.RpcRequest
import com.musebridge.agent.protocol.RpcResponse
import com.musebridge.agent.protocol.UiNodeDto
import com.musebridge.agent.protocol.WorkflowStatusDto
import com.musebridge.agent.protocol.WorkflowStep
import com.musebridge.agent.protocol.WorkflowStepResultDto
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeProtocolTest {

    @Test
    fun errorCodesMatchGatewayProtocol() {
        assertEquals(
            setOf(
                "LOCKED_BY_USER",
                "ABORTED_BY_USER",
                "PROTECTED_PACKAGE",
                "SERVICE_DISABLED",
                "TIMEOUT",
                "INVALID_PARAMS",
                "INTERNAL",
                "DEVICE_OFFLINE",
            ),
            BridgeErrorCodes.ALL,
        )
    }

    @Test
    fun allEightWorkflowStepsRoundTripWithActionDiscriminator() {
        val cases: List<Pair<String, WorkflowStep>> = listOf(
            "launch_app" to WorkflowStep.LaunchApp(packageName = "com.android.deskclock"),
            "wait_for_text" to WorkflowStep.WaitForText(text = "Alarms", timeoutMs = 5_000L),
            "tap_text" to WorkflowStep.TapText(text = "Settings", index = 1),
            "tap" to WorkflowStep.Tap(x = 540.5, y = 1200.25, durationMs = 60L),
            "swipe" to WorkflowStep.Swipe(
                startX = 500.0,
                startY = 1600.0,
                endX = 500.0,
                endY = 400.0,
                durationMs = 320L,
            ),
            "input_text" to WorkflowStep.InputText(
                text = "hello world",
                resourceId = "com.example:id/search",
                clearFirst = true,
            ),
            "press_key" to WorkflowStep.PressKey(key = PressKeys.HOME),
            "sleep" to WorkflowStep.Sleep(durationMs = 1_500L),
        )

        for ((expectedAction, step) in cases) {
            val encoded = BridgeJson.encodeToString<WorkflowStep>(step)
            val jsonObj = BridgeJson.parseToJsonElement(encoded).jsonObject
            assertEquals(expectedAction, jsonObj["action"]?.jsonPrimitive?.content)

            val decoded = BridgeJson.decodeFromString<WorkflowStep>(encoded)
            assertEquals(step, decoded)
        }
    }

    @Test
    fun workflowStepDecodesMinimalGatewayJsonAndOmitsNullOptionalsOnEncode() {
        val launchJson = """{"action":"launch_app","appName":"Clock"}"""
        val decodedLaunch = BridgeJson.decodeFromString<WorkflowStep>(launchJson)
        assertEquals(WorkflowStep.LaunchApp(packageName = null, appName = "Clock"), decodedLaunch)

        val reencodedLaunch = BridgeJson.encodeToString<WorkflowStep>(decodedLaunch)
        val launchObj = BridgeJson.parseToJsonElement(reencodedLaunch).jsonObject
        assertFalse(launchObj.containsKey("packageName"))
        assertEquals("Clock", launchObj["appName"]?.jsonPrimitive?.content)

        val inputJson = """{"action":"input_text","text":"abc"}"""
        val decodedInput = BridgeJson.decodeFromString<WorkflowStep>(inputJson)
        assertEquals(WorkflowStep.InputText(text = "abc"), decodedInput)
        val inputObj = BridgeJson.parseToJsonElement(
            BridgeJson.encodeToString<WorkflowStep>(decodedInput),
        ).jsonObject
        assertFalse(inputObj.containsKey("resourceId"))
        assertFalse(inputObj.containsKey("clearFirst"))
    }

    @Test
    fun rpcRequestDecodesGatewayFrameAndIgnoresUnknownKeys() {
        val raw = """{"id":"req-1","method":"tap","params":{"x":100,"y":200},"timeoutMs":15000,"extra":true}"""
        val req = BridgeJson.decodeFromString<RpcRequest>(raw)
        assertEquals("req-1", req.id)
        assertEquals("tap", req.method)
        assertEquals("100", req.params["x"]?.jsonPrimitive?.content)
        assertEquals("200", req.params["y"]?.jsonPrimitive?.content)
        assertEquals(15_000L, req.timeoutMs)

        val minimal = BridgeJson.decodeFromString<RpcRequest>("""{"id":"req-2","method":"status","params":{}}""")
        assertNull(minimal.timeoutMs)
        assertTrue(minimal.params.isEmpty())
    }

    @Test
    fun rpcResponseRoundTripsSuccessAndFailureWithoutOpposingNullField() {
        val okResponse = RpcResponse.success(
            id = "req-1",
            result = buildJsonObject { put("tapped", JsonPrimitive(true)) },
        )
        val okJson = BridgeJson.encodeToString(okResponse)
        val okObj = BridgeJson.parseToJsonElement(okJson).jsonObject
        assertEquals("true", okObj["ok"]?.jsonPrimitive?.content)
        assertFalse(okObj.containsKey("error"))
        assertEquals(okResponse, BridgeJson.decodeFromString<RpcResponse>(okJson))

        val emptyOk = BridgeJson.decodeFromString<RpcResponse>("""{"id":"req-2","ok":true}""")
        assertTrue(emptyOk.ok)
        assertNull(emptyOk.result)
        assertNull(emptyOk.error)

        val errResponse = RpcResponse.failure(
            id = "req-3",
            code = BridgeErrorCodes.LOCKED_BY_USER,
            message = "Emergency stop is active",
        )
        val errJson = BridgeJson.encodeToString(errResponse)
        val errObj = BridgeJson.parseToJsonElement(errJson).jsonObject
        assertEquals("false", errObj["ok"]?.jsonPrimitive?.content)
        assertFalse(errObj.containsKey("result"))
        assertEquals(errResponse, BridgeJson.decodeFromString<RpcResponse>(errJson))
    }

    @Test
    fun deviceStateEventAndStatusPayloadMatchGatewayWireNames() {
        val event = DeviceStateEvent(
            payload = DeviceInfoPayload(
                deviceId = "dev-01",
                model = "Pixel 8",
                androidVersion = "14",
                screenWidth = 1080,
                screenHeight = 2400,
                accessibilityEnabled = true,
                lockedByUser = false,
                lastSeen = "2026-12-26T11:00:00Z",
            ),
        )
        val eventJson = BridgeJson.encodeToString(event)
        val eventObj = BridgeJson.parseToJsonElement(eventJson).jsonObject
        assertEquals("device_state", eventObj["type"]?.jsonPrimitive?.content)
        assertEquals(event, BridgeJson.decodeFromString<DeviceStateEvent>(eventJson))

        val status = DeviceStatusPayload(
            deviceId = "dev-01",
            model = "Pixel 8",
            androidVersion = "14",
            foregroundPackage = null,
            isProtected = true,
            screenWidth = 1080,
            screenHeight = 2400,
            accessibilityEnabled = true,
            lockedByUser = true,
        )
        val statusJson = BridgeJson.encodeToString(status)
        val statusObj = BridgeJson.parseToJsonElement(statusJson).jsonObject
        assertEquals("true", statusObj["protected"]?.jsonPrimitive?.content)
        assertFalse(statusObj.containsKey("foregroundPackage"))
        assertFalse(statusObj.containsKey("lastSeen"))
        assertEquals(status, BridgeJson.decodeFromString<DeviceStatusPayload>(statusJson))
    }

    @Test
    fun uiNodeAndWorkflowStatusRoundTrip() {
        val node = UiNodeDto(
            nodeId = "n0",
            text = "OK",
            desc = "Confirm",
            resourceId = "android:id/button1",
            className = "android.widget.Button",
            bounds = listOf(100, 200, 300, 280),
            center = listOf(200, 240),
            clickable = true,
            editable = false,
            scrollable = false,
        )
        val nodeJson = BridgeJson.encodeToString(node)
        assertEquals(node, BridgeJson.decodeFromString<UiNodeDto>(nodeJson))

        val status = WorkflowStatusDto(
            workflowId = "wf-1",
            status = "running",
            completedSteps = 1,
            totalSteps = 2,
            results = listOf(
                WorkflowStepResultDto(
                    index = 0,
                    action = "launch_app",
                    ok = true,
                    message = "Launched",
                    durationMs = 120L,
                ),
            ),
            startedAtMs = 1_000L,
            updatedAtMs = 1_120L,
        )
        val statusJson = BridgeJson.encodeToString(status)
        assertEquals(status, BridgeJson.decodeFromString<WorkflowStatusDto>(statusJson))
    }
}
