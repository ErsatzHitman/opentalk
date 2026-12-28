package com.opentalk.android.testing

import com.opentalk.android.api.LlmModelInfo
import com.opentalk.android.api.LlmProviderInfo
import com.opentalk.android.api.Registries
import com.opentalk.android.api.SttModelInfo
import com.opentalk.android.api.SttProviderInfo
import com.opentalk.android.model.AiCleanupConfig
import com.opentalk.android.model.BubblePrefs
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.Snippet
import com.opentalk.android.model.SttConfig
import java.io.File

object Fixtures {
    /**
     * Every field set to a non-default value, every map non-empty, every optional present, Android-only keys set.
     * `toCoreJson()` of this config is `testdata/core_config_full.json` (the contract shared with Rust).
     */
    fun fullyPopulatedConfig(): OtConfig = OtConfig(
        version = 2,
        theme = "dark",
        audioCues = false,
        pauseMedia = false,
        autoPaste = false,
        keepInClipboard = true,
        smartSpacing = false,
        showAppBubble = false,
        language = "de",
        micDeviceAndroid = 7,
        micDeviceKey = "3|USB mic|usb-1",
        activationMode = "hold",
        stt = SttConfig(
            engine = "local",
            localModel = "base.en",
            provider = "groq",
            models = mapOf("openai" to "gpt-4o-transcribe", "groq" to "whisper-large-v3"),
            preferStreaming = true,
            customBaseUrl = "https://stt.example.com/v1",
            customModel = "my-whisper",
            cortiEnvironment = "eu",
            cortiTenant = "acme",
            timeoutMs = 45_000,
        ),
        fillerMode = "aggressive",
        fuzzyDictionary = false,
        spokenLineBreaks = true,
        aiCleanup = AiCleanupConfig(
            enabled = true,
            provider = "anthropic",
            models = mapOf("anthropic" to "claude-haiku-4-5", "openai" to "gpt-4o-mini"),
            rewriteModels = mapOf("anthropic" to "claude-sonnet-4-5"),
            rewriteAzureDeployment = "rw-deploy",
            customBaseUrl = "http://localhost:11434/v1",
            customPrompt = "Fix grammar only.",
            timeoutMs = 6_000,
            rewriteEnabled = false,
            rewriteTimeoutMs = 20_000,
            azureEndpoint = "https://res.openai.azure.com",
            azureDeployment = "gpt-deploy",
            azureApiVersion = "2025-04-01-preview",
            azureModel = "gpt-5-mini",
            bedrockRegion = "eu-west-1",
            vertexProject = "proj-1",
            vertexLocation = "europe-west4",
        ),
        rewriteTrigger = "make it shorter",
        dictionary = listOf("OpenTalk", "Kubernetes", "Zo\u00eb"),
        snippets = listOf(Snippet("my email", "me@example.com"), Snippet("sig", "Best,\nAlex")),
        historyEnabled = false,
        historyRetentionDays = 30,
        keepFailedAudio = false,
        saveDiscarded = true,
        bubble = BubblePrefs(
            enabled = true,
            visible = false,
            sizeDp = 56,
            opacity = 0.75f,
            edge = "left",
            yFraction = 0.25f,
            startOnBoot = true,
            haptics = false,
            onboardingDone = true,
        ),
    )

    /** A small registry in the shape `TextCore.registries()` returns (the real one comes from Rust). */
    fun registries(): Registries = Registries(
        stt = listOf(
            SttProviderInfo(
                id = "openai", name = "OpenAI", secretName = "openai", keyUrl = "https://platform.openai.com/api-keys",
                models = listOf(
                    SttModelInfo("gpt-4o-mini-transcribe", "GPT-4o mini Transcribe", "Fast", streaming = false, streamingOnly = false),
                    SttModelInfo("whisper-1", "Whisper", "Classic", streaming = false, streamingOnly = false),
                ),
                defaultModel = "gpt-4o-mini-transcribe",
            ),
            SttProviderInfo(
                id = "gemini", name = "Gemini", secretName = "gemini", keyUrl = "https://aistudio.google.com/apikey",
                models = listOf(
                    SttModelInfo("gemini-3.5-transcribe", "Gemini 3.5 Transcribe", "Batch", streaming = false, streamingOnly = false),
                    SttModelInfo("gemini-3.5-transcribe-live", "Gemini 3.5 Live", "Live", streaming = true, streamingOnly = true),
                ),
                defaultModel = "gemini-3.5-transcribe",
            ),
            SttProviderInfo(
                id = "assemblyai", name = "AssemblyAI", secretName = "assemblyai", keyUrl = "https://www.assemblyai.com/dashboard",
                models = listOf(SttModelInfo("universal-streaming-english", "Universal Streaming", "Streaming", streaming = true, streamingOnly = true)),
                defaultModel = "universal-streaming-english",
            ),
            SttProviderInfo(
                id = "groq", name = "Groq", secretName = "groq", keyUrl = "https://console.groq.com/keys",
                models = listOf(SttModelInfo("whisper-large-v3-turbo", "Whisper Large v3 Turbo", "", streaming = false, streamingOnly = false)),
                defaultModel = "whisper-large-v3-turbo",
            ),
            SttProviderInfo(
                id = "custom", name = "Custom", secretName = "custom_stt", keyUrl = "",
                models = emptyList(), defaultModel = "",
            ),
        ),
        llm = listOf(
            LlmProviderInfo(
                id = "openai", name = "OpenAI", baseUrl = "https://api.openai.com/v1", secretName = "openai",
                keyUrl = "https://platform.openai.com/api-keys", enterprise = false,
                models = listOf(LlmModelInfo("gpt-5-nano", "gpt-5-nano"), LlmModelInfo("gpt-5-mini", "gpt-5-mini")),
                defaultModel = "gpt-5-nano",
            ),
            LlmProviderInfo(
                id = "anthropic", name = "Anthropic", baseUrl = "https://api.anthropic.com/v1", secretName = "anthropic",
                keyUrl = "https://console.anthropic.com/settings/keys", enterprise = false,
                models = listOf(LlmModelInfo("claude-haiku-4-5", "Claude Haiku 4.5")),
                defaultModel = "claude-haiku-4-5",
            ),
            LlmProviderInfo(
                id = "openrouter", name = "OpenRouter", baseUrl = "https://openrouter.ai/api/v1", secretName = "openrouter",
                keyUrl = "https://openrouter.ai/keys", enterprise = false,
                models = listOf(LlmModelInfo("google/gemma-4-31b-it:free", "Gemma 4 31B")),
                defaultModel = "google/gemma-4-31b-it:free",
            ),
        ),
    )

    /** `android/testdata` (the Gradle test task passes the absolute path as system property `opentalk.testdata`). */
    fun testdataDir(): File = File(requireNotNull(System.getProperty("opentalk.testdata")) { "opentalk.testdata is not set" })

    fun testdata(name: String): String = File(testdataDir(), name).readText(Charsets.UTF_8)

    /** The `android` folder, for tests that read sources of the Rust crate or golden pictures. */
    fun androidDir(): File = File(requireNotNull(System.getProperty("opentalk.androidDir")) { "opentalk.androidDir is not set" })
}
