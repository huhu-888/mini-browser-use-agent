package com.minibrowser.server.m3.web;
import com.minibrowser.server.m3.service.CaseService;
import com.minibrowser.server.m3.web.dto.M3Dtos.CaseList;
import org.springframework.web.bind.annotation.*;

// M3 案例库（契约 §2.8）：GET /api/cases，只读、不分页。
@RestController @RequestMapping("/api/cases") @lombok.RequiredArgsConstructor
public class CaseController {
    private final CaseService caseService;
    @GetMapping public CaseList listCases(@RequestHeader(value = "X-Project-Id", required = false) String projectId) {
        ProjectHeader.require(projectId);
        return caseService.listCases();
    }
}
