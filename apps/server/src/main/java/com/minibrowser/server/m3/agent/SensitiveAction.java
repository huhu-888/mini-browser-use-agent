package com.minibrowser.server.m3.agent;
import com.minibrowser.server.m3.client.NodeInfo;
import com.minibrowser.server.m3.client.ObservationInfo;
import com.minibrowser.server.m3.support.TextUtils;
import java.text.Normalizer;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

// 只在本次运行内比较被批准的操作和页面，不把页面全文写入确认事件。
public record SensitiveAction(String url, String title, String visibleText, String label,
                              Map<String, Object> arguments, boolean manualOnly) {
    private static final Pattern RISK = Pattern.compile("支付|付款|下单|提交订单|确认购买|立即购买|转账|汇款|删除|清空|注销账号|"
            + "\\b(pay|place order|buy now|confirm purchase|send money|transfer funds|delete|erase|remove account)\\b",
            Pattern.CASE_INSENSITIVE);
    public static SensitiveAction detect(ObservationInfo obs, AgentAction action) {
        if (obs.dialog() != null) return new SensitiveAction(obs.url(), obs.title(), null, "页面弹窗", Map.of(), true);
        if (!"click".equals(action.action())) return null;
        var args = action.args();
        Integer ref = ActionParser.asInt(args.get("ref"));
        var target = args.get("target") instanceof Map<?, ?> nested ? nested : args;
        String label = ref == null ? String.valueOf(target.get("name")) : "";
        if (ref != null && obs.nodes() != null) {
            for (NodeInfo node : obs.nodes()) {
                if (node.ref() == ref) { label = node.name() == null ? "" : node.name(); break; }
            }
        }
        String normalized = Normalizer.normalize(label, Normalizer.Form.NFKC).replaceAll("\\p{Cf}", "").replaceAll("\\s+", " ").trim();
        if (!RISK.matcher(normalized).find()) return null;
        return new SensitiveAction(obs.url(), obs.title(), obs.visibleText(), normalized, args,
                ref == null || Boolean.TRUE.equals(obs.visibleTextTruncated()));
    }

    public AgentAction question() {
        String text = manualOnly ? "当前页面需要人工处理，请接管浏览器核对后再归还。" : "是否允许在当前页面点击「" + TextUtils.truncate(label, 120) + "」？仅本次有效。";
        return new AgentAction("ask_human", Map.of(), null, null, text, List.of());
    }
}
