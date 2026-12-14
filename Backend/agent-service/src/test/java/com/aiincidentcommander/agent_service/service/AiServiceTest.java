package com.aiincidentcommander.agent_service.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Checks the fallback between the two AI providers without calling either one.
 * Both clients are mocks, so no API key and no network are needed.
 */
class AiServiceTest {

    private static final String PROMPT = "investigate incident 1";

    private ChatClient gemini;
    private ChatClient groq;
    private AiService service;

    @BeforeEach
    void setUp() {
        gemini = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        groq = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        service = new AiService(gemini, groq);
    }

    @Test
    @DisplayName("When Gemini answers, its answer is returned and Groq is never called")
    void primaryAnswers() {
        when(gemini.prompt().user(PROMPT).tools().call().content()).thenReturn("from gemini");

        String result = service.call(PROMPT);

        assertEquals("from gemini", result);
        verifyNoInteractions(groq);
    }

    @Test
    @DisplayName("When Gemini fails, Groq's answer is returned")
    void fallsBackToSecondary() {
        when(gemini.prompt()).thenThrow(new RuntimeException("gemini is down"));
        when(groq.prompt().user(PROMPT).tools().call().content()).thenReturn("from groq");

        String result = service.call(PROMPT);

        assertEquals("from groq", result);
    }

    @Test
    @DisplayName("When both providers fail, the caller gets an error")
    void bothFail() {
        when(gemini.prompt()).thenThrow(new RuntimeException("gemini is down"));
        when(groq.prompt()).thenThrow(new RuntimeException("groq is down"));

        assertThrows(RuntimeException.class, () -> service.call(PROMPT));
    }
}
