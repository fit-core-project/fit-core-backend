package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.fitcore.api.domain.trainer.guide.CoachGuide;
import com.fitcore.api.domain.trainer.guide.CoachGuideService;
import com.fitcore.api.domain.trainer.inquiry.CoachDocs.Section;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 사용법 질문(GUIDE)에 켜져 있는 트레이너 안내의 문장만 그대로 옮겨 답한다. 맞는 안내가 없으면 식단처럼 안내에 없는 기본
 * 기능의 검토한 설명(CoachDocs)에서 찾는다. 모델, 네트워크, 회원 데이터를 쓰지 않으며 질문을 저장하거나 로그와 답에 남기지
 * 않는다.
 *
 * <p>로그인, 데모 계정, 트레이너 역할, 샌드박스 경계, 기능 플래그는 부를 때마다 CoachGuideService 가 확인한다.
 */
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachHelpTools {
    private static final int MAX_QUESTION_LENGTH = 300;
    /** CoachGuideService 가 검색하는 길이. 이보다 긴 질문은 400 이라, 계약이 허용하는 길이까지는 줄여 달라고 답한다. */
    private static final int MAX_SEARCH_LENGTH = 200;
    private static final int MAX_SUGGESTIONS = 3;

    private final CoachGuideService guides;

    public CoachToolResult answer(String question) {
        SandboxPrincipal sandbox = SandboxPrincipal.current();
        if (sandbox != null && !sandbox.ownedTrainer()) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        String asked = question == null ? "" : question.strip();
        boolean tooLong = asked.length() > MAX_SEARCH_LENGTH && asked.length() <= MAX_QUESTION_LENGTH;
        List<CoachGuide> found = tooLong ? List.of() : guides.search(asked);
        // 답하기 직전에 권한과 플래그를 다시 확인한다. 찾는 사이 역할이 끝나면 거절되고, 꺼진 기능의 안내는 빠진다.
        List<CoachGuide> visible = guides.guides();
        found = found.stream().filter(visible::contains).toList();

        if (found.isEmpty()) {
            CoachDocSearch.Result docs = tooLong ? new CoachDocSearch.Result(null, List.of())
                : CoachDocSearch.find(asked, docs(visible));
            // 여러 설명이 똑같이 맞으면 고르지 않고 그 제목만 제안한다.
            List<String> others = docs.others().stream().limit(MAX_SUGGESTIONS).map(Section::title).toList();
            Section doc = docs.section();
            if (doc != null) {
                return new CoachToolResult(text(doc.title(), doc.conditions(), doc.steps(), doc.limitations()),
                    doc.sources(), List.of(), others);
            }
            return new CoachToolResult(tooLong
                ? "질문이 길어서 안내를 찾지 못했어요. 궁금한 기능 하나만 200자 안으로 적어 주세요."
                : "등록된 사용 안내에서 근거를 찾지 못했어요. 추측해서 답하지 않아요. 기능 이름과 하려는 일을 함께 적어 주세요.",
                List.of(), List.of(), others.isEmpty() ? titles(visible) : others);
        }
        CoachGuide guide = found.getFirst();
        return new CoachToolResult(text(guide.title(), guide.conditions(), guide.steps(), guide.limitations()),
            sources(guide), List.of(), titles(found.subList(1, found.size())));
    }

    /** 설명이 기대는 안내가 꺼져 있으면 그 설명도 없는 것으로 다룬다. */
    private static List<Section> docs(List<CoachGuide> visible) {
        Set<String> ids = visible.stream().map(CoachGuide::id).collect(Collectors.toSet());
        return CoachDocs.ALL.stream().filter(section -> ids.containsAll(section.needs())).toList();
    }

    private static String text(String title, String conditions, List<String> steps, String limitations) {
        List<String> lines = new ArrayList<>();
        lines.add("'" + title + "' 안내예요.");
        lines.add("이용 조건: " + conditions);
        for (String step : steps) lines.add(lines.size() - 1 + ". " + step);
        lines.add("알아 두세요: " + limitations);
        return String.join("\n", lines);
    }

    /** 답의 근거가 된 안내와, 그 기능을 쓰는 화면. */
    private static List<Source> sources(CoachGuide guide) {
        return List.of(new Source(guide.title(), guide.source()), new Source("화면 열기", guide.path()));
    }

    /** 제목으로 다시 물으면 그 안내가 나온다. */
    private static List<String> titles(List<CoachGuide> guides) {
        return guides.stream().limit(MAX_SUGGESTIONS).map(CoachGuide::title).toList();
    }
}
