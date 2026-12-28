package com.the3Cgrp.zupptrade.core.notify;

import org.springframework.web.util.HtmlUtils;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

/**
 * Turns a notification into an email subject + plain-text and HTML bodies.
 *
 * <p>Subject: {@code [TAG] <trade code> · <event title>}, e.g. {@code [CRITICAL] FUT-20261226-003 · Exit failed}
 * or {@code [EXIT] T-20261229-0002 · Exit completed}. The tag is CRITICAL for every critical alert,
 * otherwise the kind of trade event (ENTRY / WATCH / READJUST / EXIT), falling back to the severity.
 *
 * <p>The body repeats the facts (severity, trade, event, time) and the agent's own message. Every
 * value placed into HTML is escaped. Emails carry only what the UI already shows — never tokens.
 */
public class NotificationRenderer {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm z", Locale.ENGLISH);

    /** Event → subject tag for non-critical alerts. Unlisted events use the severity (WARNING / INFO). */
    private static final Map<String, String> TAGS = Map.ofEntries(
            Map.entry("entry_filled", "ENTRY"),
            Map.entry("futures_entry_confirmed", "ENTRY"),
            Map.entry("futures_gtt_placed", "ENTRY"),
            Map.entry("t1_watch", "WATCH"),
            Map.entry("readjust_triggered", "READJUST"),
            Map.entry("readjust_success", "READJUST"),
            Map.entry("readjust_no_reentry", "READJUST"),
            Map.entry("readjust_reentry_stubbed", "READJUST"),
            Map.entry("exit_triggered", "EXIT"),
            Map.entry("exit_completed", "EXIT"),
            Map.entry("regime_guard_exit", "EXIT"),
            Map.entry("external_close", "EXIT"),
            Map.entry("expiry_settled", "EXIT"),
            Map.entry("futures_closed", "EXIT"),
            Map.entry("futures_invalidated", "FUTURES"),
            Map.entry("futures_stop_moved", "FUTURES"),
            Map.entry("test_email", "TEST"));

    /** Friendlier titles where the humanised event name reads badly. */
    private static final Map<String, String> TITLES = Map.ofEntries(
            Map.entry("t1_watch", "T1 watch"),
            Map.entry("futures_gtt_placed", "Futures order placed"),
            Map.entry("futures_entry_confirmed", "Futures entry confirmed"),
            Map.entry("futures_gtt_handoff_failed", "Futures handoff failed"),
            Map.entry("futures_eod_unresolved", "Futures EOD close unresolved"),
            Map.entry("futures_stop_moved", "Futures stop moved"),
            Map.entry("vix_extreme_pause", "VIX extreme — monitoring paused"),
            Map.entry("regime_guard_exit", "Regime guard exit (3:10)"),
            Map.entry("regime_deviation", "Market regime moved since entry"),
            Map.entry("test_email", "Test email"));

    private final NotificationProperties props;

    public NotificationRenderer(NotificationProperties props) {
        this.props = props;
    }

    public OutboundMessage render(NotificationView n, RecipientResolver.Recipients recipients) {
        String tag      = tag(n);
        String title    = title(n.event());
        String trade    = n.tradeCode() != null ? n.tradeCode() : "ZuppTrade";
        String time     = n.createdAt() == null ? "" :
                n.createdAt().atZoneSameInstant(ZoneId.of(props.getZone())).format(TIME_FMT);
        String message  = n.message() != null ? n.message() : "";
        String link     = props.getEmail().getUiBaseUrl();
        boolean hasLink = link != null && !link.isBlank();

        String subject = "[" + tag + "] " + trade + " · " + title;

        StringBuilder text = new StringBuilder()
                .append("Severity: ").append(n.type()).append('\n')
                .append("Trade:    ").append(trade).append('\n')
                .append("Event:    ").append(title).append('\n')
                .append("Time:     ").append(time).append('\n')
                .append('\n').append(message).append('\n');
        if (hasLink) text.append('\n').append("Open in ZuppTrade: ").append(link).append('\n');

        StringBuilder html = new StringBuilder()
                .append("<div style=\"font-family:Segoe UI,Arial,sans-serif;font-size:14px;color:#0F172A\">")
                .append("<p style=\"font-size:16px;font-weight:600;margin:0 0 12px;color:")
                .append(colour(n.type())).append("\">").append(esc(subject)).append("</p>")
                .append("<table cellpadding=\"6\" style=\"border-collapse:collapse;font-size:14px\">")
                .append(row("Severity", n.type()))
                .append(row("Trade", trade))
                .append(row("Event", title))
                .append(row("Time", time))
                .append("</table>")
                .append("<p style=\"margin:14px 0;white-space:pre-wrap\">").append(esc(message)).append("</p>");
        if (hasLink) {
            html.append("<p><a href=\"").append(esc(link)).append("\">Open in ZuppTrade</a></p>");
        }
        html.append("<p style=\"color:#64748B;font-size:12px\">Automated alert from ZuppTrade.</p></div>");

        return new OutboundMessage(recipients.to(), recipients.cc(), subject, text.toString(), html.toString());
    }

    static String tag(NotificationView n) {
        if ("CRITICAL".equals(n.type())) return "CRITICAL";
        String t = n.event() == null ? null : TAGS.get(n.event());
        return t != null ? t : (n.type() != null ? n.type() : "INFO");
    }

    /** {@code exit_completed} → {@code Exit completed}, unless a nicer title is mapped. */
    static String title(String event) {
        if (event == null || event.isBlank()) return "Alert";
        String mapped = TITLES.get(event);
        if (mapped != null) return mapped;
        String words = event.replace('_', ' ').trim();
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    private static String row(String label, String value) {
        return "<tr><td style=\"color:#64748B;padding-right:16px\">" + esc(label) + "</td><td><b>"
                + esc(value) + "</b></td></tr>";
    }

    private static String colour(String type) {
        if ("CRITICAL".equals(type)) return "#B91C1C";
        if ("WARNING".equals(type))  return "#92400E";
        return "#1D4ED8";
    }

    private static String esc(String s) {
        return s == null ? "" : HtmlUtils.htmlEscape(s);
    }
}
