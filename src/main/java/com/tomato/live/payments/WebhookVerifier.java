package com.tomato.live.payments;

import com.tomato.live.common.ApiException;
import org.springframework.http.HttpStatus;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 * Checks the HMAC in constant time, then that t is within the tolerance window (replay defence).
 */
public final class WebhookVerifier {
    private WebhookVerifier() {}

    public static long verify(String header, String rawBody, String secret, long toleranceSeconds, long nowSeconds) {
        if (header == null || header.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SIGNATURE_HEADER", "X-Signature header is required");
        }
        Long t = null;
        List<String> sigs = new ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            switch (kv[0].trim()) {
                case "t" -> {
                    try { t = Long.parseLong(kv[1].trim()); } catch (NumberFormatException ignored) { }
                }
                case "v1" -> sigs.add(kv[1].trim().toLowerCase());
                default -> { }
            }
        }
        if (t == null || sigs.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SIGNATURE_HEADER", "X-Signature must be t=<unix>,v1=<hex>");
        }
        byte[] expected = hmac(secret, t + "." + (rawBody == null ? "" : rawBody));
        boolean match = false;
        for (String s : sigs) {
            byte[] given;
            try { given = HexFormat.of().parseHex(s); } catch (IllegalArgumentException e) { continue; }
            if (MessageDigest.isEqual(expected, given)) match = true;
        }
        if (!match) throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature does not match");
        if (Math.abs(nowSeconds - t) > toleranceSeconds) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_SIGNATURE",
                    "Webhook timestamp is outside the " + toleranceSeconds + "s tolerance window");
        }
        return t;
    }

    public static byte[] hmac(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sign(String secret, long t, String body) {
        return "t=" + t + ",v1=" + HexFormat.of().formatHex(hmac(secret, t + "." + body));
    }
}
