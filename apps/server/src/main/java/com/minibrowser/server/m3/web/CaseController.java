package com.minibrowser.server.m3.web;

import com.minibrowser.server.m3.service.CaseService;
import com.minibrowser.server.m3.web.dto.M3Dtos.CaseList;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** M3 案例库（契约 §2.8）：GET /api/cases，只读、不分页。 */
@RestController
@RequestMapping("/api/cases")
public class CaseController {

    private final CaseService caseService;

    public CaseController(CaseService caseService) {
        this.caseService = caseService;
    }

    @GetMapping
    public CaseList listCases(@RequestHeader(value = "X-Project-Id", required = false) String projectId) {
        ProjectHeader.require(projectId);
        return caseService.listCases();
    }
}
