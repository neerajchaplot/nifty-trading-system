package com.the3Cgrp.zupptrade.core.notify;

import com.the3Cgrp.zupptrade.core.notify.OutboxRepository.ClaimedRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.the3Cgrp.zupptrade.core.notify.NotifyTestData.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Relay decisions per row, with a mocked repository and channel (no DB, no SMTP). */
@ExtendWith(MockitoExtension.class)
class OutboxRelayTest {

    private static final String ME = "agent3-monitor@test";

    @Mock private OutboxRepository repo;
    @Mock private NotificationChannel email;

    private NotificationProperties props;
    private OutboxRelay relay;

    @BeforeEach
    void setUp() {
        props = props("admin@example.com");
        lenient().when(email.type()).thenReturn(ChannelType.EMAIL);
        Clock clock = Clock.fixed(NOW.plusMinutes(1).toInstant(), ZoneOffset.UTC);
        relay = new OutboxRelay(repo, List.of(email), new RecipientResolver(props.getEmail()),
                new NotificationRenderer(props), props.getRelay(), ME, clock);
    }

    private ClaimedRow claim(NotificationView n, int attempts) {
        ClaimedRow row = new ClaimedRow(UUID.randomUUID(), n.id(), ChannelType.EMAIL, attempts);
        when(repo.claimBatch(eq(ME), eq(ChannelType.EMAIL), any(), anyInt())).thenReturn(List.of(row));
        when(repo.loadNotification(n.id())).thenReturn(Optional.of(n));
        return row;
    }

    @Test
    void success_sendsAndMarksSent() {
        NotificationView n = ownedBy("CRITICAL", "exit_failed");
        ClaimedRow row = claim(n, 1);

        int handled = relay.runOnce();

        assertThat(handled).isEqualTo(1);
        ArgumentCaptor<OutboundMessage> sent = ArgumentCaptor.forClass(OutboundMessage.class);
        verify(email).send(sent.capture());
        assertThat(sent.getValue().to()).containsExactly("trader@example.com");
        assertThat(sent.getValue().cc()).containsExactly("admin@example.com");
        assertThat(sent.getValue().subject()).startsWith("[CRITICAL]");
        verify(repo).markSent(row.id(), ME, "trader@example.com cc:admin@example.com");
    }

    @Test
    void failure_beforeMaxAttempts_schedulesRetryWithBackoff() {
        NotificationView n = ownedBy("INFO", "entry_filled");
        ClaimedRow row = claim(n, 1);
        doThrow(new NotificationDeliveryException("connect timed out", null)).when(email).send(any());

        relay.runOnce();

        verify(repo).scheduleRetry(row.id(), ME, "connect timed out", Duration.ofSeconds(30));
        verify(repo, never()).markSent(any(), any(), any());
        verify(repo, never()).markFailed(any(), any(), any());
    }

    @Test
    void failure_onLastAttempt_marksFailed() {
        NotificationView n = ownedBy("INFO", "entry_filled");
        ClaimedRow row = claim(n, 3);
        doThrow(new NotificationDeliveryException("535 auth failed", null)).when(email).send(any());

        relay.runOnce();

        verify(repo).markFailed(row.id(), ME, "535 auth failed");
        verify(repo, never()).scheduleRetry(any(), any(), any(), any());
    }

    @Test
    void staleNotification_isSkippedNotSent() {
        NotificationView fresh = ownedBy("INFO", "entry_filled");
        NotificationView stale = new NotificationView(fresh.id(), fresh.tradeId(), fresh.userProfileId(),
                fresh.type(), fresh.event(), fresh.message(), NOW.minusHours(2), fresh.tradeCode(),
                fresh.ownerEmail(), null, true);
        ClaimedRow row = claim(stale, 1);

        relay.runOnce();

        verify(email, never()).send(any());
        verify(repo).markSkipped(eq(row.id()), eq(ME), startsWith("stale"));
    }

    @Test
    void optedOutOwner_isSkipped() {
        NotificationView n = view("INFO", "exit_completed", UUID.randomUUID(), "trader@example.com", null, false);
        ClaimedRow row = claim(n, 1);

        relay.runOnce();

        verify(email, never()).send(any());
        verify(repo).markSkipped(eq(row.id()), eq(ME), startsWith("no recipient"));
    }

    @Test
    void missingNotification_isSkipped() {
        ClaimedRow row = new ClaimedRow(UUID.randomUUID(), UUID.randomUUID(), ChannelType.EMAIL, 1);
        when(repo.claimBatch(any(), any(), any(), anyInt())).thenReturn(List.of(row));
        when(repo.loadNotification(row.notificationId())).thenReturn(Optional.empty());

        relay.runOnce();

        verify(repo).markSkipped(row.id(), ME, "notification row not found");
    }

    @Test
    void oneBadRow_doesNotBlockTheNext() {
        NotificationView bad = ownedBy("INFO", "entry_filled");
        NotificationView good = ownedBy("INFO", "exit_completed");
        ClaimedRow r1 = new ClaimedRow(UUID.randomUUID(), bad.id(), ChannelType.EMAIL, 1);
        ClaimedRow r2 = new ClaimedRow(UUID.randomUUID(), good.id(), ChannelType.EMAIL, 1);
        when(repo.claimBatch(any(), any(), any(), anyInt())).thenReturn(List.of(r1, r2));
        when(repo.loadNotification(bad.id())).thenThrow(new RuntimeException("db blip"));
        when(repo.loadNotification(good.id())).thenReturn(Optional.of(good));

        relay.runOnce();

        verify(repo).scheduleRetry(eq(r1.id()), eq(ME), eq("db blip"), any());
        verify(repo).markSent(eq(r2.id()), eq(ME), any());
    }

    @Test
    void claimFailure_neverThrows() {
        when(repo.claimBatch(any(), any(), any(), anyInt())).thenThrow(new RuntimeException("db down"));

        assertThat(relay.runOnce()).isZero();
        verify(email, never()).send(any());
    }

    @Test
    void claim_usesConfiguredLeaseAndBatchSize() {
        when(repo.claimBatch(any(), any(), any(), anyInt())).thenReturn(List.of());

        relay.runOnce();

        verify(repo).claimBatch(ME, ChannelType.EMAIL, Duration.ofMinutes(2), 20);
    }

    @Test
    void backoff_lastValueRepeats() {
        assertThat(relay.backoffFor(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(relay.backoffFor(2)).isEqualTo(Duration.ofMinutes(2));
        assertThat(relay.backoffFor(3)).isEqualTo(Duration.ofMinutes(10));
        assertThat(relay.backoffFor(9)).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void lifecycle_startAndStop() {
        props.getRelay().setInitialDelay(Duration.ofHours(1));   // never actually polls in this test
        relay.start();
        assertThat(relay.isRunning()).isTrue();
        relay.stop();
        assertThat(relay.isRunning()).isFalse();
    }
}
