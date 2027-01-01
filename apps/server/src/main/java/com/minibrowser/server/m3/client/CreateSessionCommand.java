package com.minibrowser.server.m3.client;
import java.util.List;

public record CreateSessionCommand(String correlationId, String profileRef, String purpose, ViewportInfo viewport,
        List<String> allowedDomains) {
    public CreateSessionCommand {
        if (purpose == null || purpose.isBlank()) purpose = "run";
        if (viewport == null) viewport = new ViewportInfo(1280, 720);
        if (allowedDomains != null) allowedDomains = allowedDomains.isEmpty() ? null : List.copyOf(allowedDomains);
    }
    public CreateSessionCommand(String correlationId, String profileRef) {
        this(correlationId, profileRef, "run", new ViewportInfo(1280, 720), null);
    }
}
