package com.minibrowser.server.m3.agent;

import com.minibrowser.server.m3.client.BoundsInfo;
import com.minibrowser.server.m3.client.DialogInfo;
import com.minibrowser.server.m3.client.NodeInfo;
import com.minibrowser.server.m3.client.ObservationInfo;
import com.minibrowser.server.m3.support.TextUtils;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 把 M2 的 Observation 格式化进模型 prompt：URL/标题/原生对话框 + 可交互节点列表（ref/role/name/value/
 * htmlTag/bounds/enabled/focused/inViewport），并限制节点数与总字符数，避免 prompt 爆炸。
 */
@Component
public class ObservationFormatter {

    public static final int DEFAULT_MAX_NODES = 80;
    public static final int DEFAULT_MAX_CHARS = 12000;

    public String format(ObservationInfo obs) {
        return format(obs, DEFAULT_MAX_NODES, DEFAULT_MAX_CHARS);
    }

    public String format(ObservationInfo obs, int maxNodes, int maxChars) {
        if (obs == null) return "（尚未取得页面观测）";
        StringBuilder sb = new StringBuilder();
        sb.append("URL: ").append(obs.url() == null ? "(unknown)" : TextUtils.truncate(obs.url(), 500)).append('\n');
        sb.append("标题: ").append(obs.title() == null ? "" : TextUtils.truncate(obs.title(), 200)).append('\n');
        DialogInfo dialog = obs.dialog();
        if (dialog != null) {
            sb.append("原生对话框: kind=").append(dialog.kind()).append(" message=").append(TextUtils.truncate(dialog.message(), 300)).append('\n');
        }
        List<NodeInfo> nodes = obs.nodes() == null ? List.of() : obs.nodes();
        Integer total = obs.nodeTotal();
        sb.append("节点总数: ").append(total == null ? nodes.size() : total)
                .append(Boolean.TRUE.equals(obs.truncated()) ? "（上游已截断）" : "").append('\n');
        sb.append("可交互节点（格式 [ref] role \"name\" value=\"...\" tag bounds=flags）:\n");
        int shown = 0;
        boolean cut = false;
        for (NodeInfo n : nodes) {
            if (shown >= Math.max(0, maxNodes)) {
                cut = true;
                break;
            }
            String line = formatNode(n);
            if (sb.length() + line.length() + 1 > Math.max(200, maxChars)) {
                cut = true;
                break;
            }
            sb.append(line).append('\n');
            shown++;
        }
        if (cut) {
            sb.append("...（节点列表已截断，展示 ").append(shown).append("/").append(nodes.size())
                    .append("；可用 extract 读取页面文本或 scroll 查看更多）\n");
        }
        if (nodes.isEmpty()) {
            sb.append("（当前页面没有可交互节点，可考虑 wait / extract / navigate / finish）\n");
        }
        return sb.toString();
    }

    private String formatNode(NodeInfo n) {
        StringBuilder line = new StringBuilder();
        line.append('[').append(n.ref()).append("] ");
        line.append(n.role() == null ? "-" : n.role()).append(' ');
        line.append('"').append(TextUtils.truncate(n.name() == null ? "" : n.name().replace('\n', ' '), 120)).append('"');
        if (n.value() != null && !n.value().isEmpty()) {
            line.append(" value=\"").append(TextUtils.truncate(n.value().replace('\n', ' '), 120)).append('"');
        }
        if (n.htmlTag() != null) line.append(" tag=").append(n.htmlTag());
        BoundsInfo b = n.bounds();
        if (b != null) {
            line.append(" bounds=").append(b.x()).append(',').append(b.y()).append(',').append(b.width()).append(',').append(b.height());
        }
        StringBuilder flags = new StringBuilder();
        if (!n.enabled()) flags.append(" disabled");
        if (n.focused()) flags.append(" focused");
        if (!n.inViewport()) flags.append(" offscreen");
        if (flags.length() > 0) line.append(" [").append(flags.toString().trim()).append(']');
        return line.toString();
    }
}
