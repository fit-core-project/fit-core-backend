package com.fitcore.api.global.config;

import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2LoginAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxEntry;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxService;
import com.fitcore.api.global.auth.SandboxFilter;
import com.fitcore.api.global.auth.SandboxTokenFilter;
import com.fitcore.api.global.auth.email.SocialSignupSession;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.OAuth2FailureHandler;
import com.fitcore.api.global.auth.jwt.OAuth2SuccessHandler;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;
import com.fitcore.api.infrastructure.oauth.service.CustomOAuth2UserService;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {
    private final CustomOAuth2UserService customOAuth2UserService;
    private final OAuth2SuccessHandler oAuth2SuccessHandler;
    private final TokenProvider tokenProvider;
    private final TrainerAccess trainerAccess;
    private final OwnerSandboxService ownerSandboxService;
    private final OwnerSandboxEntry ownerSandboxEntry;
    private final ObjectProvider<ClientRegistrationRepository> clientRegistrationRepositoryProvider;

    @Value("${CORS_ALLOWED_ORIGINS:http://localhost:3000,http://localhost:3001}")
    private String corsAllowedOriginsRaw;

    @Value("${app.frontend-url:http://localhost:3000}")
    private String frontendUrl;

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            // OAuth state still uses the session. APIs must authenticate on every request.
            .securityContext(context -> context.securityContextRepository(new NullSecurityContextRepository()))
            .exceptionHandling(errors -> errors.defaultAuthenticationEntryPointFor(
                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), PathPatternRequestMatcher.pathPattern("/api/**")))
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(AbstractHttpConfigurer::disable) // REST API이므로 CSRF 끔
            .formLogin(AbstractHttpConfigurer::disable) // 기본 로그인 폼 끔
            .httpBasic(AbstractHttpConfigurer::disable) // Bearer 방식을 쓸 거라 기본 인증 끔

            // OAuth2 state 파라미터 저장을 위해 IF_REQUIRED 사용 (OAuth2 flow에서만 세션 생성)
            .sessionManagement(session -> session
                .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))

            // 경로별 권한 설정
            .authorizeHttpRequests(routes -> routes
                // 기존 role 이나 토큰에 적힌 권한은 보지 않는다. 요청마다 DB 로 소유자인지 확인한다.
                .requestMatchers("/api/admin/**", "/api/dev/**")
                .access((authentication, context) ->
                    new AuthorizationDecision(trainerAccess.activeAdmin(authentication.get())))
                // 위임받은 관리자도 들어올 수 없다.
                .requestMatchers("/api/v1/admin/**")
                .access((authentication, context) ->
                    new AuthorizationDecision(trainerAccess.activeOwner(authentication.get())))
                // 최상위 폼 제출이라 토큰을 실을 수 없다. 한 번 쓰는 티켓을 컨트롤러가 확인한다.
                .requestMatchers(HttpMethod.POST, "/api/v1/auth/owner-link/open", "/api/v1/invitations/preview").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/auth/email/status").permitAll()
                // 액세스 토큰이 만료된 뒤에 부른다. 쿠키의 갱신 값과 Origin 을 컨트롤러가 확인한다.
                .requestMatchers(HttpMethod.POST,
                    "/api/v1/auth/session/refresh", "/api/v1/auth/session/logout").permitAll()
                // 가입·로그인·재설정은 로그인하기 전에 부른다. 메일 코드, 비밀번호, 티켓을 서비스가 확인한다. 연결은 로그인이 필요하다.
                .requestMatchers(HttpMethod.POST,
                    "/api/v1/auth/email/signup/start", "/api/v1/auth/email/signup/complete",
                    "/api/v1/auth/email/login",
                    "/api/v1/auth/email/password/forgot", "/api/v1/auth/email/password/reset",
                    "/api/v1/auth/email/social-signup/{provider}/start",
                    "/api/v1/auth/email/social-signup/open").permitAll()
                .requestMatchers("/",
                    "/api/health",
                    "/api/ai/health",
                    "/actuator/health",
                    "/auth/**",
                    "/oauth2/**",
                    "/login/**",
                    "/swagger-ui/**",
                    "/v3/api-docs/**",
                    "/swagger-ui.html").permitAll()
                .anyRequest().authenticated()
            );

        // OAuth2 provider env가 하나라도 설정된 경우에만 oauth2Login 활성화
        if (clientRegistrationRepositoryProvider.getIfAvailable() != null) {
            http.oauth2Login(oauth2 -> oauth2
                .userInfoEndpoint(userInfo -> userInfo.userService(customOAuth2UserService))
                .successHandler(oAuth2SuccessHandler)
                // failureHandler() 로 바꾸면 기본 로그인 페이지의 오류 화면이 사라지므로 필터에만 넣는다.
                .withObjectPostProcessor(new ObjectPostProcessor<OAuth2LoginAuthenticationFilter>() {
                    @Override
                    public <O extends OAuth2LoginAuthenticationFilter> O postProcess(O filter) {
                        filter.setAuthenticationFailureHandler(new OAuth2FailureHandler(frontendUrl));
                        return filter;
                    }
                })
            );
            http.addFilterBefore(
                new OwnerLinkSession.AuthorizationFilter(), OAuth2AuthorizationRequestRedirectFilter.class);
            http.addFilterBefore(
                new SocialSignupSession.AuthorizationFilter(), OAuth2AuthorizationRequestRedirectFilter.class);
        }

        http
            // JWT 필터 추가
            .addFilterBefore(new JwtFilter(tokenProvider), UsernamePasswordAuthenticationFilter.class)
            // 실제 로그인을 확인한 뒤에만 합성 계정으로 바꾼다. 경로별 권한은 바뀐 계정으로 확인한다.
            .addFilterAfter(new SandboxTokenFilter(ownerSandboxEntry), JwtFilter.class)
            .addFilterAfter(new SandboxFilter(ownerSandboxService), SandboxTokenFilter.class);

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        List<String> origins = Arrays.stream(corsAllowedOriginsRaw.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .collect(Collectors.toList());

        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(origins);
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList(
            "Authorization", "Content-Type", "Set-Cookie", "Idempotency-Key", SandboxFilter.HEADER));
        configuration.setAllowCredentials(true);
        configuration.setExposedHeaders(List.of("Retry-After", SandboxFilter.HEADER));
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
