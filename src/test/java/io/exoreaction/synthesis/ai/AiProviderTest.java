package io.exoreaction.synthesis.ai;

import io.exoreaction.synthesis.config.SynthesisConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiProviderTest {

    @Test
    void fromIdResolvesKnownProviders() {
        assertEquals(AiProvider.ANTHROPIC, AiProvider.fromId("anthropic"));
        assertEquals(AiProvider.OPENAI, AiProvider.fromId("openai"));
        assertEquals(AiProvider.DEEPSEEK, AiProvider.fromId("deepseek"));
        assertEquals(AiProvider.DEEPSEEK, AiProvider.fromId("DeepSeek"));
        assertEquals(AiProvider.DEEPSEEK, AiProvider.fromId("  deepseek  "));
        assertEquals(AiProvider.CLI, AiProvider.fromId("cli"));
        assertEquals(AiProvider.CLI, AiProvider.fromId("CLI"));
    }

    @Test
    void cliNeedsNoApiKeyAndIsTextOnly() {
        assertNull(AiProvider.CLI.apiKeyName());
        assertTrue(AiProvider.CLI.resolveApiKey(name -> "should-not-be-used").isEmpty());
        assertFalse(AiProvider.CLI.supportsVision());
        assertTrue(AiProvider.ANTHROPIC.supportsVision());
        assertTrue(AiProvider.CLI.credentialHint().contains("ai.command"));
        assertEquals("DEEPSEEK_API_KEY", AiProvider.DEEPSEEK.credentialHint());
    }

    @Test
    void cliAvailabilityFollowsCommandResolution() {
        SynthesisConfig.AiConfig config = new SynthesisConfig.AiConfig();
        config.setProvider("cli");
        config.setCommand(List.of("sh", "-c", "cat"));
        assertTrue(AiProvider.CLI.isAvailable(config));
        assertTrue(AiProvider.anyAvailable(config));

        config.setCommand(List.of("definitely-not-a-command-xyz"));
        assertFalse(AiProvider.CLI.isAvailable(config));
        assertEquals(AiProvider.anyKeyAvailable(), AiProvider.anyAvailable(config));
        assertEquals(AiProvider.anyKeyAvailable(), AiProvider.anyAvailable((SynthesisConfig.AiConfig) null));
    }

    @Test
    void cliResolveModelKeepsConfiguredValue() {
        assertEquals("haiku", AiProvider.CLI.resolveModel("haiku"));
        assertNull(AiProvider.CLI.resolveModel(null));
    }

    @Test
    void fromIdFallsBackToAnthropic() {
        assertEquals(AiProvider.ANTHROPIC, AiProvider.fromId(null));
        assertEquals(AiProvider.ANTHROPIC, AiProvider.fromId(""));
        assertEquals(AiProvider.ANTHROPIC, AiProvider.fromId("unknown-provider"));
    }

    @Test
    void deepseekDefaults() {
        assertEquals("https://api.deepseek.com", AiProvider.DEEPSEEK.defaultEndpoint());
        assertEquals("deepseek-v4-flash", AiProvider.DEEPSEEK.defaultModel());
        assertEquals("deepseek-v4-flash", AiProvider.DEEPSEEK.fastModel());
        assertEquals("DEEPSEEK_API_KEY", AiProvider.DEEPSEEK.apiKeyName());
    }

    @Test
    void openAiDefaults() {
        assertEquals("https://api.openai.com/v1", AiProvider.OPENAI.defaultEndpoint());
        assertEquals("OPENAI_API_KEY", AiProvider.OPENAI.apiKeyName());
    }

    @Test
    void anthropicDefaults() {
        assertNull(AiProvider.ANTHROPIC.defaultEndpoint());
        assertEquals("claude-sonnet-4-5-20250929", AiProvider.ANTHROPIC.defaultModel());
        assertEquals("claude-haiku-4-5-20251001", AiProvider.ANTHROPIC.fastModel());
        assertEquals("ANTHROPIC_API_KEY", AiProvider.ANTHROPIC.apiKeyName());
    }

    @Test
    void resolveModelSubstitutesClaudeModelsOnOpenAiCompatibleProviders() {
        assertEquals("deepseek-v4-flash",
                AiProvider.DEEPSEEK.resolveModel("claude-sonnet-4-5-20250929"));
        assertEquals(AiProvider.DEEPSEEK.fastModel(),
                AiProvider.DEEPSEEK.resolveModel("claude-haiku-4-5-20251001"));
        assertEquals(AiProvider.OPENAI.defaultModel(),
                AiProvider.OPENAI.resolveModel("claude-sonnet-4-5-20250929"));
        assertEquals(AiProvider.OPENAI.fastModel(),
                AiProvider.OPENAI.resolveModel("claude-haiku-4-5-20251001"));
    }

    @Test
    void resolveModelKeepsExplicitNonClaudeModels() {
        assertEquals("deepseek-chat", AiProvider.DEEPSEEK.resolveModel("deepseek-chat"));
        assertEquals("gpt-4o", AiProvider.OPENAI.resolveModel("gpt-4o"));
    }

    @Test
    void resolveModelDefaultsWhenBlank() {
        assertEquals("deepseek-v4-flash", AiProvider.DEEPSEEK.resolveModel(null));
        assertEquals("deepseek-v4-flash", AiProvider.DEEPSEEK.resolveModel("  "));
        assertEquals("claude-sonnet-4-5-20250929", AiProvider.ANTHROPIC.resolveModel(null));
    }

    @Test
    void resolveModelLeavesClaudeModelsOnAnthropic() {
        assertEquals("claude-haiku-4-5-20251001",
                AiProvider.ANTHROPIC.resolveModel("claude-haiku-4-5-20251001"));
    }

    @Test
    void resolveApiKeyPrefersEnvironmentVariable() {
        assertEquals("env-key",
                AiProvider.DEEPSEEK.resolveApiKey(name -> "env-key").orElseThrow());
    }
}
