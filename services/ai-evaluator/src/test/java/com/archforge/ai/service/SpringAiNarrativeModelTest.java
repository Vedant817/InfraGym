package com.archforge.ai.service;

import com.archforge.ai.config.EvaluatorProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * What the model request is actually built with.
 *
 * <p>The properties are only a claim about the call; the options object is the call. These
 * assert on the object handed to {@code chatClient.prompt().options(...)}, so a property that
 * is read but never sent -- or a default that drifts from the one the Javadoc states -- fails
 * here rather than being discovered from an evaluation that cannot be reproduced.
 */
class SpringAiNarrativeModelTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private OpenAiChatOptions options(EvaluatorProperties properties) {
        // No chat client: options() builds the request independent of the provider, which is
        // exactly the part that has to be pinned.
        return new SpringAiNarrativeModel(null, properties, objectMapper).options();
    }

    @Test
    @DisplayName("the configured temperature and seed are what the request carries")
    void requestOptionsCarryConfiguredDecoding() {
        EvaluatorProperties properties = new EvaluatorProperties();
        properties.getModel().setTemperature(0.0);
        properties.getModel().setSeed(42);

        OpenAiChatOptions options = options(properties);

        assertSoftly(softly -> {
            softly.assertThat(options.getTemperature())
                    .as("temperature 0: the judge reports, it does not sample creatively")
                    .isEqualTo(0.0);
            softly.assertThat(options.getSeed())
                    .as("the seed is sent, not merely configured")
                    .isEqualTo(42);
            softly.assertThat(options.getMaxTokens()).isEqualTo(2_000);
        });
    }

    @Test
    @DisplayName("the defaults are pinned decoding: temperature 0 and seed 42")
    void defaultsArePinned() {
        OpenAiChatOptions options = options(new EvaluatorProperties());

        assertSoftly(softly -> {
            softly.assertThat(options.getTemperature()).isEqualTo(0.0);
            softly.assertThat(options.getSeed()).isEqualTo(42);
        });
    }

    @Test
    @DisplayName("a null temperature or seed is sent as the pinned default, never as null")
    void nullsAreCoalescedToTheDefaults() {
        EvaluatorProperties properties = new EvaluatorProperties();
        properties.getModel().setTemperature(null);
        properties.getModel().setSeed(null);

        OpenAiChatOptions options = options(properties);

        assertSoftly(softly -> {
            softly.assertThat(options.getTemperature())
                    .as("provenance and the request must agree on the value actually sent")
                    .isEqualTo(0.0);
            softly.assertThat(options.getSeed()).isEqualTo(42);
        });
    }

    @Test
    @DisplayName("a configured model name is passed through, and an empty one is not")
    void modelNameIsOptional() {
        EvaluatorProperties named = new EvaluatorProperties();
        named.getModel().setName("gpt-test");
        assertThat(options(named).getModel()).isEqualTo("gpt-test");

        EvaluatorProperties unnamed = new EvaluatorProperties();
        unnamed.getModel().setName("");
        assertThat(options(unnamed).getModel())
                .as("empty means the provider default, not a model literally named ''")
                .isNotEqualTo("");
    }
}
