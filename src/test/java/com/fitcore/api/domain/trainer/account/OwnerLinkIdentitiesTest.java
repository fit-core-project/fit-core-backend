package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

class OwnerLinkIdentitiesTest {

    @Test
    void acceptsOneKakaoWithOneOrTwoCandidates() {
        OwnerLinkIdentities both = new OwnerLinkIdentities("google:g:u2,kakao:k:u1,naver:n:u3");
        assertThat(both.owner()).contains(new OwnerLinkIdentities.Identity("kakao", "k", "u1"));
        assertThat(both.candidate("google")).contains(new OwnerLinkIdentities.Identity("google", "g", "u2"));
        assertThat(both.candidate("naver")).isPresent();
        assertThat(both.candidate("kakao")).isEmpty();
        assertThat(new OwnerLinkIdentities("kakao:k:u1,naver:n:u3").candidate("google")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "kakao:k:u1", "google:g:u2,naver:n:u3", "kakao:k:u1,google:g:u2,",
        "kakao:k:u1, google:g:u2", "kakao:k:u1,google:g", "kakao:k:u1,google:g:u2:x", "kakao:k:u1,google::u2",
        "kakao:k:u1,google:null:u2", "kakao:k:u1,GOOGLE:g:u2", "kakao:k:u1,apple:g:u2", "kakao:k:u1,google:g:u1",
        "kakao:k:u1,kakao:x:u4,google:g:u2", "kakao:k:u1,google:g:u2,google:h:u3", "kakao:k:u1,google:g:u2,naver:n:u2",
        "kakao:k:u1,google:g:u2,naver:n:u3,naver:m:u4"})
    void anyMistakeTurnsTheWholeFeatureOff(String identities) {
        OwnerLinkIdentities parsed = new OwnerLinkIdentities(identities);
        assertThat(parsed.owner()).isEmpty();
        assertThat(parsed.candidate("google")).isEmpty();
        assertThat(parsed.candidate("naver")).isEmpty();
    }

    @Test
    void ticketExpiresAtEveryStageAndANewOneReplacesIt() {
        OwnerLinkTickets tickets = new OwnerLinkTickets();
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        at(tickets, start);
        String issued = tickets.issue("google", "u1", 0, "s1");
        String opened = tickets.issue("naver", "u1", 0, "s1");
        assertThat(issued).matches("[0-9a-f]{64}").isNotEqualTo(opened);
        String marker = tickets.open(opened).id();
        assertThat(marker).isNotEqualTo(opened);

        at(tickets, start.plus(Duration.ofMinutes(5)));
        assertStatus(() -> tickets.open(issued), HttpStatus.CONFLICT);
        assertThat(tickets.verify(marker, "naver", true)).isFalse();
        assertStatus(() -> tickets.take(opened, "naver", "u1", "s1"), HttpStatus.CONFLICT);

        String next = tickets.issue("google", "u1", 0, "s1");
        assertStatus(() -> tickets.open(issued), HttpStatus.FORBIDDEN);
        assertThat(tickets.open(next).provider()).isEqualTo("google");
        assertStatus(() -> tickets.open(next), HttpStatus.FORBIDDEN);
    }

    @Test
    void anotherLoginCannotUseOrBurnTheTicket() {
        OwnerLinkTickets tickets = new OwnerLinkTickets();
        String ticket = tickets.issue("google", "u1", 0, "s1");
        assertThat(tickets.verify(tickets.open(ticket).id(), "google", true)).isTrue();

        assertStatus(() -> tickets.take(ticket, "google", "u2", "s1"), HttpStatus.FORBIDDEN);
        assertStatus(() -> tickets.take(ticket, "google", "u1", "s2"), HttpStatus.FORBIDDEN);
        assertThat(tickets.take(ticket, "google", "u1", "s1").epoch()).isZero();
        assertStatus(() -> tickets.take(ticket, "google", "u1", "s1"), HttpStatus.FORBIDDEN);
    }

    private static void at(OwnerLinkTickets tickets, Instant now) {
        ReflectionTestUtils.setField(tickets, "clock", Clock.fixed(now, ZoneOffset.UTC));
    }

    private static void assertStatus(Runnable action, HttpStatus status) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(AccountAccessException.class,
            e -> assertThat(e.getStatus()).isEqualTo(status));
    }
}
