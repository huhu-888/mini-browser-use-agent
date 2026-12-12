package com.minibrowser.server.m4.port;

import com.minibrowser.server.contract.model.RunDetail;

import java.util.UUID;

/** M4 读取 C3 Run 的契约边界。实现可以是 HTTP 客户端，也可以在测试中替换成桩。 */
public interface RunReader {

    RunDetail get(String projectId, String authorization, UUID runId);
}
