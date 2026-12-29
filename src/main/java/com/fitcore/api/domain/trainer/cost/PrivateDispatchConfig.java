package com.fitcore.api.domain.trainer.cost;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 비공개 확인 창구 설정.
 *
 * @param bind 이 주소와 포트에서만 듣는다
 * @param peer 이 주소에서 온 연결만 받는다
 */
record PrivateDispatchConfig(InetSocketAddress bind, InetAddress peer, PrivateDispatchMac mac) {
    static final String BIND = "FITCORE_AI_CLAIM_BIND";
    static final String PEER = "FITCORE_AI_CLAIM_PEER";
    static final String TOKEN = "FITCORE_AI_INTERNAL_TOKEN";
    static final int PORT = 18_081;

    private static final String OCTET = "(0|[1-9][0-9]?|1[0-9]{2}|2[0-4][0-9]|25[0-5])";
    /** Tailscale 대역 100.64.0.0/10 */
    private static final Pattern TAILSCALE =
        Pattern.compile("100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\\." + OCTET + "\\." + OCTET);
    /** 같은 컴퓨터에 따로 만든 AI 전용 네트워크 네임스페이스. 앞이 호스트 쪽, 뒤가 AI 쪽이다. */
    private static final String ISOLATED_BIND = "10.203.77.1";
    private static final String ISOLATED_PEER = "10.203.77.2";

    /**
     * 비용 보호가 꺼져 있거나 두 주소가 모두 비어 있으면 빈 값. 두 주소는 모두 Tailscale 이거나, 정확히 ISOLATED_BIND 와
     * ISOLATED_PEER 여야 한다. 섞거나 뒤바꾸면 받지 않는다.
     *
     * @throws IllegalArgumentException 켜려고 했지만 값이 빠졌거나 잘못됐을 때. 메시지에 값을 담지 않는다.
     */
    static Optional<PrivateDispatchConfig> read(UnaryOperator<String> properties) {
        if (!"true".equals(properties.apply(AiBudgetConfig.PREFIX + "enabled"))) {
            return Optional.empty();
        }
        String bind = properties.apply(BIND);
        String peer = properties.apply(PEER);
        if (isBlank(bind) && isBlank(peer)) {
            return Optional.empty();
        }
        boolean isolated = ISOLATED_BIND.equals(bind) && ISOLATED_PEER.equals(peer);
        InetAddress bindAddress = isolated ? address(10, 203, 77, 1) : tailscale(bind);
        InetAddress peerAddress = isolated ? address(10, 203, 77, 2) : tailscale(peer);
        if (bindAddress.equals(peerAddress)) {
            throw new IllegalArgumentException("private dispatch address");
        }
        return Optional.of(new PrivateDispatchConfig(new InetSocketAddress(bindAddress, PORT), peerAddress,
            new PrivateDispatchMac(properties.apply(TOKEN))));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static InetAddress tailscale(String text) {
        Matcher octets = TAILSCALE.matcher(text == null ? "" : text);
        if (!octets.matches()) {
            throw new IllegalArgumentException("private dispatch address");
        }
        return address(100, Integer.parseInt(octets.group(1)), Integer.parseInt(octets.group(2)),
            Integer.parseInt(octets.group(3)));
    }

    /** 숫자 주소만 받으므로 이름을 조회하지 않는다. */
    private static InetAddress address(int first, int second, int third, int fourth) {
        try {
            return InetAddress.getByAddress(new byte[] {(byte) first, (byte) second, (byte) third, (byte) fourth});
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("private dispatch address");
        }
    }
}
