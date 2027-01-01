package com.voicerag.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.voicerag.service.IndexService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Runs the whole agent, with real embeddings, against a local stand-in for the Claude API. */
@SpringBootTest
@AutoConfigureMockMvc
class ProductionIssueAgentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private static final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private static HttpServer claude;

    @TempDir
    static Path transcripts;

    @Autowired MockMvc mvc;
    @Autowired IndexService indexService;
    @Autowired ProductionIssueAgent agent;

    record Reply(int status, String body) {}

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        Files.writeString(transcripts.resolve("payments.txt"),
                "When a payment batch is stuck, check the BATCH_STATUS table for rows in state LOCKED.");
        claude = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        claude.createContext("/v1/messages", exchange -> {
            requests.add(JSON.readTree(exchange.getRequestBody()));
            Reply reply = replies.remove();
            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        claude.start();
        registry.add("spring.ai.anthropic.base-url", () -> "http://127.0.0.1:" + claude.getAddress().getPort());
        registry.add("spring.ai.anthropic.api-key", () -> "test-key");
        registry.add("voicerag.transcripts-dir", transcripts::toString);
    }

    @AfterAll
    static void stop() {
        claude.stop(0);
    }

    @BeforeEach
    void reset() {
        requests.clear();
        replies.clear();
        indexService.buildIndex();
    }

    @Test
    void sendsPassagesAndReturnsAnswerAfterEmptyThinkingBlock() throws Exception {
        replies.add(answer("Check BATCH_STATUS.", "end_turn"));

        JsonNode body = analyze("Payment batch is stuck", null, 200);

        assertThat(body.get("answer").asText()).isEqualTo("Check BATCH_STATUS.");
        assertThat(body.get("truncated").asBoolean()).isFalse();
        assertThat(body.get("conversationId").asText()).isNotBlank();
        assertThat(body.at("/sources/0/source").asText()).isEqualTo("payments.txt");
        assertThat(body.at("/sources/0/score").asDouble()).isPositive();

        assertThat(requests).hasSize(1);
        JsonNode request = requests.get(0);
        assertThat(request.get("model").asText()).isEqualTo("claude-opus-5-6");
        assertThat(request.get("max_tokens").asInt()).isEqualTo(16000);
        assertThat(request.has("temperature")).isFalse();
        assertThat(request.has("top_p")).isFalse();
        assertThat(request.has("tools")).isFalse();
        assertThat(request.get("system").toString()).contains("CDCB production issue analysis agent");
        assertThat(request.get("messages").toString())
                .contains("payments.txt", "rows in state LOCKED", "Payment batch is stuck");
    }

    @Test
    void followUpRewritesSearchAndSendsCleanHistory() throws Exception {
        replies.add(answer("Check BATCH_STATUS.", "end_turn"));
        String id = analyze("Payment batch is stuck", null, 200).get("conversationId").asText();
        requests.clear();
        replies.add(answer("How to unlock a stuck payment batch", "end_turn"));
        replies.add(answer("Second answer", "end_turn"));

        JsonNode body = analyze("How do I unlock it?", id, 200);

        assertThat(body.get("answer").asText()).isEqualTo("Second answer");
        assertThat(body.get("conversationId").asText()).isEqualTo(id);
        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).has("temperature")).isFalse();
        assertThat(requests.get(0).toString()).contains("Payment batch is stuck", "How do I unlock it?");

        JsonNode messages = requests.get(1).get("messages");
        assertThat(messages.findValuesAsText("role")).containsExactly("user", "assistant", "user");
        assertThat(messages.get(0).toString()).contains("Payment batch is stuck").doesNotContain("<passage");
        assertThat(messages.get(1).get("content")).hasSize(1);
        assertThat(messages.get(1).toString()).contains("Check BATCH_STATUS.").doesNotContain("thinking");
        assertThat(messages.get(2).toString()).contains("How do I unlock it?", "<passage")
                .doesNotContain("How to unlock a stuck payment batch");
    }

    @Test
    void conversationsAreSeparate() throws Exception {
        replies.add(answer("one", "end_turn"));
        replies.add(answer("two", "end_turn"));
        analyze("First issue", null, 200);
        analyze("Second issue", null, 200);
        assertThat(requests.get(1).toString()).doesNotContain("First issue");
    }

    @Test
    void longConversationAlwaysStartsWithAUserMessage() throws Exception {
        replies.add(answer("a", "end_turn"));
        String id = analyze("q0", null, 200).get("conversationId").asText();
        for (int i = 1; i < 13; i++) {
            replies.add(answer("rewritten", "end_turn"));
            replies.add(answer("a", "end_turn"));
            analyze("q" + i, id, 200);
        }
        assertThat(requests).allSatisfy(
                request -> assertThat(request.at("/messages/0/role").asText()).isEqualTo("user"));
    }

    @Test
    void bracesInPastedTextSurvive() throws Exception {
        String pasted = "Failed with {\"error\": {\"code\": 42}} for <id> $x$ {query}";
        replies.add(answer("ok", "end_turn"));
        String id = analyze(pasted, null, 200).get("conversationId").asText();
        replies.add(answer("rewritten", "end_turn"));
        replies.add(answer("ok", "end_turn"));
        analyze(pasted, id, 200);

        assertThat(requests).hasSize(3).allSatisfy(request ->
                assertThat(request.get("messages").findValuesAsText("text").toString()
                        + request.get("messages").findValuesAsText("content")).contains(pasted));
    }

    @Test
    void failedCallReturns502AndIsNotRemembered() throws Exception {
        replies.add(answer("fine", "end_turn"));
        String id = analyze("Original question", null, 200).get("conversationId").asText();
        replies.add(answer("rewritten", "end_turn"));
        replies.add(new Reply(400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"secret detail\"}}"));

        assertThat(analyze("Failing question", id, 502).toString()).doesNotContain("secret detail");

        requests.clear();
        replies.add(answer("rewritten", "end_turn"));
        replies.add(answer("recovered", "end_turn"));
        analyze("Retry question", id, 200);
        assertThat(requests.get(1).toString()).contains("Original question").doesNotContain("Failing question");
    }

    @Test
    void reportsRefusalAndTruncation() throws Exception {
        replies.add(answer("", "refusal"));
        assertThat(analyze("question", null, 422).get("error").asText()).contains("declined");

        replies.add(answer("partial", "max_tokens"));
        assertThat(analyze("question", null, 200).get("truncated").asBoolean()).isTrue();

        replies.add(new Reply(200, message("[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"s\"}]", "max_tokens")));
        analyze("question", null, 502);
    }

    @Test
    void rejectsRequestsThatCannotBeAnsweredWithoutCallingClaude() throws Exception {
        analyze("  ", null, 400);
        analyze(null, null, 400);

        ReflectionTestUtils.setField(indexService, "indexed", false);
        analyze("question", null, 409);

        Object key = ReflectionTestUtils.getField(agent, "apiKey");
        ReflectionTestUtils.setField(agent, "apiKey", "");
        try {
            analyze("question", null, 503);
        } finally {
            ReflectionTestUtils.setField(agent, "apiKey", key);
        }
        assertThat(requests).isEmpty();
    }

    private JsonNode analyze(String message, String conversationId, int expectedStatus) throws Exception {
        Map<String, String> body = new java.util.HashMap<>();
        body.put("message", message);
        body.put("conversationId", conversationId);
        MvcResult result = mvc.perform(post("/api/agent/analyze")
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body))).andReturn();
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(text).isEqualTo(expectedStatus);
        return JSON.readTree(text);
    }

    /** A reply shaped like Claude Opus 5.6's: an empty thinking block, then the text. */
    private static Reply answer(String text, String stopReason) {
        return new Reply(200, message("[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"sig\"},"
                + "{\"type\":\"text\",\"text\":\"" + text + "\"}]", stopReason));
    }

    private static String message(String content, String stopReason) {
        return "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":"
                + content + ",\"stop_reason\":\"" + stopReason
                + "\",\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}";
    }
}
