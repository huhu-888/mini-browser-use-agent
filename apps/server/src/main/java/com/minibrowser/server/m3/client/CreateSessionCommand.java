package com.minibrowser.server.m3.client;

import java.util.List;

/**
 * 创建浏览器会话的请求参数（M3 -> M2 {@code POST /api/sessions}）。
 *
 * @param correlationId   关联 ID（即 runId，必填，随 {@code X-Project-Id} 决定会话归属）
 * @param profileRef      Profile 引用；为空时请求体中不发送该字段（使用服务端默认匿名档案）
 * @param purpose         用途，默认 {@code "run"}
 * @param viewport        视口，默认 1280x720
 * @param allowedDomains  域名白名单；为空/空列表时不发送该字段，表示沿用服务端默认策略
 */
public record CreateSessionCommand(
        String correlationId,
        String profileRef,
        String purpose,
        ViewportInfo viewport,
        List<String> allowedDomains
) {

    public CreateSessionCommand {
        if (purpose == null || purpose.isBlank()) {
            purpose = "run";
        }
        if (viewport == null) {
            viewport = new ViewportInfo(1280, 720);
        }
        if (allowedDomains != null) {
            allowedDomains = allowedDomains.isEmpty() ? null : List.copyOf(allowedDomains);
        }
    }

    /** 便捷构造器：只指定 correlationId 与可空 profileRef，其余取默认值（purpose=run，1280x720）。 */
    public CreateSessionCommand(String correlationId, String profileRef) {
        this(correlationId, profileRef, "run", new ViewportInfo(1280, 720), null);
    }
}
