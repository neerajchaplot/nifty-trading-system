package com.the3Cgrp.zupptrade.core.notify;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static com.the3Cgrp.zupptrade.core.notify.NotifyTestData.*;
import static org.assertj.core.api.Assertions.assertThat;

class RecipientResolverTest {

    @Test
    void owner_getsLoginEmail_noCcOnInfo() {
        RecipientResolver r = new RecipientResolver(props("admin@example.com").getEmail());

        RecipientResolver.Recipients out = r.resolve(ownedBy("INFO", "entry_filled"));

        assertThat(out.to()).containsExactly("trader@example.com");
        assertThat(out.cc()).isEmpty();
    }

    @Test
    void notifyEmailOverride_winsOverLoginEmail() {
        RecipientResolver r = new RecipientResolver(props().getEmail());

        RecipientResolver.Recipients out = r.resolve(
                view("INFO", "exit_completed", UUID.randomUUID(), "login@example.com", "alerts@example.com", true));

        assertThat(out.to()).containsExactly("alerts@example.com");
    }

    @Test
    void critical_ccsAdmins() {
        RecipientResolver r = new RecipientResolver(props("admin@example.com").getEmail());

        RecipientResolver.Recipients out = r.resolve(ownedBy("CRITICAL", "exit_failed"));

        assertThat(out.to()).containsExactly("trader@example.com");
        assertThat(out.cc()).containsExactly("admin@example.com");
    }

    @Test
    void critical_noDuplicateCc_whenOwnerIsTheAdmin() {
        RecipientResolver r = new RecipientResolver(props("Trader@Example.com").getEmail());

        RecipientResolver.Recipients out = r.resolve(ownedBy("CRITICAL", "exit_failed"));

        assertThat(out.to()).containsExactly("trader@example.com");
        assertThat(out.cc()).isEmpty();
    }

    @Test
    void ccOnCriticalDisabled_noCc() {
        NotificationProperties p = props("admin@example.com");
        p.getEmail().setCcAdminOnCritical(false);
        RecipientResolver r = new RecipientResolver(p.getEmail());

        assertThat(r.resolve(ownedBy("CRITICAL", "exit_failed")).cc()).isEmpty();
    }

    @Test
    void noOwner_goesToAdmins() {
        RecipientResolver r = new RecipientResolver(props("admin@example.com", " ", "ops@example.com").getEmail());

        RecipientResolver.Recipients out = r.resolve(view("WARNING", "vix_extreme_pause", null, null, null, false));

        assertThat(out.to()).containsExactly("admin@example.com", "ops@example.com");
    }

    @Test
    void optedOutOwner_infoIsNotSent() {
        RecipientResolver r = new RecipientResolver(props("admin@example.com").getEmail());

        RecipientResolver.Recipients out = r.resolve(
                view("INFO", "entry_filled", UUID.randomUUID(), "trader@example.com", null, false));

        assertThat(out.isEmpty()).isTrue();
    }

    @Test
    void optedOutOwner_criticalStillReachesAdmins() {
        RecipientResolver r = new RecipientResolver(props("admin@example.com").getEmail());

        RecipientResolver.Recipients out = r.resolve(
                view("CRITICAL", "exit_failed", UUID.randomUUID(), "trader@example.com", null, false));

        assertThat(out.to()).containsExactly("admin@example.com");
        assertThat(out.cc()).isEmpty();
    }

    @Test
    void ownerWithoutEmail_andNoAdmins_isEmpty() {
        RecipientResolver r = new RecipientResolver(props().getEmail());

        assertThat(r.resolve(view("WARNING", "t1_watch", UUID.randomUUID(), null, " ", true)).isEmpty()).isTrue();
    }
}
