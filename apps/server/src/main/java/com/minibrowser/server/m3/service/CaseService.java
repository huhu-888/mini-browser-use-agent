package com.minibrowser.server.m3.service;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.entity.AgentCaseEntity;
import com.minibrowser.server.m3.repo.AgentCaseRepository;
import com.minibrowser.server.m3.web.dto.M3Dtos.*;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;

// 案例库只读查询（GET /api/cases）。
@Service @lombok.RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class CaseService {
    private static final TypeReference<List<CaseParam>> PARAM_LIST = new TypeReference<>() {};
    private final AgentCaseRepository caseRepository;
    private final ObjectMapper objectMapper;
    public CaseList listCases() {
        List<AgentCaseEntity> rows = caseRepository.findByEnabledTrueOrderBySortOrderAscCodeAsc();
        List<CaseItem> items = new ArrayList<>(rows.size());
        for (AgentCaseEntity e : rows) {
            items.add(new CaseItem(e.getId(), e.getCode(), e.getTitle(), e.getDescription(), e.getStartUrl(), e.getGoalTemplate(),
                    parseParams(e.getId(), e.getParams())));
        }
        return new CaseList(items);
    }
    // 配置损坏时不应让整个案例库 500： 记 warn 后按空参数展示，其他案例仍可用。
    List<CaseParam> parseParams(String caseId, String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            List<CaseParam> parsed = objectMapper.readValue(raw, PARAM_LIST);
            return parsed == null ? List.of() : parsed;
        } catch (Exception ex) {
            log.warn("案例 {} 的 params JSON 无法解析，按空参数返回：{}", caseId, ex.getMessage());
            return List.of();
        }
    }
}
