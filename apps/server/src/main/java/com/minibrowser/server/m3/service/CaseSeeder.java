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

/** 只补缺失的内置案例，保留运营修改和停用状态。模板参数由任务创建页渲染。 */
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
        seed(10, "page-title", "读取网页标题", "从简单页面提取标题和地址，适合第一次运行。",
                "https://example.com/", "打开起始网址，提取{{field}}和最终页面地址。",
                new CaseParam("field", "读取内容", "select", "页面标题", true, List.of("页面标题", "正文主标题", "首段文字")));
        seed(20, "book-list", "整理图书清单", "按页面顺序列出图书和标价。",
                "https://books.toscrape.com/", "打开图书首页，按顺序列出前 {{count}} 本书的书名、价格和详情链接。",
                new CaseParam("count", "图书数量", "number", "3", true, List.of()));
        seed(30, "book-price", "查找预算内的图书", "在当前页按价格筛选并排序。",
                "https://books.toscrape.com/", "打开图书首页，找出本页价格不超过 {{price}} 英镑的图书，按价格升序返回书名和价格。",
                new CaseParam("price", "最高价格（英镑）", "number", "25", true, List.of()));
        seed(40, "quotes", "摘录名言", "从名言列表提取原文和作者。",
                "https://quotes.toscrape.com/", "打开名言首页，摘录前 {{count}} 条名言，保留英文原文并注明作者。",
                new CaseParam("count", "摘录条数", "number", "2", true, List.of()));
        seed(50, "python-docs", "查找 Python 文档", "搜索 Python 官方中文文档并返回相关条目。",
                "https://docs.python.org/zh-cn/3/", "在 Python 文档中搜索“{{keyword}}”，返回最相关的条目标题和链接。",
                new CaseParam("keyword", "关键词", "text", "enumerate", true, List.of()));
    }

    private void seed(int order, String code, String title, String description, String startUrl,
                      String goal, CaseParam param) throws JsonProcessingException {
        String id = UUID.nameUUIDFromBytes(("m3:case:" + code).getBytes(StandardCharsets.UTF_8)).toString();
        if (cases.existsById(id) || cases.existsByCode(code)) return;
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
