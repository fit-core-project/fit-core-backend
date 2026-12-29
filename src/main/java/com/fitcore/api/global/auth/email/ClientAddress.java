package com.fitcore.api.global.auth.email;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Enumeration;
import java.util.regex.Pattern;

/**
 * 로그인하지 않은 요청의 한도를 셀 때 쓰는 주소.
 *
 * <p>같은 서버의 Caddy 가 접속한 주소를 X-Forwarded-For 의 맨 끝에 적는다. 그래서 루프백에서 온 연결일 때만 그 마지막 값
 * 하나를 믿는다. 그 앞의 값과 다른 헤더는 보낸 사람이 마음대로 적을 수 있어 보지 않는다. 마지막 값이 IP 주소가 아니면 앞의
 * 값으로 넘어가지 않고 연결한 주소를 쓴다.
 */
final class ClientAddress {
    private static final String FORWARDED_FOR = "X-Forwarded-For";
    private static final String OCTET = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile(OCTET + "(?:\\." + OCTET + "){3}");
    /** 콜론이 있고 16진수나 콜론으로 시작하면 InetAddress 는 이름으로 찾지 않고 IPv6 주소로만 읽는다. */
    private static final Pattern IPV6 = Pattern.compile("(?=.*:)[0-9A-Fa-f:][0-9A-Fa-f:.]{1,44}");

    private ClientAddress() {
    }

    static String of(HttpServletRequest request) {
        HttpServletRequest received = unwrap(request);
        String peer = received.getRemoteAddr();
        InetAddress connected = parse(peer);
        if (connected == null) {
            return peer == null ? "" : peer;
        }
        InetAddress forwarded = connected.isLoopbackAddress() ? parse(lastForwardedFor(received)) : null;
        // 같은 주소를 다르게 적어도 한도는 하나다.
        return (forwarded == null ? connected : forwarded).getHostAddress();
    }

    /** ForwardedHeaderFilter 를 켜면 감싼 요청의 주소는 Forwarded 헤더에 적힌 값이 된다. 서버가 받은 요청에서 읽는다. */
    private static HttpServletRequest unwrap(HttpServletRequest request) {
        ServletRequest received = request;
        while (received instanceof ServletRequestWrapper wrapper) {
            received = wrapper.getRequest();
        }
        return (HttpServletRequest) received;
    }

    /** 헤더가 여러 줄이면 마지막 줄의 마지막 값. 없으면 null */
    private static String lastForwardedFor(HttpServletRequest request) {
        String last = null;
        for (Enumeration<String> lines = request.getHeaders(FORWARDED_FOR); lines.hasMoreElements();) {
            last = lines.nextElement();
        }
        return last == null ? null : last.substring(last.lastIndexOf(',') + 1).strip();
    }

    /** 포트, 대괄호, 영역이 붙었거나 IP 주소가 아니면 null. DNS 는 조회하지 않는다. */
    private static InetAddress parse(String address) {
        if (address == null || !IPV4.matcher(address).matches() && !IPV6.matcher(address).matches()) {
            return null;
        }
        try {
            return InetAddress.getByName(address);
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
