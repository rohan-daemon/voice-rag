package com.voicerag.agent;

import org.springframework.http.HttpStatus;

/** A failure whose message is safe to return to the API caller. */
public class AgentException extends RuntimeException {
    private final HttpStatus status;

    public AgentException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public AgentException(HttpStatus status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public HttpStatus getStatus() { return status; }
}
