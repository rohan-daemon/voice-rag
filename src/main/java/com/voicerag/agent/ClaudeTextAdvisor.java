package com.voicerag.agent;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Reduces Claude's reply to its answer text.
 * <p>
 * Spring AI turns each content block into its own generation. Claude's thinking blocks come first and are
 * empty by default, so without this, content() returns no answer and chat memory replays the empty blocks.
 * Runs innermost so that memory and every other advisor only see the text. Not for streaming calls.
 */
class ClaudeTextAdvisor implements BaseAdvisor {

    @Override
    public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
        // Trimming the memory window can leave an answer without its question; Claude needs a user message first.
        List<Message> messages = new ArrayList<>(request.prompt().getInstructions());
        int first = 0;
        while (first < messages.size() && messages.get(first).getMessageType() == MessageType.SYSTEM) {
            first++;
        }
        while (first < messages.size() && messages.get(first).getMessageType() == MessageType.ASSISTANT) {
            messages.remove(first);
        }
        return request.mutate().prompt(request.prompt().mutate().messages(messages).build()).build();
    }

    @Override
    public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
        ChatResponse chatResponse = response.chatResponse();
        if (chatResponse == null || chatResponse.getResults().isEmpty()) {
            throw new AgentException(HttpStatus.BAD_GATEWAY, "Claude returned no answer.");
        }

        List<Generation> generations = chatResponse.getResults();
        if (generations.stream().anyMatch(g -> "refusal".equals(g.getMetadata().getFinishReason()))) {
            throw new AgentException(HttpStatus.UNPROCESSABLE_ENTITY, "Claude declined to answer this request.");
        }

        String text = generations.stream()
                .map(Generation::getOutput)
                .filter(output -> !isThinking(output) && output.getText() != null)
                .map(AssistantMessage::getText)
                .collect(Collectors.joining());
        if (text.isBlank()) {
            throw new AgentException(HttpStatus.BAD_GATEWAY, "Claude returned no answer.");
        }

        Generation answer = new Generation(new AssistantMessage(text), generations.get(0).getMetadata());
        return response.mutate()
                .chatResponse(new ChatResponse(List.of(answer), chatResponse.getMetadata()))
                .build();
    }

    /** Spring AI marks thinking with a "signature" property and redacted thinking with "data". */
    private static boolean isThinking(AssistantMessage message) {
        return message.getMetadata().containsKey("signature") || message.getMetadata().containsKey("data");
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 1; // just before the model call itself
    }
}
