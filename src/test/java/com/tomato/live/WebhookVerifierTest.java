package com.tomato.live;

import com.tomato.live.common.ApiException;
import com.tomato.live.payments.WebhookVerifier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookVerifierTest {
    static final String SECRET = "whsec_aiopen_r2_test";
    static final String BODY = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"x\",\"amount\":240.00}}";

    @Test
    void acceptsValidSignature() {
        long now = 1_766_000_000L;
        String header = WebhookVerifier.sign(SECRET, now, BODY);
        assertThat(WebhookVerifier.verify(header, BODY, SECRET, 300, now + 10)).isEqualTo(now);
    }

    @Test
    void matchesKnownVector() {
        // hex(HMAC-SHA256("whsec_aiopen_r2_test", "1700000000.{}")) computed independently with Python's hmac module
        String header = WebhookVerifier.sign(SECRET, 1_700_000_000L, "{}");
        assertThat(header).isEqualTo("t=1700000000,v1=" + HmacVector.EXPECTED);
    }

    @Test
    void rejectsForgedSignature() {
        long now = 1_766_000_000L;
        String header = WebhookVerifier.sign("whsec_wrong", now, BODY);
        assertThatThrownBy(() -> WebhookVerifier.verify(header, BODY, SECRET, 300, now))
                .isInstanceOf(ApiException.class).hasMessageContaining("signature does not match");
    }

    @Test
    void rejectsTamperedBody() {
        long now = 1_766_000_000L;
        String header = WebhookVerifier.sign(SECRET, now, BODY);
        assertThatThrownBy(() -> WebhookVerifier.verify(header, BODY.replace("240.00", "1.00"), SECRET, 300, now))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsReplayOutsideWindow() {
        long then = 1_766_000_000L;
        String header = WebhookVerifier.sign(SECRET, then, BODY);
        assertThatThrownBy(() -> WebhookVerifier.verify(header, BODY, SECRET, 300, then + 301))
                .isInstanceOf(ApiException.class).hasMessageContaining("tolerance");
    }

    @Test
    void rejectsMalformedHeader() {
        assertThatThrownBy(() -> WebhookVerifier.verify("garbage", BODY, SECRET, 300, 0)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> WebhookVerifier.verify(null, BODY, SECRET, 300, 0)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> WebhookVerifier.verify("t=1,v1=zz", BODY, SECRET, 300, 1)).isInstanceOf(ApiException.class);
    }
}
