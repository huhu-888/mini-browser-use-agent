package com.minibrowser.server.m2.api;

import com.minibrowser.server.contract.model.RedeemStorageRefRequest;
import com.minibrowser.server.contract.model.RedeemStorageRefResponse;
import com.minibrowser.server.m2.service.StorageRefService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/storage-refs/redeem}：worker 用一次性 ref 换回登录态密文。
 *
 * <p>请求/响应体直接用契约生成物（{@code contract.model.RedeemStorageRef*}），
 * 不另写 DTO：这个接口的字段全部来自契约，手抄一份的唯一效果是某天契约加了字段、
 * 抄的那份没跟上，而客户端按新契约发过来时被静默丢掉。
 *
 * <p>三件事这个 Controller **刻意不做**：
 * <ul>
 *   <li>不读 {@code X-Project-Id}：契约明写"归属由 storageRef 自身绑定"。读了就得校验，
 *       校验不过又该返什么？多一个来源就是多一个可能对不上的地方。</li>
 *   <li>不读 {@code Authorization}：用户 JWT 在这里一律无效（契约原文）。worker 手里也没有。</li>
 *   <li>不把 ref 打进访问日志：它是能换出密文的凭据，进日志等于进备份、进日志平台。
 *       只记结果码。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/storage-refs")
public class StorageRefController {

    private final StorageRefService service;
    private final ServiceTokenVerifier tokenVerifier;

    public StorageRefController(StorageRefService service, ServiceTokenVerifier tokenVerifier) {
        this.service = service;
        this.tokenVerifier = tokenVerifier;
    }

    /**
     * 兑换。鉴权在参数校验之前——先回答"你是谁"，再回答"你给的参数对不对"，
     * 否则未授权的调用方也能通过 400/410 的差异摸出哪些 ref 存在。
     */
    @PostMapping("/redeem")
    public RedeemStorageRefResponse redeem(
            @RequestHeader(value = ServiceTokenVerifier.HEADER, required = false) String serviceToken,
            @RequestBody(required = false) RedeemStorageRefRequest request) {

        tokenVerifier.verify(serviceToken);

        if (request == null) {
            throw new ApiException(400, "storage-ref-invalid",
                    "缺少请求体。契约要求 storageRef 放在 body 里，不能放 URL 或 query");
        }
        return service.redeem(request.getStorageRef());
    }
}
