package com.fitcore.api.domain.trainer.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * 계정 통합 티켓. 발급 → 열기 → 소셜 확인 → 확정 순서로 한 번씩만 넘어가고, 발급 후 5분이 지나면 어느 단계도 통과하지 못한다.
 *
 * <p>메모리에만 있으며 제공자마다 마지막 티켓 하나만 둔다. 티켓 원문은 보관하지 않고 해시로 찾는다.
 * 모르는 티켓·이미 쓴 티켓은 403, 만료된 티켓은 409.
 */
@Component
class OwnerLinkTickets {
    static final Duration VALID_FOR = Duration.ofMinutes(5);
    private static final Pattern FORMAT = Pattern.compile("[0-9a-f]{64}");

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> byProvider = new HashMap<>();
    private Clock clock = Clock.systemUTC();

    enum Stage { ISSUED, OPENED, VERIFIED }

    /** id 는 티켓의 해시라서 세션에 두어도 티켓으로 쓸 수 없다. */
    record Ticket(
        String id, String provider, String userId, long epoch, String socialAccountId, Instant expiresAt, Stage stage) {

        private Ticket at(Stage next) {
            return new Ticket(id, provider, userId, epoch, socialAccountId, expiresAt, next);
        }
    }

    synchronized String issue(String provider, String userId, long epoch, String socialAccountId) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = HexFormat.of().formatHex(bytes);
        byProvider.put(provider, new Ticket(hash(ticket), provider, userId, epoch, socialAccountId,
            clock.instant().plus(VALID_FOR), Stage.ISSUED));
        return ticket;
    }

    synchronized Ticket open(String rawTicket) {
        Ticket ticket = find(rawTicket);
        if (ticket.stage() != Stage.ISSUED) {
            throw AccountAccessException.denied();
        }
        requireAlive(ticket);
        byProvider.put(ticket.provider(), ticket.at(Stage.OPENED));
        return ticket;
    }

    /** 소셜 제공자가 확인한 결과를 기록한다. 다른 소셜 계정이면 티켓을 버린다. */
    synchronized boolean verify(String id, String provider, boolean sameIdentity) {
        Ticket ticket = byProvider.values().stream().filter(each -> each.id().equals(id)).findFirst().orElse(null);
        if (ticket == null || ticket.stage() != Stage.OPENED || expired(ticket)) {
            return false;
        }
        if (!sameIdentity || !ticket.provider().equals(provider)) {
            byProvider.remove(ticket.provider());
            return false;
        }
        byProvider.put(provider, ticket.at(Stage.VERIFIED));
        return true;
    }

    /** 발급받은 로그인이 부르면 결과와 상관없이 티켓을 소모한다. 다른 사람의 요청은 티켓을 건드리지 못한다. */
    synchronized Ticket take(String rawTicket, String provider, String userId, String socialAccountId) {
        Ticket ticket = find(rawTicket);
        if (!ticket.userId().equals(userId) || !ticket.socialAccountId().equals(socialAccountId)) {
            throw AccountAccessException.denied();
        }
        requireAlive(ticket);
        byProvider.remove(ticket.provider());
        if (ticket.stage() != Stage.VERIFIED || !ticket.provider().equals(provider)) {
            throw AccountAccessException.denied();
        }
        return ticket;
    }

    private Ticket find(String rawTicket) {
        if (rawTicket == null || !FORMAT.matcher(rawTicket).matches()) {
            throw AccountAccessException.denied();
        }
        String id = hash(rawTicket);
        return byProvider.values().stream().filter(each -> each.id().equals(id)).findFirst()
            .orElseThrow(AccountAccessException::denied);
    }

    private void requireAlive(Ticket ticket) {
        if (expired(ticket)) {
            throw AccountAccessException.invalidState();
        }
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
