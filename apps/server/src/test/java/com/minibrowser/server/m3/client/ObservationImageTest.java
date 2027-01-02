package com.minibrowser.server.m3.client;

import com.minibrowser.server.m3.agent.ChatMessage;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ObservationImageTest {
    @Test
    void usesOnlyConfiguredServiceAndNeverForwardsTheSignedAddress() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var key = "obs-s1-frame.jpg";
        var shot = new ScreenshotInfo(key, "https://untrusted.invalid/media/" + key + "?exp=1&sig=" + "a".repeat(64));
        server.createContext("/api/media/" + key, exchange -> {
            calls.incrementAndGet();
            var bytes = new byte[] {-1,-40,1,2,-1,-39};
            exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        server.start();
        try {
            var base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api";
            var obs = observation(shot, List.of());
            var data = ObservationImage.read(base, "s1", obs);
            assertThat(data).isNotBlank();
            var message = new ChatMessage("user", "example", data);
            assertThat(message.toWire().toString()).contains("data:image/jpeg;base64,").doesNotContain("sig=", key);
            assertThat(message.toString()).doesNotContain(data);
            assertThat(ChatMessage.user("plain").toWire().get("content")).isEqualTo("plain");
            assertThat(ObservationImage.read(base, "s2", obs)).isNull();
            var password = new NodeInfo(1, "password", "Password", null, "input", null, true, false, true);
            assertThat(ObservationImage.read(base, "s1", observation(shot, List.of(password)))).isNull();
            var otp = new NodeInfo(2, "textbox", "Code", null, "input", null, true, false, true);
            assertThat(ObservationImage.read(base, "s1", observation(shot, List.of(otp)))).isNull();
            for (String body : List.of("Cookie: test=DEMO", "验证码：000000", "Bearer DEMO")) {
                var privateText = new ObservationInfo("o", "AGENT", 1, "https://example.test", "Page", null, shot,
                        List.of(), 0, false, null, 1L, body, false, body.length());
                assertThat(ObservationImage.read(base, "s1", privateText)).isNull();
            }
            var incomplete = new ObservationInfo("o", "AGENT", 1, "https://example.test", "Page", null, shot,
                    List.of(), 0, false, null, 1L, "公开片段", true, 50000);
            assertThat(ObservationImage.read(base, "s1", incomplete)).isNull();
            var privateHeading = new ObservationInfo("o", "AGENT", 1, "https://example.test", "Page", null, shot,
                    List.of(), 0, false, null, 1L, "", false, 0, "token=DEMO");
            assertThat(ObservationImage.read(base, "s1", privateHeading)).isNull();
            assertThat(calls.get()).isEqualTo(1);
            var query = new NodeInfo(3, "textbox", "Search", "", "input", null, true, false, true);
            assertThat(ObservationImage.read(base, "s1", observation(shot, List.of(query)))).isEqualTo(data);
            assertThat(calls.get()).isEqualTo(2);
        } finally { server.stop(0); }
    }

    @Test
    void legacyVerificationLabelSuppressesValueEvenWithoutAutocompleteMetadata() {
        var code = new NodeInfo(4, "textbox", "Verification code", "CODE_SECRET", "input", null, true, false, true);
        assertThat(code.value()).isNull();
        assertThat(code.sensitiveInput()).isTrue();
    }

    private ObservationInfo observation(ScreenshotInfo shot, List<NodeInfo> nodes) {
        return new ObservationInfo("o", "AGENT", 1, "https://example.test", "Page", null, shot,
                nodes, nodes.size(), false, null, 1L);
    }
}
