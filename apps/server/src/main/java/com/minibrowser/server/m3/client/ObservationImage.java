package com.minibrowser.server.m3.client;
import com.minibrowser.server.m3.support.CredentialRedactor;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Base64;

// 任何失败都回退到文本，不转发签名或鉴权头。
public final class ObservationImage {
    private static final int MAX_BYTES = 1024 * 1024;
    private ObservationImage() {}
    public static String read(String baseUrl, String sessionId, ObservationInfo obs) {
        if (obs.dialog() != null || obs.screenshot() == null || obs.nodes() == null
                || Boolean.TRUE.equals(obs.truncated()) || sessionId == null) return null;
        // 观测不完整或出现凭据时仅使用已脱敏的文本。
        if (Boolean.TRUE.equals(obs.visibleTextTruncated()) || CredentialRedactor.containsCredentials(obs.url())
                || CredentialRedactor.containsCredentials(obs.title()) || CredentialRedactor.containsCredentials(obs.mainHeading())
                || CredentialRedactor.containsCredentials(obs.visibleText())) return null;
        for (var node : obs.nodes()) {
            if (node.sensitiveInput() || CredentialRedactor.containsCredentials(node.name())
                    || CredentialRedactor.containsCredentials(node.value())) return null;
        }
        String key = obs.screenshot().key();
        if (key == null || !key.startsWith("obs-" + sessionId + "-") || !key.matches("obs-[A-Za-z0-9_-]+[.]jpg")) return null;
        HttpURLConnection connection = null;
        try {
            URI signed = URI.create(obs.screenshot().url());
            String query = signed.getRawQuery();
            if (query == null || !query.matches("exp=[0-9]+&sig=[a-fA-F0-9]{64}")
                    || !signed.getRawPath().endsWith("/media/" + key)) return null;
            URI media = URI.create(ClientHttpSupport.normalizeBaseUrl(baseUrl) + "/media/" + key + "?" + query);
            connection = (HttpURLConnection) media.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(2500);
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_BYTES
                    || !"image/jpeg".equalsIgnoreCase(connection.getContentType())) return null;
            try (var input = connection.getInputStream()) {
                byte[] bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES || bytes.length < 4 || bytes[0] != (byte) 0xff
                        || bytes[1] != (byte) 0xd8 || bytes[bytes.length - 2] != (byte) 0xff
                        || bytes[bytes.length - 1] != (byte) 0xd9) return null;
                return Base64.getEncoder().encodeToString(bytes);
            }
        } catch (IOException | RuntimeException ignored) { return null; } finally { if (connection != null) connection.disconnect(); }
    }
}
