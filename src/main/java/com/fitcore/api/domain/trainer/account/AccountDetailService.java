package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fitcore.api.domain.trainer.account.AccountDetailResponse.LinkDetail;
import com.fitcore.api.domain.trainer.account.AccountDetailResponse.LinkStatus;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminAccountSummary;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.trainer.share.TrainerShares;

/**
 * 계정 한 건과 지금 유효한 연결. 유효한지는 TrainerLinks 와 TrainerShares 가 판단하고 여기서 다시 정하지 않는다.
 *
 * <p>@Transactional 을 붙이지 않는다. 바깥 트랜잭션이 있으면 공유 하나를 확인하다 난 오류를 TrainerShares 가
 * false 로 바꿔도 트랜잭션은 이미 롤백 대상이 되어 조회 전체가 500 이 된다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class AccountDetailService {
    private final TrainerAccess trainerAccess;
    private final AccountAccessStore accounts;
    private final TrainerLinks trainerLinks;
    private final TrainerLinkRepository linkRepository;
    private final TrainerShares trainerShares;
    private final JdbcTemplate jdbc;

    public AccountDetailResponse detail(String actorId, String accountId) {
        trainerAccess.requireAdmin(actorId);
        AdminAccountSummary account = accounts.findSummaries(
            List.of(accountId), trainerAccess.masterUserId().orElse(null)).get(accountId);
        if (account == null) {
            throw AccountAccessException.accountNotFound();
        }
        List<LinkDetail> links = activeLinks(accountId);
        return new AccountDetailResponse(account.accountId(), account.nickname(), account.maskedEmail(),
            account.status(), account.role(), account.trainerStatus(), account.createdAt(), account.owner(),
            links.size(), links);
    }

    /** 최신순. 조회하는 사이 끊긴 연결이나 탈퇴한 상대는 뺀다. */
    private List<LinkDetail> activeLinks(String accountId) {
        Set<String> activeIds = Set.copyOf(trainerLinks.activeLinkIds(accountId));
        List<TrainerLinkEntity> links = linkRepository.findOpenByUserId(accountId).stream()
            .filter(link -> activeIds.contains(link.getId()))
            .toList();
        Map<String, AdminAccountSummary> counterparts = accounts.findSummaries(
            links.stream().map(link -> counterpartId(link, accountId)).toList(), null);
        return links.stream()
            .filter(link -> counterparts.containsKey(counterpartId(link, accountId)))
            .map(link -> toDetail(link, accountId, counterparts.get(counterpartId(link, accountId))))
            .toList();
    }

    private LinkDetail toDetail(TrainerLinkEntity link, String accountId, AdminAccountSummary counterpart) {
        return new LinkDetail(link.getId(), link.getTrainerId().equals(accountId),
            counterpart.accountId(), publicNickname(counterpart.nickname()), LinkStatus.ACTIVE,
            activeShareCount(link.getId()), link.getCreatedAt().toInstant(ZoneOffset.UTC), null);
    }

    /** 닉네임은 빈칸이나 보이지 않는 글자로도 저장된다. V15 의 상대 별칭과 같은 기준으로 정리하고, 남는 글자가 없으면 null 이다. */
    private static String publicNickname(String value) {
        String text = value == null ? "" : value.replaceAll("[\\p{C}\\s]+", " ").strip();
        return text.isEmpty() ? null : text;
    }

    /** 공유 번호만 읽어 하나씩 V16 에 묻는다. 만료·원본 변경·동의 철회는 행에 바로 남지 않아 행만 세면 실제보다 많다. */
    private int activeShareCount(String linkId) {
        return (int) jdbc.queryForList(
                "SELECT share_id FROM trainer_shares WHERE link_id = ? AND ended_at IS NULL", String.class, linkId)
            .stream().filter(shareId -> trainerShares.active(linkId, shareId)).count();
    }

    private static String counterpartId(TrainerLinkEntity link, String accountId) {
        return link.getTrainerId().equals(accountId) ? link.getMemberId() : link.getTrainerId();
    }
}
