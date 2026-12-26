package com.the3Cgrp.zupptrade.core.notify;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.the3Cgrp.zupptrade.core.notify.NotifyTestData.*;
import static org.assertj.core.api.Assertions.assertThat;

class NotificationRendererTest {

    private static final RecipientResolver.Recipients TO =
            new RecipientResolver.Recipients(List.of("trader@example.com"), List.of());

    @Test
    void criticalSubject_hasTagTradeCodeAndTitle() {
        NotificationRenderer r = new NotificationRenderer(props());

        OutboundMessage m = r.render(ownedBy("CRITICAL", "exit_failed"), TO);

        assertThat(m.subject()).isEqualTo("[CRITICAL] T-20261229-0002 · Exit failed");
        assertThat(m.to()).containsExactly("trader@example.com");
    }

    @Test
    void tradeEventTag_usedForNonCritical() {
        NotificationRenderer r = new NotificationRenderer(props());

        assertThat(r.render(ownedBy("INFO", "exit_completed"), TO).subject())
                .isEqualTo("[EXIT] T-20261229-0002 · Exit completed");
        assertThat(r.render(ownedBy("WARNING", "t1_watch"), TO).subject())
                .isEqualTo("[WATCH] T-20261229-0002 · T1 watch");
        assertThat(r.render(ownedBy("INFO", "futures_entry_confirmed"), TO).subject())
                .startsWith("[ENTRY]");
        // unmapped event → severity tag, humanised title
        assertThat(r.render(ownedBy("WARNING", "some_new_event"), TO).subject())
                .isEqualTo("[WARNING] T-20261229-0002 · Some new event");
    }

    @Test
    void noTradeCode_usesProductName() {
        NotificationRenderer r = new NotificationRenderer(props());
        NotificationView n = new NotificationView(UUID.randomUUID(), null, UUID.randomUUID(), "INFO",
                "test_email", "hello", NOW, null, "a@example.com", null, true);

        assertThat(r.render(n, TO).subject()).isEqualTo("[TEST] ZuppTrade · Test email");
    }

    @Test
    void body_showsIstTime_message_andLinkWhenConfigured() {
        NotificationProperties p = props();
        p.getEmail().setUiBaseUrl("https://zupptrade.example.com");
        NotificationRenderer r = new NotificationRenderer(p);

        OutboundMessage m = r.render(ownedBy("CRITICAL", "exit_failed"), TO);

        assertThat(m.textBody()).contains("29 Dec 2026, 14:47 IST")
                .contains("position may still be open")
                .contains("Open in ZuppTrade: https://zupptrade.example.com");
        assertThat(m.htmlBody()).contains("href=\"https://zupptrade.example.com\"");
    }

    @Test
    void noLink_whenUiBaseUrlBlank() {
        OutboundMessage m = new NotificationRenderer(props()).render(ownedBy("INFO", "entry_filled"), TO);

        assertThat(m.textBody()).doesNotContain("Open in ZuppTrade");
        assertThat(m.htmlBody()).doesNotContain("href=");
    }

    @Test
    void html_escapesEveryValue() {
        NotificationView n = new NotificationView(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "WARNING", "regime_deviation", "<script>alert('x')</script> P&L", NOW,
                "<b>T-1</b>", "a@example.com", null, true);

        OutboundMessage m = new NotificationRenderer(props()).render(n, TO);

        assertThat(m.htmlBody()).doesNotContain("<script>").doesNotContain("<b>T-1</b>")
                .contains("&lt;script&gt;").contains("P&amp;L");
        assertThat(m.textBody()).contains("<script>");   // plain text is not HTML — left as-is
    }

    @Test
    void title_humanisesAndMaps() {
        assertThat(NotificationRenderer.title("exit_completed")).isEqualTo("Exit completed");
        assertThat(NotificationRenderer.title("vix_extreme_pause")).isEqualTo("VIX extreme — monitoring paused");
        assertThat(NotificationRenderer.title(null)).isEqualTo("Alert");
    }
}
