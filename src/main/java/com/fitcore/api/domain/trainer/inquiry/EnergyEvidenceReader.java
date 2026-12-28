package com.fitcore.api.domain.trainer.inquiry;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * 회원이 이 트레이너에게 직접 공유한 하루 전체 섭취량과 총소모 추정치를 읽는 유일한 통로. <b>구현은 일부러 두지 않았다.</b>
 * 지금 저장된 자료로는 둘 중 어느 것도 증명할 수 없다. 구현이 없거나 둘 이상이면 에너지 질문은 계산 불가로 답한다.
 * 목표 칼로리, 기초대사량, 운동 소모량, 음식 몇 개의 합, 추측으로 채운 값을 여기에 넣으면 안 된다.
 *
 * <p>구현은 서버에 저장된 자료만 읽는다. 호출할 때마다 권한·연결·동의와 공유 철회를 DB 에서 다시 확인하고, 아무것도 쓰거나
 * 외부로 보내지 않는다. TrainerShareService 의 조회와 TrainerShares.active 는 끝난 공유를 정리하며 쓰므로 부르면 안 된다.
 * fit.trainer.sharing-enabled 가 꺼져 있으면 거절해야 한다. 질문 서비스는 이 값과 트레이너별 공유 동의(V16)를 보지 않는다.
 *
 * <p>볼 권한이 없으면 BusinessException, 읽지 못했으면 다른 예외를 던진다. 빈 목록은 "공유한 자료가 없다"는 뜻이므로
 * 거절이나 실패, 일부 결과를 빈 목록으로 돌려주면 안 된다.
 */
public interface EnergyEvidenceReader {

    /** 근거로 쓸 수 있는 공유 종류. 섭취는 회원이 그날 먹은 것을 모두 적었다고 확인한 값, 소모는 기초대사를 포함한 하루 전체다. */
    enum Kind { COMPLETE_DAILY_INTAKE, TOTAL_EXPENDITURE_ESTIMATE }

    /**
     * 공유의 상대와 세대. 연결을 다시 맺거나 민감정보에 다시 동의하면 보통 달라진다. 동의 행이 사라졌다 다시 생기면 세대가
     * 겹칠 수 있으므로, 저장하는 쪽도 ShareConsentListener 처럼 철회와 새 동의 때 남은 근거를 끝내야 한다.
     */
    record Grant(String linkId, String trainerId, String memberId, long trainerEpoch, long memberEpoch,
                 long sensitiveEpoch) {
    }

    /**
     * 하루의 한 가지 값. grant 는 질문할 때 받은 값을 되돌려주는 것이 아니라 회원이 승인할 때 저장해 둔 값이어야 한다.
     * 날짜는 KST 이고, 승인한 때부터 expiresAt 전까지만 볼 수 있다. 그날이 끝나기 전에 승인한 값은 세지 않는다.
     * shareId 는 멈췄다 다시 공유한 것을 구분하는 데만 쓰며, 공유 하나가 여러 값을 담아도 된다.
     */
    record Evidence(String shareId, Grant grant, Kind kind, LocalDate date, int kcal, Instant approvedAt,
                    Instant expiresAt) {
        /** 먹지 않은 날의 섭취 0 은 값이지만, 총소모 0 은 추정치가 없다는 뜻이다. 오류에 값을 넣지 않는다. */
        public Evidence {
            Objects.requireNonNull(shareId);
            Objects.requireNonNull(grant);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(date);
            Objects.requireNonNull(approvedAt);
            Objects.requireNonNull(expiresAt);
            if (kcal < (kind == Kind.TOTAL_EXPENDITURE_ESTIMATE ? 1 : 0)) {
                throw new IllegalArgumentException("invalid energy evidence");
            }
        }
    }

    /** current 의 상대에게 지금 공유 중인, from 과 to 를 모두 포함하는 기간의 근거 전부. */
    List<Evidence> read(Grant current, LocalDate from, LocalDate to);
}
