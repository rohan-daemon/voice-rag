package com.voicerag.agent;

import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;

/** Rewrites follow-ups into standalone searches; a first message is searched as written, at no extra cost. */
class FollowUpQueryTransformer implements QueryTransformer {
    private final QueryTransformer rewriter;

    FollowUpQueryTransformer(QueryTransformer rewriter) {
        this.rewriter = rewriter;
    }

    @Override
    public Query transform(Query query) {
        boolean followUp = query.history().stream()
                .anyMatch(message -> message.getMessageType() == MessageType.ASSISTANT);
        return followUp ? rewriter.transform(query) : query;
    }
}
