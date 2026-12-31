package com.voicerag.agent;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/agent")
public class AgentController {
    public record AnalyzeRequest(String message, String conversationId) {}

    private final ProductionIssueAgent agent;

    public AgentController(ProductionIssueAgent agent) {
        this.agent = agent;
    }

    @PostMapping("/analyze")
    public ProductionIssueAgent.Analysis analyze(@RequestBody AnalyzeRequest request) {
        return agent.analyze(request.message(), request.conversationId());
    }

    @ExceptionHandler(AgentException.class)
    public ResponseEntity<Map<String, String>> handle(AgentException e) {
        return ResponseEntity.status(e.getStatus()).body(Map.of("error", e.getMessage()));
    }
}
