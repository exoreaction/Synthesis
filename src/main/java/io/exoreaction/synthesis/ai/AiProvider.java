package io.exoreaction.synthesis.ai;

import io.exoreaction.synthesis.config.ConfigLoader;
import io.exoreaction.synthesis.config.CredentialStore;
import io.exoreaction.synthesis.config.SynthesisConfig;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Supported AI providers and their per-provider defaults.
 *
 * <p>{@code anthropic} uses the Anthropic SDK ({@link ClaudeClient}); {@code openai} and
 * {@code deepseek} speak the OpenAI Chat Completions protocol ({@link OpenAiClient}).
 * The {@code endpoint} config field can point the {@code openai} provider at any
 * OpenAI-compatible server. {@code cli} runs a local CLI ({@link CliAiClient}) and needs
 * no API key.
 */
public enum AiProvider {

    ANTHROPIC("anthropic", null,
            "claude-sonnet-4-5-20250929", "claude-haiku-4-5-20251001", "ANTHROPIC_API_KEY"),
    OPENAI("openai", "https://api.openai.com/v1",
            "gpt-5", "gpt-5-mini", "OPENAI_API_KEY"),
    DEEPSEEK("deepseek", "https://api.deepseek.com",
            "deepseek-v4-flash", "deepseek-v4-flash", "DEEPSEEK_API_KEY"),
    CLI("cli", null, null, null, null);

    private final String id;
    private final String defaultEndpoint;
    private final String defaultModel;
    private final String fastModel;
    private final String apiKeyName;

    AiProvider(String id, String defaultEndpoint, String defaultModel,
               String fastModel, String apiKeyName) {
        this.id = id;
        this.defaultEndpoint = defaultEndpoint;
        this.defaultModel = defaultModel;
        this.fastModel = fastModel;
        this.apiKeyName = apiKeyName;
    }

    /**
     * Resolves a provider from its config value. Unknown or missing values
     * fall back to {@link #ANTHROPIC} for backward compatibility.
     */
    public static AiProvider fromId(String id) {
        return Optional.ofNullable(id)
                .map(String::trim)
                .flatMap(value -> Arrays.stream(values())
                        .filter(provider -> provider.id.equalsIgnoreCase(value))
                        .findFirst())
                .orElse(ANTHROPIC);
    }

    /** Resolves the provider declared in the AI config (defaults to {@link #ANTHROPIC}). */
    public static AiProvider forConfig(SynthesisConfig.AiConfig config) {
        return fromId(config.getProvider());
    }

    /** True when any provider's API key resolves (environment or credential store). */
    public static boolean anyKeyAvailable() {
        return Arrays.stream(values()).anyMatch(provider -> provider.resolveApiKey().isPresent());
    }

    /**
     * True when AI generation can be served: any provider's API key resolves, or the
     * configured provider is otherwise available (a resolvable command for {@code cli}).
     *
     * @param config the AI configuration, or null to check API keys only
     */
    public static boolean anyAvailable(SynthesisConfig.AiConfig config) {
        return anyKeyAvailable() || (config != null && forConfig(config).isAvailable(config));
    }

    /**
     * Workspace variant of {@link #anyAvailable(SynthesisConfig.AiConfig)}: loads the workspace
     * config and falls back to an API-key-only check when it cannot be loaded.
     */
    public static boolean anyAvailable(Path workspaceRoot) {
        try {
            return anyAvailable(ConfigLoader.load(workspaceRoot).getAi());
        } catch (Exception e) {
            return anyKeyAvailable();
        }
    }

    /**
     * True when this provider can serve requests for the given config: its API key resolves,
     * or for {@code cli}, {@code ai.command} resolves to an executable.
     */
    public boolean isAvailable(SynthesisConfig.AiConfig config) {
        return this == CLI
                ? CliAiClient.isCommandAvailable(config.getCommand())
                : resolveApiKey().isPresent();
    }

    /** True when the provider supports image input ({@code cli} is text-only). */
    public boolean supportsVision() {
        return this != CLI;
    }

    public String id() { return id; }

    public String defaultEndpoint() { return defaultEndpoint; }

    /** Default model for general-purpose generation. */
    public String defaultModel() { return defaultModel; }

    /** Cheap/fast model for lightweight tasks (replaces hardcoded haiku names). */
    public String fastModel() { return fastModel; }

    /** Environment variable / credential store key holding this provider's API key (null for {@code cli}). */
    public String apiKeyName() { return apiKeyName; }

    /** What the user must set to enable this provider, for "AI not configured" hints. */
    public String credentialHint() {
        return this == CLI ? "ai.command (an AI CLI on PATH, e.g. claude -p)" : apiKeyName;
    }

    /**
     * Maps a configured model name onto this provider. Claude model names configured
     * for an OpenAI-compatible provider are substituted with the provider's defaults
     * (haiku variants map to {@link #fastModel()}) so a stale {@code model} entry
     * never reaches a non-Anthropic endpoint.
     */
    public String resolveModel(String configured) {
        Optional<String> requested = Optional.ofNullable(configured).filter(m -> !m.isBlank());
        if (this == ANTHROPIC || this == CLI) {
            return requested.orElse(defaultModel);
        }
        return requested
                .map(m -> !m.startsWith("claude") ? m
                        : m.contains("haiku") ? fastModel : defaultModel)
                .orElse(defaultModel);
    }

    /**
     * Resolves the API key: environment variable first, then the credential store
     * ({@code ~/.synthesis/credentials}).
     */
    public Optional<String> resolveApiKey() {
        return resolveApiKey(System::getenv);
    }

    Optional<String> resolveApiKey(UnaryOperator<String> env) {
        if (apiKeyName == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(env.apply(apiKeyName))
                .filter(key -> !key.isBlank())
                .or(() -> CredentialStore.retrieve(apiKeyName));
    }
}
