package com.the3Cgrp.zupptrade.core.notify;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Settings for alert delivery ({@code zupptrade.notify.*}). Everything that could vary between
 * environments lives here; SMTP host/port/credentials are Spring Boot's own {@code spring.mail.*}
 * (supplied by the {@code SPRING_MAIL_*} env vars — never committed).
 *
 * <p>Delivery is OFF unless {@code zupptrade.notify.enabled=true} (env {@code ZUPPTRADE_NOTIFY_ENABLED}),
 * so local runs never email anyone by accident.
 */
@ConfigurationProperties(prefix = "zupptrade.notify")
public class NotificationProperties {

    /** Master switch for the outbox relay in this agent. */
    private boolean enabled = false;
    /** Zone used to print alert times in emails. */
    private String zone = "Asia/Kolkata";

    private final Relay relay = new Relay();
    private final Email email = new Email();

    public boolean isEnabled()          { return enabled; }
    public void setEnabled(boolean v)   { this.enabled = v; }
    public String getZone()             { return zone; }
    public void setZone(String v)       { this.zone = v; }
    public Relay getRelay()             { return relay; }
    public Email getEmail()             { return email; }

    /** Outbox relay timing — retries happen across polls (never in-thread sleeps). */
    public static class Relay {
        /** Delay between polls. */
        private Duration pollInterval = Duration.ofSeconds(10);
        /** Delay before the first poll after startup. */
        private Duration initialDelay = Duration.ofSeconds(20);
        /** Rows claimed per poll. */
        private int batchSize = 20;
        /** How long a claim is held; an expired claim (crashed relay) is picked up again. */
        private Duration lease = Duration.ofMinutes(2);
        /** Total send attempts before a row is marked FAILED. */
        private int maxAttempts = 3;
        /** Wait before retry N (index = attempts already made − 1; the last value repeats). */
        private List<Duration> backoff = new ArrayList<>(List.of(
                Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10)));
        /** Alerts older than this are SKIPPED instead of being emailed late (e.g. after downtime). */
        private Duration maxAge = Duration.ofMinutes(30);

        public Duration getPollInterval()          { return pollInterval; }
        public void setPollInterval(Duration v)    { this.pollInterval = v; }
        public Duration getInitialDelay()          { return initialDelay; }
        public void setInitialDelay(Duration v)    { this.initialDelay = v; }
        public int getBatchSize()                  { return batchSize; }
        public void setBatchSize(int v)            { this.batchSize = v; }
        public Duration getLease()                 { return lease; }
        public void setLease(Duration v)           { this.lease = v; }
        public int getMaxAttempts()                { return maxAttempts; }
        public void setMaxAttempts(int v)          { this.maxAttempts = v; }
        public List<Duration> getBackoff()         { return backoff; }
        public void setBackoff(List<Duration> v)   { this.backoff = v; }
        public Duration getMaxAge()                { return maxAge; }
        public void setMaxAge(Duration v)          { this.maxAge = v; }
    }

    /** Email channel settings. */
    public static class Email {
        /** From header, e.g. {@code ZuppTrade Alerts <alerts@example.com>}. Blank → the SMTP username. */
        private String from;
        /** Receive alerts that have no owner (system alerts) and, optionally, a copy of every CRITICAL. */
        private List<String> adminRecipients = new ArrayList<>();
        /** CC the admin recipients on every CRITICAL alert, whoever owns it. */
        private boolean ccAdminOnCritical = true;
        /** UI base URL for the "Open in ZuppTrade" link. Blank → no link. */
        private String uiBaseUrl;

        public String getFrom()                       { return from; }
        public void setFrom(String v)                 { this.from = v; }
        public List<String> getAdminRecipients()      { return adminRecipients; }
        public void setAdminRecipients(List<String> v){ this.adminRecipients = v; }
        public boolean isCcAdminOnCritical()          { return ccAdminOnCritical; }
        public void setCcAdminOnCritical(boolean v)   { this.ccAdminOnCritical = v; }
        public String getUiBaseUrl()                  { return uiBaseUrl; }
        public void setUiBaseUrl(String v)            { this.uiBaseUrl = v; }
    }
}
