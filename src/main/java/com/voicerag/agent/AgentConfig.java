package com.voicerag.agent;

import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.anthropic.autoconfigure.AnthropicChatProperties;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.preretrieval.query.transformation.CompressionQueryTransformer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.retry.support.RetryTemplate;

import java.util.List;
import java.util.stream.Collectors;

@Configuration
public class AgentConfig {
    private static final PromptTemplate QUESTION_WITH_PASSAGES = new PromptTemplate("""
            <passages>
            {context}
            </passages>

            {query}
            """);

    /** Replaces the auto-configured model, which always sends a temperature. Current Claude models reject it. */
    @Bean
    public AnthropicChatModel anthropicChatModel(AnthropicApi api, AnthropicChatProperties properties,
                                                 ToolCallingManager toolCallingManager, RetryTemplate retryTemplate) {
        AnthropicChatOptions options = properties.getOptions();
        options.setTemperature(null);
        return AnthropicChatModel.builder()
                .anthropicApi(api)
                .defaultOptions(options)
                .toolCallingManager(toolCallingManager)
                .retryTemplate(retryTemplate)
                .build();
    }

    @Bean
    public ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(20)
                .build();
    }

    @Bean
    public RetrievalAugmentationAdvisor voiceNotesAdvisor(VoiceNotesDocumentRetriever retriever,
                                                          AnthropicChatModel chatModel) {
        CompressionQueryTransformer rewriter = CompressionQueryTransformer.builder()
                .chatClientBuilder(ChatClient.builder(chatModel).defaultAdvisors(new ClaudeTextAdvisor()))
                .build();
        return RetrievalAugmentationAdvisor.builder()
                .queryTransformers(new FollowUpQueryTransformer(rewriter))
                .documentRetriever(retriever)
                .queryAugmenter(ContextualQueryAugmenter.builder()
                        .promptTemplate(QUESTION_WITH_PASSAGES)
                        .documentFormatter(AgentConfig::formatPassages)
                        // With no passages the question goes through as is; the system prompt covers that case.
                        .allowEmptyContext(true)
                        .build())
                .build();
    }

    @Bean
    public ChatClient productionIssueChatClient(AnthropicChatModel chatModel, ChatMemory chatMemory,
                                                RetrievalAugmentationAdvisor voiceNotesAdvisor,
                                                @Value("classpath:prompts/production-issue-agent.md") Resource prompt) {
        // Advisors run by order: memory, then retrieval, then text extraction next to the model.
        // Memory therefore stores the user's own question, not the copy with passages added.
        return ChatClient.builder(chatModel)
                .defaultSystem(prompt)
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build(),
                        voiceNotesAdvisor,
                        new ClaudeTextAdvisor())
                .build();
    }

    private static String formatPassages(List<Document> documents) {
        return documents.stream()
                .map(document -> "<passage source=\"%s\">\n%s\n</passage>".formatted(
                        document.getMetadata().get(VoiceNotesDocumentRetriever.SOURCE), document.getText()))
                .collect(Collectors.joining("\n"));
    }
}
