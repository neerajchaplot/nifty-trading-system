package com.the3Cgrp.zupptrade.agent3.controller;

import com.the3Cgrp.zupptrade.agent3.repository.NotificationOutboxStatusRepository;
import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.security.AuthenticatedUser;
import com.the3Cgrp.zupptrade.core.security.OwnershipGuard;
import com.the3Cgrp.zupptrade.core.security.UserContext;
import com.the3Cgrp.zupptrade.core.security.UserIdentityFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Operator test endpoints: admin JWT → emails that admin; internal X-API-Key → X-User-Id profile or
 * admin recipients; anonymous 401; non-admin 403. Simulation never creates a critical_alerts card.
 */
class NotificationTestControllerTest {

    private final AlertService alertService = mock(AlertService.class);
    private final NotificationOutboxStatusRepository statusRepo = mock(NotificationOutboxStatusRepository.class);
    private final UserContext userContext = new UserContext();
    private final OwnershipGuard guard = new OwnershipGuard(userContext);

    @AfterEach
    void clear() {
        userContext.clear();
    }

    private NotificationTestController controller(String enabled) {
        return new NotificationTestController(alertService, guard, statusRepo, enabled);
    }

    private static MockHttpServletRequest internal() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setAttribute(UserIdentityFilter.INTERNAL_CALLER_ATTR, Boolean.TRUE);
        return r;
    }

    @Test
    void admin_queuesTestAlertForThemselves() {
        UUID admin = UUID.randomUUID();
        userContext.set(new AuthenticatedUser(admin, null, true, null));

        var resp = controller("true").sendTest(new MockHttpServletRequest());

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resp.getBody()).containsEntry("queued", 1).containsEntry("deliveryEnabled", true);
        verify(alertService).notifyOnly(eq("INFO"), eq(admin), eq("test_email"), contains("test alert"));
    }

    @Test
    void deliveryOff_saysNothingWillBeSentHere() {
        userContext.set(new AuthenticatedUser(UUID.randomUUID(), null, true, null));

        var body = controller("").sendTest(new MockHttpServletRequest()).getBody();

        assertThat(body).containsEntry("deliveryEnabled", false);
        assertThat((String) body.get("note")).contains("ZUPPTRADE_NOTIFY_ENABLED");
    }

    @Test
    void nonAdmin_forbidden() {
        userContext.set(new AuthenticatedUser(UUID.randomUUID(), null, false, null));

        assertThatThrownBy(() -> controller("true").simulate(new MockHttpServletRequest()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(alertService);
    }

    @Test
    void anonymous_unauthorized() {
        assertThatThrownBy(() -> controller("true").sendTest(new MockHttpServletRequest()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void internalKey_noUser_goesToAdminRecipients() {
        var body = controller("true").sendTest(internal()).getBody();

        verify(alertService).notifyOnly(eq("INFO"), isNull(), eq("test_email"), anyString());
        assertThat((String) body.get("recipient")).contains("ZUPPTRADE_NOTIFY_ADMIN_RECIPIENTS");
    }

    @Test
    void internalKey_withForwardedUser_goesToThatUser_evenThoughNotAdmin() {
        UUID user = UUID.randomUUID();
        userContext.set(new AuthenticatedUser(user, null, false, null));   // X-User-Id path is never admin

        controller("true").sendTest(internal());

        verify(alertService).notifyOnly(eq("INFO"), eq(user), eq("test_email"), anyString());
    }

    @Test
    void simulate_queuesEveryTradeTriggerType_markedSimulation() {
        var resp = controller("true").simulate(internal());

        int n = NotificationTestController.SCENARIO.size();
        assertThat(resp.getBody()).containsEntry("queued", n);
        verify(alertService, times(n)).notifyOnly(anyString(), isNull(), anyString(),
                startsWith(NotificationTestController.SIM));
        Set<String> events = NotificationTestController.SCENARIO.stream()
                .map(NotificationTestController.Sample::event).collect(Collectors.toSet());
        assertThat(events).contains("entry_filled", "slippage_alert", "t1_watch", "readjust_triggered",
                "exit_triggered", "exit_completed", "exit_failed", "futures_entry_confirmed", "futures_invalidated");
        assertThat(NotificationTestController.SCENARIO).extracting(NotificationTestController.Sample::type)
                .containsOnly("INFO", "WARNING", "CRITICAL").contains("CRITICAL");
        // Simulation must never go through the card-creating paths.
        verify(alertService, never()).critical(any(), anyString(), anyString());
        verify(alertService, never()).critical(any(), anyString(), anyString(), anyString());
    }

    @Test
    void outbox_returnsRowsSince_andValidatesInput() {
        List<Map<String, Object>> rows = List.of(Map.of("status", "SENT"));
        when(statusRepo.recent(any(), eq(5))).thenReturn(rows);

        var body = controller("true").outbox(internal(), "2026-12-26T10:00:00Z", 5);

        assertThat(body).containsEntry("rows", rows);
        verify(statusRepo).recent(Instant.parse("2026-12-26T10:00:00Z"), 5);
        assertThatThrownBy(() -> controller("true").outbox(internal(), "yesterday", 5))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller("true").outbox(internal(), null, 500))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void outbox_anonymous_unauthorized() {
        assertThatThrownBy(() -> controller("true").outbox(new MockHttpServletRequest(), null, 5))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(statusRepo);
    }
}
