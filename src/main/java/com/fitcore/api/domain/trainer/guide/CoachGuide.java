package com.fitcore.api.domain.trainer.guide;

import java.util.List;

/**
 * 사용 안내 한 편. 한 편은 한 가지 일만 설명하므로 source 의 앵커가 곧 근거 문단이다.
 *
 * @param path 기능을 실제로 쓰는 화면 경로
 * @param source 코치 도우미 화면에서 이 안내가 보이는 위치
 */
public record CoachGuide(
    String id, String title, Role role, String version, String path,
    String conditions, List<String> steps, String limitations, String source
) {
    public enum Role { TRAINER, MEMBER }
}
