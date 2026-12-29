package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

class OwnerLinkTicketsTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final OwnerLinkTickets tickets = new OwnerLinkTickets();

    @Test
    void ticketExpiresAtEveryStageAndANewOneReplacesIt() {
        at(START);
        String issued = tickets.issue("google", "u1", 0, "s1");
        String opened = tickets.issue("naver", "u1", 0, "s1");
        assertThat(issued).matches("[0-9a-f]{64}").isNotEqualTo(opened);
        String marker = tickets.open(opened).id();
        assertThat(marker).isNotEqualTo(opened);

        at(START.plus(Duration.ofMinutes(5)));
        assertStatus(() -> tickets.open(issued), HttpStatus.CONFLICT);
        assertThat(tickets.verify(marker, "naver", "n")).isFalse();
        assertStatus(() -> tickets.take(opened, "naver", "u1", "s1"), HttpStatus.CONFLICT);

        String next = tickets.issue("google", "u1", 0, "s1");
        assertStatus(() -> tickets.open(issued), HttpStatus.FORBIDDEN);
        assertThat(tickets.open(next).provider()).isEqualTo("google");
        assertStatus(() -> tickets.open(next), HttpStatus.FORBIDDEN);
    }

    @Test
    void anotherLoginCannotUseOrBurnTheTicket() {
        String ticket = tickets.issue("google", "u1", 0, "s1");
        assertThat(tickets.verify(tickets.open(ticket).id(), "google", "g")).isTrue();

        assertStatus(() -> tickets.take(ticket, "google", "u2", "s1"), HttpStatus.FORBIDDEN);
        assertStatus(() -> tickets.take(ticket, "google", "u1", "s2"), HttpStatus.FORBIDDEN);
        assertThat(tickets.take(ticket, "google", "u1", "s1").subject()).isEqualTo("g");
        assertStatus(() -> tickets.take(ticket, "google", "u1", "s1"), HttpStatus.FORBIDDEN);
    }

    @Test
    void unrelatedUsersKeepTheirOwnTicketAndProof() {
        String first = tickets.issue("google", "u1", 1, "s1");
        String second = tickets.issue("google", "u2", 2, "s2");
        String firstMarker = tickets.open(first).id();
        String secondMarker = tickets.open(second).id();
        assertThat(tickets.verify(secondMarker, "google", "g2")).isTrue();
        assertThat(tickets.verify(firstMarker, "google", "g1")).isTrue();
        assertThat(tickets.verify(firstMarker, "google", "g2")).isFalse(); // 한 번 확인한 결과는 바꿀 수 없다.

        assertThat(tickets.take(first, "google", "u1", "s1").subject()).isEqualTo("g1");
        assertThat(tickets.take(second, "google", "u2", "s2").subject()).isEqualTo("g2");
    }

    @Test
    void proofFromAnotherProviderEndsTheTicket() {
        String ticket = tickets.issue("google", "u1", 0, "s1");
        String marker = tickets.open(ticket).id();
        assertThat(tickets.verify(marker, "naver", "n")).isFalse();
        assertThat(tickets.verify(marker, "google", "g")).isFalse();
        assertStatus(() -> tickets.take(ticket, "google", "u1", "s1"), HttpStatus.FORBIDDEN);
    }

    @Test
    void oldTicketsDoNotPileUp() {
        at(START);
        for (int user = 0; user < 50; user++) {
            tickets.issue("google", "u" + user, 0, "s" + user);
        }
        at(START.plus(Duration.ofMinutes(10)));
        tickets.issue("google", "late", 0, "s");
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(tickets, "byId")).hasSize(1);
    }

    private void at(Instant now) {
        ReflectionTestUtils.setField(tickets, "clock", Clock.fixed(now, ZoneOffset.UTC));
    }

    private static void assertStatus(Runnable action, HttpStatus status) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(AccountAccessException.class,
            e -> assertThat(e.getStatus()).isEqualTo(status));
    }
}
