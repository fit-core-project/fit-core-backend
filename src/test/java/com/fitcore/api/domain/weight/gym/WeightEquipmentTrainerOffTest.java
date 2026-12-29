package com.fitcore.api.domain.weight.gym;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 트레이너 기능이 꺼진 기본 설정. 본인의 장비는 그대로 쓰고 트레이너 조회만 닫힌다. */
@SpringBootTest
@ActiveProfiles("test")
class WeightEquipmentTrainerOffTest {
    @Autowired
    private WeightEquipmentService service;
    @Autowired
    private UserRepository users;

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void ownEquipmentWorksWhileTrainerReadsAreClosed() {
        UserProfileEntity user = users.saveAndFlush(
            UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build());
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(new PrincipalDetails(user), null, List.of()));

        WeightEquipment created = service.create(new WeightEquipmentRequest("강남점", "체스트", "47",
            new BigDecimal("2.5"), List.of(new BigDecimal("5")), true, true));

        assertThat(service.list()).containsExactly(created);
        assertThat(service.current("47", null)).containsEntry("id", created.id());
        assertThatThrownBy(() -> service.sharedBy(user.getUserId())).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ACCESS_DENIED));
    }
}
