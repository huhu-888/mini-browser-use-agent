package com.minibrowser.server.m3.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.entity.AgentCaseEntity;
import com.minibrowser.server.m3.repo.AgentCaseRepository;
import com.minibrowser.server.m3.web.dto.M3Dtos.CaseParam;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 仅为空表提供演示案例，已有案例由团队维护，保留外部导入、修改和停用状态。 */
@Component
public class CaseSeeder implements ApplicationRunner {
    private final AgentCaseRepository cases;
    private final ObjectMapper mapper;

    public CaseSeeder(AgentCaseRepository cases, ObjectMapper mapper) {
        this.cases = cases;
        this.mapper = mapper;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) throws JsonProcessingException {
        if (cases.count() > 0) return;

        seed(10, "page-title", "读取网页标题", "从简单页面提取标题和地址，适合第一次运行。",
                "https://example.com/", "打开起始网址，提取{{field}}和最终页面地址。",
                new CaseParam("field", "读取内容", "select", "页面标题", true, List.of("页面标题", "正文主标题", "首段文字")));
        seed(20, "book-list", "整理图书清单", "按页面顺序列出图书和标价。",
                "https://books.toscrape.com/", "打开图书首页，按顺序列出前 {{count}} 本书的书名、价格和详情链接。",
                new CaseParam("count", "图书数量", "number", "3", true, List.of()));
        seed(30, "httpbin-links", "提取页面链接", "从 HTTPBin 的示例页读取链接文字和地址。",
                "https://httpbin.org/links/10/0", "按页面顺序列出前 {{count}} 个链接的文字和完整地址，无需打开链接。",
                new CaseParam("count", "链接数量", "number", "3", true, List.of()));
        seed(40, "quotes", "摘录名言", "从名言列表提取原文和作者。",
                "https://quotes.toscrape.com/", "打开名言首页，摘录前 {{count}} 条名言，保留英文原文并注明作者。",
                new CaseParam("count", "摘录条数", "number", "2", true, List.of()));
        seed(50, "sauce-home", "读取 SauceDemo 首页", "查看首页的标题或按钮文字，无需登录。",
                "https://www.saucedemo.com/", "只读取首页的{{field}}，不要填写或提交表单。",
                new CaseParam("field", "读取内容", "select", "页面标题", true, List.of("页面标题", "登录按钮文字")));
    }

    private void seed(int order, String code, String title, String description, String startUrl,
                      String goal, CaseParam param) throws JsonProcessingException {
        String id = UUID.nameUUIDFromBytes(("m3:case:" + code).getBytes(StandardCharsets.UTF_8)).toString();
        AgentCaseEntity row = new AgentCaseEntity();
        row.setId(id);
        row.setCode(code);
        row.setTitle(title);
        row.setDescription(description);
        row.setStartUrl(startUrl);
        row.setGoalTemplate(goal);
        row.setParams(mapper.writeValueAsString(List.of(param)));
        row.setSortOrder(order);
        row.setEnabled(true);
        row.setCreatedAt(Instant.now());
        cases.save(row);
    }
}
