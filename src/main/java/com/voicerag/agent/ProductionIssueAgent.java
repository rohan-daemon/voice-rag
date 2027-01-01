package com.voicerag.agent;

import com.voicerag.service.IndexService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.UUID;

@Service
public class ProductionIssueAgent {
    private static final Logger log = LoggerFactory.getLogger(ProductionIssueAgent.class);

    /** A passage given to Claude. Being listed does not mean the answer relied on it. */
    public record Source(String source, Double score) {}

    public record Analysis(String conversationId, String answer, List<Source> sources, boolean truncated) {}

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;
    private final IndexService indexService;
    private final String apiKey;

    public ProductionIssueAgent(ChatClient productionIssueChatClient, ChatMemory chatMemory, IndexService indexService,
                                @Value("${spring.ai.anthropic.api-key:}") String apiKey) {
        this.chatClient = productionIssueChatClient;
        this.chatMemory = chatMemory;
        this.indexService = indexService;
        this.apiKey = apiKey;
    }

    /** @param conversationId id from an earlier answer to continue it, or null to start a new conversation */
    public Analysis analyze(String message, String conversationId) {
        if (message == null || message.isBlank()) {
            throw new AgentException(HttpStatus.BAD_REQUEST, "message is required.");
        }
        if (apiKey.isBlank()) {
            throw new AgentException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The agent is not configured. Set ANTHROPIC_API_KEY and restart.");
        }
        if (!indexService.isIndexed()) {
            throw new AgentException(HttpStatus.CONFLICT, "The index has not been built. Build it, then try again.");
        }

        String id = conversationId == null || conversationId.isBlank() ? UUID.randomUUID().toString() : conversationId;
        List<Message> history = List.copyOf(chatMemory.get(id));
        boolean answered = false;
        try {
            ChatClientResponse response = chatClient.prompt()
                    .user(message)
                    .advisors(advisors -> advisors.param(ChatMemory.CONVERSATION_ID, id))
                    .call()
                    .chatClientResponse();
            Analysis analysis = toAnalysis(id, response);
            answered = true;
            return analysis;
        } catch (NonTransientAiException | TransientAiException | RestClientException e) {
            log.error("Claude request failed for conversation {}", id, e);
            throw new AgentException(HttpStatus.BAD_GATEWAY, "The request to Claude failed. See the server log.", e);
        } finally {
            if (!answered) {
                // The memory advisor saves the question before the call; drop it so a retry does not repeat it.
                chatMemory.clear(id);
                if (!history.isEmpty()) {
                    chatMemory.add(id, history);
                }
            }
        }
    }

    private static Analysis toAnalysis(String id, ChatClientResponse response) {
        ChatResponse chatResponse = response.chatResponse();
        var usage = chatResponse.getMetadata().getUsage();
        log.info("Agent answered conversation={} inputTokens={} outputTokens={}",
                id, usage.getPromptTokens(), usage.getCompletionTokens());

        List<Source> sources = List.of();
        if (response.context().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT) instanceof List<?> documents) {
            sources = documents.stream()
                    .map(Document.class::cast)
                    .map(d -> new Source((String) d.getMetadata().get(VoiceNotesDocumentRetriever.SOURCE), d.getScore()))
                    .toList();
        }
        boolean truncated = "max_tokens".equals(chatResponse.getResult().getMetadata().getFinishReason());
        return new Analysis(id, chatResponse.getResult().getOutput().getText(), sources, truncated);
    }
}
