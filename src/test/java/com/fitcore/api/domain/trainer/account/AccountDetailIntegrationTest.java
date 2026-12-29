package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.global.auth.jwt.JwtFilter;

/** V14 역할, V15 연결, V16 공유, V17 동의를 가짜로 바꾸지 않고 확인한다. */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
class AccountDetailIntegrationTest extends AccountDetailTestSupport {

    @Autowired
    private AccountDetailService accountDetailService;
    @Autowired
    private TrainerShareService shareService;
    @Autowired
    private PrivacyConsentService consentService;

    // ---------------------------------------------------------------- 권한

    @Test
    void onlyTheConfiguredMasterLoginCanReadAnAccount() throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        String linkId = link(trainer, member);
        Login legacyAdmin = newMember();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", legacyAdmin.userId());
        Login legacyManager = newMember();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_MANAGER' WHERE user_id = ?", legacyManager.userId());
        // account_role 만 ADMIN 이고 설정된 소유자 소셜 계정은 아닌 사용자
        Login forgedAdmin = newMember();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", forgedAdmin.userId());

        mockMvc.perform(get(path(member.userId()))).andExpect(status().isUnauthorized());
        for (Login other : List.of(member, trainer, legacyAdmin, legacyManager, forgedAdmin)) {
            // 본인, 연결된 상대, 없는 계정을 구분할 수 없어야 한다.
            for (String target : List.of(other.userId(), member.userId(), trainer.userId(), uuid())) {
                String body = read(path(target), token(other)).andExpect(status().isForbidden())
                    .andReturn().getResponse().getContentAsString();
                assertThat(body).doesNotContain(linkId, member.userId(), trainer.userId());
            }
        }
        read(path(member.userId()), masterToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.links[0].linkId").value(linkId));
    }

    @Test
    void theMasterAccountNeedsALoginThatIsStillLinkedToIt() throws Exception {
        Login member = newMember();
        String linked = attachIdentity(master.userId(), "naver", uuid());

        read(path(member.userId()), token(master, linked)).andExpect(status().isOk());
        jdbc.update("DELETE FROM social_accounts WHERE id = ?", linked);
        read(path(member.userId()), token(master, linked)).andExpect(status().isUnauthorized());
        read(path(member.userId()), token(master, member.socialAccountId())).andExpect(status().isUnauthorized());
        read(path(member.userId()), token(master, null)).andExpect(status().isForbidden());
    }

    @Test
    void demoAndBorrowedAdminIdsAreDenied() throws Exception {
        Login member = newMember();
        Authentication demo = new UsernamePasswordAuthenticationToken(JwtFilter.DEMO_USER_ID, null,
            List.of(new SimpleGrantedAuthority("ROLE_ADMIN"), new SimpleGrantedAuthority("ROLE_USER")));
        mockMvc.perform(get(path(member.userId())).with(authentication(demo))).andExpect(status().isForbidden());

        // 경로 규칙을 지나쳐 서비스를 바로 불러도, 소유자의 사용자 id 를 넘겨도 막힌다.
        assertServiceDenies(demo, JwtFilter.DEMO_USER_ID, member);
        assertServiceDenies(demo, master.userId(), member);
        assertServiceDenies(signedIn(member, member.socialAccountId()), master.userId(), member);
        assertServiceDenies(null, master.userId(), member);
    }

    // ---------------------------------------------------------------- 응답

    @Test
    void bothSidesShowTheLinkWithOnlyTheContractFields() throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        String linkId = link(trainer, member);
        jdbc.update("UPDATE user_profiles SET notes = 'SECRET-note', body_weight_kg = 71.25 WHERE user_id = ?",
            member.userId());
        allowSharing(member);
        String itemId = diet(member);
        String shareId = share(member, linkId, itemId);

        JsonNode ofMember = detail(member);
        assertThat(names(ofMember)).containsExactlyInAnyOrder("accountId", "nickname", "maskedEmail", "status", "role",
            "trainerStatus", "createdAt", "owner", "activeLinkCount", "links");
        assertThat(ofMember.get("accountId").asText()).isEqualTo(member.userId());
        assertThat(ofMember.get("nickname").asText()).isEqualTo(nickname(member));
        assertThat(ofMember.get("maskedEmail").asText()).contains("***");
        assertThat(ofMember.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(ofMember.get("role").asText()).isEqualTo("MEMBER");
        assertThat(ofMember.get("trainerStatus").isNull()).isTrue();
        assertThat(ofMember.get("activeLinkCount").asInt()).isEqualTo(1);
        assertThat(ofMember.get("links")).hasSize(1);
        assertLink(ofMember.get("links").get(0), linkId, false, trainer);

        JsonNode ofTrainer = detail(trainer);
        assertThat(ofTrainer.get("role").asText()).isEqualTo("TRAINER");
        assertThat(ofTrainer.get("trainerStatus").asText()).isEqualTo("APPROVED");
        assertThat(ofTrainer.get("activeLinkCount").asInt()).isEqualTo(1);
        assertLink(ofTrainer.get("links").get(0), linkId, true, member);

        // 실명, 원본 이메일, 메모, 체중, 공유한 기록의 id·종류·내용은 어느 쪽에도 없다.
        assertThat(ofMember.toString() + ofTrainer).doesNotContain(
            "SECRET", "71.25", email(member), email(trainer), itemId, shareId, "DIET", "SENSITIVE");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\u200B"})
    void aCounterpartWithoutAVisibleNicknameIsNull(String nickname) throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        link(trainer, member);
        jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", nickname, member.userId());

        assertThat(detail(trainer).get("links").get(0).get("counterpartNickname").isNull()).isTrue();
    }

    @Test
    void responsesAreNeverCachedAndMissingAccountsAreNotFound() throws Exception {
        Login member = newMember();
        read(path(member.userId()), masterToken).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.activeLinkCount").value(0))
            .andExpect(jsonPath("$.links").isEmpty());

        // 대소문자만 다른 id 도 다른 계정으로 본다. FE 는 응답의 accountId 가 요청과 같아야 받아들인다.
        for (String missing : List.of(uuid(), "not-an-id", member.userId().toUpperCase())) {
            read(path(missing), masterToken).andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.code").value("ACCOUNT_NOT_FOUND"));
        }
    }

    // ---------------------------------------------------------------- 유효한 것만

    @Test
    void endedLinksAndWithdrawnCounterpartsAreLeftOut() throws Exception {
        Login trainer = newTrainer();
        Login staying = newMember();
        Login leaving = newMember();
        Login withdrawn = newMember();
        String kept = link(trainer, staying);
        String cut = link(trainer, leaving);
        link(trainer, withdrawn);
        assertThat(detail(trainer).get("activeLinkCount").asInt()).isEqualTo(3);

        mockMvc.perform(delete("/api/trainer/links/{id}", cut)
                .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token(leaving)))
            .andExpect(status().isNoContent());
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?", withdrawn.userId());

        JsonNode after = detail(trainer);
        assertThat(after.get("activeLinkCount").asInt()).isEqualTo(1);
        assertThat(after.get("links")).hasSize(1);
        assertThat(after.get("links").get(0).get("linkId").asText()).isEqualTo(kept);
        assertNoLinks(leaving);
        read(path(withdrawn.userId()), masterToken).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void suspendingEitherSideHidesTheLinkAndRestoringDoesNotBringItBack(boolean suspendTrainer) throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        link(trainer, member);
        Login suspended = suspendTrainer ? trainer : member;
        Login other = suspendTrainer ? member : trainer;
        assertThat(detail(other).get("activeLinkCount").asInt()).isEqualTo(1);

        write(path(suspended.userId()) + "/suspend", REASON, masterToken).andExpect(status().isOk());
        assertThat(detail(suspended).get("status").asText()).isEqualTo("BANNED");
        assertNoLinks(suspended);
        assertNoLinks(other);

        write(path(suspended.userId()) + "/restore", "{\"reasonCode\":\"OTHER\",\"restoreTrainer\":true}", masterToken)
            .andExpect(status().isOk());
        assertThat(detail(suspended).get("status").asText()).isEqualTo("ACTIVE");
        assertNoLinks(suspended);
        assertNoLinks(other);
    }

    /** 기록은 지우지 않고 끝난 것으로만 표시한다. 역할을 되돌려도 예전 연결과 공유는 다시 열리지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changingEitherRoleEndsTheLinkAndItsSharesForGood(boolean changeTrainer) throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        String linkId = link(trainer, member);
        allowSharing(member);
        String shareId = share(member, linkId, diet(member));
        Login changed = changeTrainer ? trainer : member;
        Login other = changeTrainer ? member : trainer;
        assertThat(shareCount(other)).isEqualTo(1);

        changeRole(changed, changeTrainer ? "MEMBER" : "TRAINER");
        assertNoLinks(changed);
        assertNoLinks(other);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links WHERE link_id = ? AND revoked_at IS NOT NULL",
            Integer.class, linkId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_shares WHERE share_id = ? AND ended_at IS NOT NULL",
            Integer.class, shareId)).isEqualTo(1);

        changeRole(changed, changeTrainer ? "TRAINER" : "MEMBER");
        assertNoLinks(changed);
        assertNoLinks(other);
    }

    @Test
    void onlySharesTheTrainerCanOpenNowAreCounted() throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        String linkId = link(trainer, member);
        allowSharing(member);
        share(member, linkId, diet(member));
        String editedItem = diet(member);
        share(member, linkId, editedItem);
        String expired = share(member, linkId, diet(member));
        String revoked = share(member, linkId, diet(member));
        assertThat(shareCount(member)).isEqualTo(4);

        jdbc.update("UPDATE diet_logs SET kcal = 999 WHERE id = ?", editedItem);
        jdbc.update("UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?",
            LocalDateTime.of(2026, 1, 1, 0, 0), expired);
        shareService.revoke(member.userId(), revoked);

        // 행만 세면 끝난 공유가 섞인다.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_shares WHERE link_id = ? AND ended_at IS NULL",
            Integer.class, linkId)).isGreaterThan(1);
        assertThat(shareCount(member)).isEqualTo(1);
        assertThat(shareCount(trainer)).isEqualTo(1);

        // 민감정보 동의를 철회하면 연결은 남고 공유만 0 이 된다.
        consentService.withdraw(member.userId(), ConsentPurpose.SENSITIVE);
        assertThat(shareCount(member)).isZero();
        assertThat(detail(member).get("activeLinkCount").asInt()).isEqualTo(1);
    }

    @Test
    void sharesAreCountedPerLink() throws Exception {
        Login trainer = newTrainer();
        Login sharing = newMember();
        Login silent = newMember();
        String shared = link(trainer, sharing);
        String empty = link(trainer, silent);
        allowSharing(sharing);
        share(sharing, shared, diet(sharing));

        JsonNode links = detail(trainer).get("links");
        assertThat(links).hasSize(2);
        for (JsonNode link : links) {
            assertThat(link.get("linkId").asText()).isIn(shared, empty);
            assertThat(link.get("activeShareCount").asInt())
                .isEqualTo(link.get("linkId").asText().equals(shared) ? 1 : 0);
        }
    }

    // ---------------------------------------------------------------- helpers

    private void assertServiceDenies(Authentication current, String actorId, Login target) {
        SecurityContextHolder.getContext().setAuthentication(current);
        try {
            assertThatThrownBy(() -> accountDetailService.detail(actorId, target.userId()))
                .isInstanceOfSatisfying(AccountAccessException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void assertLink(JsonNode link, String linkId, boolean accountIsTrainer, Login counterpart) {
        assertThat(names(link)).containsExactlyInAnyOrder("linkId", "accountIsTrainer", "counterpartAccountId",
            "counterpartNickname", "status", "activeShareCount", "linkedAt", "endedAt");
        assertThat(link.get("linkId").asText()).isEqualTo(linkId);
        assertThat(link.get("accountIsTrainer").isBoolean()).isTrue();
        assertThat(link.get("accountIsTrainer").asBoolean()).isEqualTo(accountIsTrainer);
        assertThat(link.get("counterpartAccountId").asText()).isEqualTo(counterpart.userId());
        assertThat(link.get("counterpartNickname").asText()).isEqualTo(nickname(counterpart));
        assertThat(link.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(link.get("activeShareCount").asInt()).isEqualTo(1);
        assertThat(Instant.parse(link.get("linkedAt").asText())).isEqualTo(LINKED_AT.toInstant(ZoneOffset.UTC));
        assertThat(link.get("endedAt").isNull()).isTrue();
    }

    private void assertNoLinks(Login account) throws Exception {
        JsonNode detail = detail(account);
        assertThat(detail.get("activeLinkCount").asInt()).isZero();
        assertThat(detail.get("links")).isEmpty();
    }

    private int shareCount(Login account) throws Exception {
        return detail(account).get("links").get(0).get("activeShareCount").asInt();
    }

    private void allowSharing(Login member) {
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            consentService.grant(member.userId(), purpose, purpose.version());
        }
    }

    private String diet(Login member) {
        String id = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', 'SECRET-food', 300, 'manual')", id, member.userId(), LocalDate.of(2026, 12, 1));
        return id;
    }

    /** 회원이 미리보기를 확인하고 승인하는 실제 순서. */
    private String share(Login member, String linkId, String itemId) {
        String userId = member.userId();
        String notice = shareService.consent(userId, linkId).noticeVersion();
        shareService.grant(userId, linkId, new ConsentRequest(notice, true));
        String hash = shareService.preview(userId, new PreviewRequest(linkId, ShareItemType.DIET, itemId)).previewHash();
        return shareService.create(userId,
            new CreateRequest(linkId, ShareItemType.DIET, itemId, hash, notice, true)).shareId();
    }

    private String nickname(Login login) {
        return userRepository.findById(login.userId()).orElseThrow().getNickname();
    }

    private String email(Login login) {
        return userRepository.findById(login.userId()).orElseThrow().getEmail();
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
