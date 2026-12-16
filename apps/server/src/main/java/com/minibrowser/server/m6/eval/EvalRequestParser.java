package com.minibrowser.server.m6.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.minibrowser.server.m2.api.ApiException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * C6 EvalRunRequest 的校验与规范化。
 *
 * <p>C6 可选字段遵循“无值省略、禁止显式 null”的 x-null-policy，所以这里直接用
 * JsonNode 接收，而不是生成类的 setter：生成类会把缺省和显式 null 都变成字段 null，
 * 无法区分。
 */
final class EvalRequestParser {

    private static final Pattern PROFILE_ID = Pattern.compile("^prof_[A-Za-z0-9_]+$");
    private static final BigDecimal MAX_BUDGET = new BigDecimal("99999999.9999");
    private static final int MAX_STEPS = 1000;

    record Command(
            String tasksetVersion,
            String subsetId,
            String modelVersion,
            String promptVersion,
            String mode,
            String profileId,
            Integer profileVersion,
            String source,
            Integer maxSteps,
            BigDecimal maxBudget,
            List<String> taskIds) {
    }

    private EvalRequestParser() {
    }

    static Command parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体必须是 JSON 对象");
        }

        String tasksetVersion = requiredText(body, "tasksetVersion", 64);
        String subsetId = requiredText(body, "subsetId", 64);
        String modelVersion = requiredText(body, "modelVersion", 64);
        String promptVersion = requiredText(body, "promptVersion", 64);
        String mode = requiredText(body, "mode", 8);
        if (!"dev".equals(mode) && !"formal".equals(mode)) {
            throw invalid("mode 只能是 dev 或 formal");
        }

        String profileId = null;
        Integer profileVersion = null;
        boolean hasProfileId = body.has("profileId");
        boolean hasProfileVersion = body.has("profileVersion");
        if (hasProfileId != hasProfileVersion) {
            throw invalid("profileId 与 profileVersion 必须成对出现");
        }
        if (hasProfileId) {
            JsonNode pid = body.get("profileId");
            if (pid.isNull()) {
                throw invalid("profileId 禁止显式 null");
            }
            profileId = requiredText(body, "profileId", 64);
            if (!PROFILE_ID.matcher(profileId).matches()) {
                throw invalid("profileId 格式应为 prof_...");
            }
            JsonNode pv = body.get("profileVersion");
            if (pv.isNull()) {
                throw invalid("profileVersion 禁止显式 null");
            }
            if (!pv.isIntegralNumber() || !pv.canConvertToInt()) {
                throw invalid("profileVersion 必须是整数");
            }
            profileVersion = pv.intValue();
            if (profileVersion < 1) {
                throw invalid("profileVersion 必须 >=1");
            }
        }

        String source = "EVAL";
        if (body.has("source")) {
            JsonNode node = body.get("source");
            if (node.isNull()) {
                throw invalid("source 禁止显式 null");
            }
            if (!node.isTextual() || !"EVAL".equals(node.textValue())) {
                throw invalid("source 只允许 EVAL");
            }
            source = node.textValue();
        }

        Integer maxSteps = null;
        if (body.has("maxSteps")) {
            JsonNode node = body.get("maxSteps");
            if (node.isNull()) {
                throw invalid("maxSteps 禁止显式 null");
            }
            if (!node.isIntegralNumber() || !node.canConvertToInt()) {
                throw invalid("maxSteps 必须是整数");
            }
            maxSteps = node.intValue();
            if (maxSteps < 1) {
                throw invalid("maxSteps 必须 >=1");
            }
            if (maxSteps > MAX_STEPS) {
                throw invalid("maxSteps 不能超过 " + MAX_STEPS);
            }
        }

        BigDecimal maxBudget = null;
        if (body.has("maxBudget")) {
            JsonNode node = body.get("maxBudget");
            if (node.isNull()) {
                throw invalid("maxBudget 禁止显式 null");
            }
            if (!node.isNumber()) {
                throw invalid("maxBudget 必须是数字");
            }
            try {
                maxBudget = node.decimalValue().setScale(4, RoundingMode.HALF_UP);
            } catch (ArithmeticException ex) {
                throw invalid("maxBudget 数值非法");
            }
            if (maxBudget.signum() < 0) {
                throw invalid("maxBudget 不能为负数");
            }
            if (maxBudget.compareTo(MAX_BUDGET) > 0) {
                throw invalid("maxBudget 超出可存储范围");
            }
        }

        List<String> taskIds = new ArrayList<>();
        if (body.has("taskIds")) {
            JsonNode node = body.get("taskIds");
            if (node.isNull()) {
                throw invalid("taskIds 禁止显式 null");
            }
            if (!node.isArray()) {
                throw invalid("taskIds 必须是数组");
            }
            Set<String> seen = new HashSet<>();
            for (JsonNode item : node) {
                if (item == null || item.isNull() || !item.isTextual()) {
                    throw invalid("taskIds 的每一项必须是字符串");
                }
                String taskId = item.textValue();
                if (taskId.isBlank()) {
                    throw invalid("taskIds 不能包含空字符串");
                }
                if (taskId.length() > 128) {
                    throw invalid("单个 taskId 最长 128 个字符");
                }
                if (!seen.add(taskId)) {
                    throw invalid("taskIds 不能重复: " + taskId);
                }
                if (!EvalTaskCatalog.contains(taskId)) {
                    throw invalid("未知的 taskId（不在当前评测任务目录中）: " + taskId);
                }
                taskIds.add(taskId);
            }
        }

        return new Command(tasksetVersion, subsetId, modelVersion, promptVersion, mode,
                profileId, profileVersion, source, maxSteps, maxBudget, taskIds);
    }

    private static String requiredText(JsonNode body, String field, int maxLen) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            throw invalid(field + " 不能为空");
        }
        if (!node.isTextual()) {
            throw invalid(field + " 必须是字符串");
        }
        String value = node.textValue();
        if (value.isBlank()) {
            throw invalid(field + " 不能为空");
        }
        if (value.length() > maxLen) {
            throw invalid(field + " 最长 " + maxLen + " 个字符");
        }
        return value;
    }

    private static ApiException invalid(String detail) {
        return new ApiException(400, "invalid-argument", detail);
    }
}
