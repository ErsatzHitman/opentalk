package com.opentalk.android.stt

import com.opentalk.android.api.CoreException
import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.Registries
import com.opentalk.android.api.SecretStore
import com.opentalk.android.api.SttProvider
import com.opentalk.android.api.SttService
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript
import com.opentalk.android.model.sttModel
import com.opentalk.android.stt.providers.CortiProvider
import com.opentalk.android.stt.providers.CustomProvider
import com.opentalk.android.stt.providers.DeepgramProvider
import com.opentalk.android.stt.providers.GeminiProvider
import com.opentalk.android.stt.providers.GroqProvider
import com.opentalk.android.stt.providers.MistralProvider
import com.opentalk.android.stt.providers.OpenAiProvider
import com.opentalk.android.stt.providers.OpenRouterProvider
import com.opentalk.android.stt.providers.TinfoilProvider
import com.opentalk.android.stt.providers.XaiProvider
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.SecretNames
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * Dispatch (port of `stt/mod.rs:185-217`): streaming-only check, empty-audio check, key lookup, the provider call,
 * trimmed-empty and dictionary-echo checks (Package 2). Android has no streaming: `OtConfig.sttModel` never selects a
 * streaming-only model, a provider without any batch model (AssemblyAI) is reported by [preflight] before recording
 * starts, and a streaming-only model that still reaches [transcribe] fails with `STREAMING_ONLY` without a request.
 */
class DefaultSttService(
    private val http: HttpTransport,
    private val secrets: SecretStore,
    private val core: TextCore,
    private val providers: Map<SttProviderId, SttProvider> = defaultProviders(http),
) : SttService {

    override suspend fun transcribe(audio: PcmAudio, cfg: OtConfig): Transcript {
        val reg = registries()
        val id = providerId(cfg) ?: throw setUpSpeechToText()
        val name = id.displayName
        val model = cfg.sttModel(reg)
        if (isStreamingOnly(reg, id, model)) throw SttErrors.streamingOnly(name, model)
        if (audio.isEmpty) throw SttErrors.noSpeech()
        val provider = providers[id] ?: throw SttErrors.streamingOnly(name, model)

        val hints = hints(cfg)
        val opts = SttOptions(
            model = model,
            language = SttPrompt.languageOrNull(cfg.language),
            hints = hints,
            timeoutMs = if (cfg.stt.timeoutMs <= 0) SttLimits.DEFAULT_TIMEOUT_MS else cfg.stt.timeoutMs,
        )
        val creds = credentials(id, reg, cfg)
        val secretValues = listOfNotNull(creds.apiKey, creds.extra["client_secret"])
        val started = System.nanoTime()
        val transcript = try {
            provider.transcribe(Wav.encode(audio.samples), opts, creds, cfg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SttException) {
            throw SttErrors.scrub(e, secretValues)
        } catch (e: HttpException) {
            throw SttErrors.fromTransport(name, id.selfHosted, e, secretValues)
        } catch (e: RuntimeException) {
            OtLog.e(TAG, "$name transcription crashed: ${e.javaClass.simpleName}")
            throw SttException(
                SttErrorCode.OTHER,
                SttErrors.messageFor(SttErrorCode.OTHER, name, null, id.selfHosted),
                e.javaClass.simpleName,
            )
        }
        OtLog.d(TAG, "stt ${id.wire} $model -> ${transcript.text.length} chars in ${(System.nanoTime() - started) / 1_000_000} ms")

        val text = transcript.text.trim()
        if (text.isEmpty()) throw SttErrors.noSpeech()
        // Whisper-family models sometimes answer with the dictionary prompt itself on near-silence.
        // Corti is sent no dictionary, so it cannot echo one.
        if (id != SttProviderId.CORTI && hints.isNotEmpty() && isEcho(text, hints, id, model)) throw SttErrors.noSpeech()
        return transcript.copy(text = text)
    }

    override fun preflight(cfg: OtConfig): SttException? {
        if (cfg.stt.engine == "local") return null // the on-device recognizer needs no cloud setup
        val reg = registries()
        val id = providerId(cfg) ?: return setUpSpeechToText()
        val name = id.displayName
        if (noBatchModel(reg, id)) {
            return SttException(
                SttErrorCode.NOT_CONFIGURED,
                SttErrors.messageFor(SttErrorCode.STREAMING_ONLY, name, null, false),
                "$name has no batch model",
            )
        }
        val creds = credentials(id, reg, cfg)
        return when (id) {
            SttProviderId.CUSTOM -> try {
                CustomProvider.resolveEndpoint(cfg.stt.customBaseUrl, cfg.sttModel(reg))
                null
            } catch (e: SttException) {
                SttException(SttErrorCode.NOT_CONFIGURED, e.userMessage, e.detail)
            }
            SttProviderId.CORTI ->
                if (creds.apiKey == null || creds.extra["client_secret"] == null) SttErrors.notConfigured(name) else null
            else -> if (creds.apiKey == null) SttErrors.notConfigured(name) else null
        }
    }

    override fun prewarm(cfg: OtConfig) {
        if (cfg.stt.engine == "local") return
        val reg = registries()
        val id = providerId(cfg) ?: return
        if (noBatchModel(reg, id) || isStreamingOnly(reg, id, cfg.sttModel(reg))) return
        val url = when (id) {
            SttProviderId.OPENAI -> OpenAiProvider.BASE
            SttProviderId.GROQ -> GroqProvider.BASE
            SttProviderId.XAI -> XaiProvider.BASE
            SttProviderId.MISTRAL -> MistralProvider.BASE
            SttProviderId.GEMINI -> GeminiProvider.BASE
            SttProviderId.DEEPGRAM -> DeepgramProvider.BASE
            SttProviderId.TINFOIL -> TinfoilProvider.BASE
            SttProviderId.OPENROUTER -> OpenRouterProvider.BASE
            SttProviderId.CUSTOM -> CustomProvider.prewarmUrl(cfg.stt.customBaseUrl)
            SttProviderId.CORTI -> CortiProvider.prewarmUrl(cfg.stt.cortiEnvironment, cfg.stt.cortiTenant)
            SttProviderId.ASSEMBLYAI -> null
        }
        if (url != null) http.prewarm(url)
    }

    /** The Settings "Test transcription": the bundled WAV through the full dispatch of the active provider. */
    override suspend fun testSample(cfg: OtConfig, sampleWav: ByteArray): Transcript {
        val samples = Wav.decode(sampleWav)
            ?: throw SttException(SttErrorCode.OTHER, "The bundled test sample is unreadable.", "not a PCM16 mono 16 kHz WAV")
        return transcribe(PcmAudio(samples), cfg)
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private fun registries(): Registries = try {
        core.registries()
    } catch (e: CoreException) {
        OtLog.w(TAG, "registries unavailable: ${e.javaClass.simpleName}")
        Registries(emptyList(), emptyList())
    }

    private fun hints(cfg: OtConfig): List<String> = try {
        core.hintWords(cfg.dictionary, cfg.snippets)
    } catch (e: CoreException) {
        OtLog.w(TAG, "hint words unavailable: ${e.javaClass.simpleName}")
        emptyList()
    }

    private fun isEcho(text: String, hints: List<String>, id: SttProviderId, model: String): Boolean = try {
        val prompt = core.buildSttPrompt(hints, SttPrompt.promptLimit(id == SttProviderId.GROQ, model))
        core.isPromptEcho(text, prompt)
    } catch (e: CoreException) {
        false
    }

    private fun providerId(cfg: OtConfig): SttProviderId? = SttProviderId.fromWire(cfg.stt.provider.trim().lowercase(Locale.ROOT))

    private fun setUpSpeechToText() = SttException(SttErrorCode.NOT_CONFIGURED, "Set up speech-to-text", "unknown speech provider")

    private fun isStreamingOnly(reg: Registries, id: SttProviderId, model: String): Boolean =
        id == SttProviderId.ASSEMBLYAI ||
            reg.stt.firstOrNull { it.id == id.wire }?.models?.firstOrNull { it.id == model }?.streamingOnly == true

    /** True when the provider offers no batch model at all (AssemblyAI). */
    private fun noBatchModel(reg: Registries, id: SttProviderId): Boolean {
        if (id == SttProviderId.ASSEMBLYAI) return true
        val models = reg.stt.firstOrNull { it.id == id.wire }?.models.orEmpty()
        return models.isNotEmpty() && models.all { it.streamingOnly }
    }

    private fun credentials(id: SttProviderId, reg: Registries, cfg: OtConfig): SttCredentials {
        fun read(name: String) = secrets.get(name)?.trim()?.takeIf { it.isNotEmpty() }
        val extra = if (id == SttProviderId.CORTI) {
            buildMap {
                put("environment", cfg.stt.cortiEnvironment.trim().lowercase(Locale.ROOT))
                put("tenant", cfg.stt.cortiTenant.trim())
                read(SecretNames.CORTI_CLIENT_SECRET)?.let { put("client_secret", it) }
            }
        } else {
            emptyMap()
        }
        return SttCredentials(read(secretName(id, reg)), extra)
    }

    private fun secretName(id: SttProviderId, reg: Registries): String =
        reg.stt.firstOrNull { it.id == id.wire }?.secretName?.takeIf { it.isNotEmpty() } ?: when (id) {
            SttProviderId.OPENAI -> SecretNames.OPENAI
            SttProviderId.GROQ -> SecretNames.GROQ
            SttProviderId.XAI -> SecretNames.XAI
            SttProviderId.MISTRAL -> SecretNames.MISTRAL
            SttProviderId.GEMINI -> SecretNames.GEMINI
            SttProviderId.DEEPGRAM -> SecretNames.DEEPGRAM
            SttProviderId.ASSEMBLYAI -> SecretNames.ASSEMBLYAI
            SttProviderId.CORTI -> SecretNames.CORTI_CLIENT_ID
            SttProviderId.TINFOIL -> SecretNames.TINFOIL
            SttProviderId.OPENROUTER -> SecretNames.OPENROUTER
            SttProviderId.CUSTOM -> SecretNames.CUSTOM_STT
        }

    companion object {
        private const val TAG = "SttService"

        /** One stateless provider per batch row of PLAN 10.2 (AssemblyAI has none). */
        fun defaultProviders(http: HttpTransport): Map<SttProviderId, SttProvider> = listOf<SttProvider>(
            OpenAiProvider(http), GroqProvider(http), XaiProvider(http), MistralProvider(http), GeminiProvider(http),
            DeepgramProvider(http), TinfoilProvider(http), OpenRouterProvider(http), CustomProvider(http), CortiProvider(http),
        ).associateBy { it.id }
    }
}
