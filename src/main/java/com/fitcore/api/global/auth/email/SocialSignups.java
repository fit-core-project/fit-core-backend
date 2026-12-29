package com.fitcore.api.global.auth.email;

import lombok.RequiredArgsConstructor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.fitcore.api.global.auth.invitation.SignupInvitationException;
import com.fitcore.api.global.auth.invitation.SignupInvitations;

/**
 * 초대 코드로 시작하는 소셜 가입. 티켓 발급 → 열기 → 소셜 확인 → 가입 순서로 한 번씩만 넘어가고 10분이 지나면 끝난다.
 *
 * <p>초대 코드는 서버 메모리에만 있고 주소, 쿠키, 세션에 나가지 않는다. OwnerLinkTickets 처럼 서버 한 대에서만 동작하며
 * 다시 시작하면 처음부터 해야 한다. 초대가 유효한지는 가입 트랜잭션에서만 확인한다.
 */
@Component
@RequiredArgsConstructor
public class SocialSignups {
    static final Duration VALID_FOR = Duration.ofMinutes(10);
    private static final int CAPACITY = 10_000;
    private static final Pattern FORMAT = Pattern.compile("[0-9a-f]{64}");

    private final SignupInvitations invitations;
    private final SecureRandom random = new SecureRandom();
    /** 티켓의 해시 → 초대. 발급한 순서대로 둔다. */
    private final LinkedHashMap<String, Ticket> byId = new LinkedHashMap<>();
    private Clock clock = Clock.systemUTC();

    private record Ticket(String provider, String invitation, Instant expiresAt, boolean opened) {
        @Override
        public String toString() {
            return "Ticket[redacted]";
        }
    }

    /** @param marker 세션에 두는 값. 티켓으로는 쓸 수 없다. */
    public record Opened(String provider, String marker) {
    }

    public synchronized String issue(String provider, String invitationCode) {
        String invitation = SignupInvitations.normalize(invitationCode);
        invitations.requireAvailable();
        removeExpired();
        if (byId.size() >= CAPACITY) {
            byId.pollFirstEntry();
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = HexFormat.of().formatHex(bytes);
        byId.put(hash(ticket), new Ticket(provider, invitation, clock.instant().plus(VALID_FOR), false));
        return ticket;
    }

    /** 티켓을 가진 브라우저가 소셜 로그인을 시작한다. 모르거나 이미 열었거나 만료된 티켓이면 비어 있다. */
    public synchronized Optional<Opened> open(String rawTicket) {
        if (rawTicket == null || !FORMAT.matcher(rawTicket).matches()) {
            return Optional.empty();
        }
        String id = hash(rawTicket);
        Ticket ticket = byId.get(id);
        if (ticket == null || ticket.opened() || expired(ticket)) {
            return Optional.empty();
        }
        byId.put(id, new Ticket(ticket.provider(), ticket.invitation(), ticket.expiresAt(), true));
        return Optional.of(new Opened(ticket.provider(), id));
    }

    /**
     * 처음 온 소셜 로그인이 쓸 초대 코드. 결과와 상관없이 다시 쓸 수 없다.
     *
     * @param marker 세션에서 꺼낸 표시. 초대 없이 시작한 로그인이면 비어 있다.
     */
    public synchronized String redeem(Optional<String> marker, String provider) {
        return marker.map(byId::remove)
            .filter(ticket -> ticket.opened() && !expired(ticket) && ticket.provider().equals(provider))
            .map(Ticket::invitation).orElseThrow(SignupInvitationException::required);
    }

    /** 사용자 행을 넣은 가입 트랜잭션에서 부른다. */
    public void claim(String invitation, String userId) {
        invitations.claim(invitation, userId);
    }

    @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
    synchronized void removeExpired() {
        byId.values().removeIf(this::expired);
    }

    private boolean expired(Ticket ticket) {
        return !clock.instant().isBefore(ticket.expiresAt());
    }

    private static String hash(String ticket) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(ticket.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
