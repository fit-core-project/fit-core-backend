package com.fitcore.api.global.auth.email;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.email.EmailAuthTestSupport.Reply;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 요청부터 FitcoreMail 까지 모두 실제 코드를 지나고 SES 연결만 FakeSes 가 대신한다. 켜거나 끈 FitcoreMail 은 테스트마다 정한다.
 * {@link EmailAuthTestSupport} 는 그보다 앞에서 TransactionalMail 을 바꾸므로 SES 로 이어지는지는 알 수 없다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
abstract class SesMailTestSupport {
    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @Autowired
    private TokenProvider tokens;
    /** 초대 규칙은 EmailAuthFlowTest 가 확인한다. */
    @TestBean(name = "signupInvitation")
    private Object invitation;

    private final ObjectMapper json = new ObjectMapper();
    /** 요청 한도가 다른 테스트와 섞이지 않게 한다. */
    private final String client = UUID.randomUUID().toString();

    public static class AnyInvitation {
        public void claim(String code, String userId) {
        }
    }

    static Object invitation() {
        return new AnyInvitation();
    }

    Reply call(String path, Map<String, ?> body, String token) throws Exception {
        return send(post(EmailAuthTestSupport.API + path).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)), token);
    }

    Reply call(String path, Map<String, ?> body) throws Exception {
        return call(path, body, null);
    }

    /** 로그인 없이 부를 수 있는지는 SecurityConfig 가 정한다. 여기서는 값만 본다. */
    Reply status(String token) throws Exception {
        return send(get(EmailAuthTestSupport.API + "/status"), token);
    }

    private Reply send(MockHttpServletRequestBuilder request, String token) throws Exception {
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        MockHttpServletResponse response =
            mockMvc.perform(request.header("X-Forwarded-For", client)).andReturn().getResponse();
        String body = response.getContentAsString();
        return new Reply(response.getStatus(), json.readTree(body.startsWith("{") ? body : "{}"), response);
    }

    /** 방금 소셜로 로그인한 사람의 액세스 토큰. */
    String socialLogin() {
        UserProfileEntity user = users.saveAndFlush(
            UserProfileEntity.builder().email(EmailAuthTestSupport.newEmail()).name("synthetic").build());
        String socialId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialId, user.getUserId(), EmailAuthTestSupport.newSubject());
        PrincipalDetails principal =
            new PrincipalDetails(users.findById(user.getUserId()).orElseThrow(), Map.of(), socialId);
        return tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null);
    }

    int challenges() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM email_challenges", Integer.class);
    }
}
