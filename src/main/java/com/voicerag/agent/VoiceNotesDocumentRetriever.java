package com.voicerag.agent;

import com.voicerag.config.VoiceRagConfig;
import com.voicerag.service.SearchService;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.stereotype.Component;

import java.util.List;

/** Supplies transcript passages to the RAG advisor, using the same search as the web page and MCP tool. */
@Component
public class VoiceNotesDocumentRetriever implements DocumentRetriever {
    public static final String SOURCE = "source";

    private final SearchService searchService;
    private final VoiceRagConfig config;

    public VoiceNotesDocumentRetriever(SearchService searchService, VoiceRagConfig config) {
        this.searchService = searchService;
        this.config = config;
    }

    @Override
    public List<Document> retrieve(Query query) {
        return searchService.search(query.text(), config.getAgent().getMaxResults()).stream()
                .map(result -> Document.builder()
                        .text(result.getContent())
                        .metadata(SOURCE, result.getSource() != null ? result.getSource() : "unknown")
                        .score(result.getScore())
                        .build())
                .toList();
    }
}
