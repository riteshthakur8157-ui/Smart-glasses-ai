package com.example.ai

import com.example.BuildConfig

enum class AiProviderType(
    val wireId: String,
    val displayName: String,
    val integrationType: String,
    val endpointVersion: String
) {
    FIREBASE_AI_LOGIC(
        wireId = "firebase_ai_logic",
        displayName = "Firebase AI Logic",
        integrationType = "Firebase SDK (App Check)",
        endpointVersion = "Firebase AI SDK"
    ),
    GEMINI_DEVELOPER_API(
        wireId = "gemini_developer_api",
        displayName = "Gemini Developer API",
        integrationType = "Direct REST Integration",
        endpointVersion = "v1beta"
    );

    companion object {
        fun fromWire(raw: String?): AiProviderType =
            entries.firstOrNull { it.wireId.equals(raw?.trim(), ignoreCase = true) }
                ?: FIREBASE_AI_LOGIC
    }
}

data class AiModelSpec(
    val id: String,
    val displayName: String,
    val provider: AiProviderType,
    val summary: String
)

object EvaModelCatalog {
    val firebaseModels: List<AiModelSpec> = listOf(
        AiModelSpec(
            id = "gemini-4-hydrogen",
            displayName = "Gemini 4 Hydrogen",
            provider = AiProviderType.FIREBASE_AI_LOGIC,
            summary = "Primary multimodal + vision model"
        ),
        AiModelSpec(
            id = "gemini-3.5-flash-lite",
            displayName = "Gemini 3.5 Flash Lite",
            provider = AiProviderType.FIREBASE_AI_LOGIC,
            summary = "Low-latency fast scan fallback"
        ),
        AiModelSpec(
            id = "gemini-3.8-flash",
            displayName = "Gemini 3.8 Flash",
            provider = AiProviderType.FIREBASE_AI_LOGIC,
            summary = "Balanced speed and reasoning"
        )
    )

    val developerApiModels: List<AiModelSpec> = listOf(
        AiModelSpec(
            id = "gemini-2.5-flash",
            displayName = "Gemini 2.5 Flash",
            provider = AiProviderType.GEMINI_DEVELOPER_API,
            summary = "Fast multimodal REST model"
        ),
        AiModelSpec(
            id = "gemini-2.5-flash-lite",
            displayName = "Gemini 2.5 Flash Lite",
            provider = AiProviderType.GEMINI_DEVELOPER_API,
            summary = "Lowest-latency REST model"
        ),
        AiModelSpec(
            id = "gemini-2.5-pro",
            displayName = "Gemini 2.5 Pro",
            provider = AiProviderType.GEMINI_DEVELOPER_API,
            summary = "High-accuracy complex reasoning"
        )
    )

    fun modelsFor(provider: AiProviderType, discoveredDevModels: List<String> = emptyList()): List<AiModelSpec> {
        if (provider == AiProviderType.FIREBASE_AI_LOGIC) return firebaseModels
        val curatedIds = developerApiModels.map { it.id }.toSet()
        val extra = discoveredDevModels
            .filter { it !in curatedIds && it.startsWith("gemini-", ignoreCase = true) }
            .take(8)
            .map { id ->
                AiModelSpec(
                    id = id,
                    displayName = id,
                    provider = AiProviderType.GEMINI_DEVELOPER_API,
                    summary = "Discovered via API"
                )
            }
        return developerApiModels + extra
    }

    fun defaultModelFor(provider: AiProviderType): String = when (provider) {
        AiProviderType.FIREBASE_AI_LOGIC -> "gemini-4-hydrogen"
        AiProviderType.GEMINI_DEVELOPER_API -> "gemini-2.5-flash"
    }
}

data class AiTuningConfig(
    val provider: AiProviderType = AiProviderType.FIREBASE_AI_LOGIC,
    val firebaseModelId: String = EvaModelCatalog.defaultModelFor(AiProviderType.FIREBASE_AI_LOGIC),
    val developerApiModelId: String = EvaModelCatalog.defaultModelFor(AiProviderType.GEMINI_DEVELOPER_API),
    val temperature: Float = 0.4f,
    val maxOutputTokens: Int = 4096,
    val timeoutSeconds: Int = 25,
    val retryCount: Int = 1,
    val autoScanIntervalSec: Int = 4,
    val speechLanguageTag: String = "auto"
) {
    val activeModelId: String
        get() = when (provider) {
            AiProviderType.FIREBASE_AI_LOGIC -> firebaseModelId
            AiProviderType.GEMINI_DEVELOPER_API -> developerApiModelId
        }
}

enum class ConnectionCheckState {
    NOT_TESTED,
    TESTING,
    CONNECTED,
    FAILED
}

data class ApiConnectionStatus(
    val state: ConnectionCheckState = ConnectionCheckState.NOT_TESTED,
    val message: String = "Not tested yet",
    val lastSuccessAtMs: Long? = null,
    val latencyMs: Long? = null,
    val discoveredModels: List<String> = emptyList(),
    val modelAvailable: Boolean? = null
)

data class AiSystemDiagnostics(
    val lastRequestStatus: String = "IDLE",
    val lastErrorMessage: String? = null,
    val lastActiveModelUsed: String? = null,
    val lastLatencyMs: Long? = null,
    val cameraXVersion: String = BuildConfig.CAMERAX_VERSION,
    val roomVersion: String = BuildConfig.ROOM_VERSION
)
