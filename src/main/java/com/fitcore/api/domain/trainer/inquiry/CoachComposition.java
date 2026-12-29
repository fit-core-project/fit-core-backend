package com.fitcore.api.domain.trainer.inquiry;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 이미 권한을 확인해 만든 답 여러 개를 소제목으로 엮는다. 모델에는 주제, 기간, 공개 안내의 이름만 보내고 답, 수치, 질문은 보내지
 * 않는다. 모델이 정하는 것은 정해진 문구 가운데 고른 소제목과 맺음말뿐이며, 내용은 언제나 서버가 만든 답 그대로다.
 *
 * <p>같은 요청의 첫 v3 선택 뒤에 한 번만 부를 수 있고(PaidAiInterceptor), 다시 보내지 않는다. 조금이라도 확실하지 않으면
 * fallback 을 그대로 돌려준다. 답에 담긴 기록의 권한은 부르는 쪽이 앞뒤로 다시 확인해야 한다.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
public class CoachComposition {
    private static final int VERSION = 4;
    private static final int MAX_BODY = 1024;
    private static final int MAX_ITEMS = 3;
    private static final Set<String> STYLES = Set.of("COMPARE", "SUMMARY", "STEPS");
    private static final String GUIDE_ANCHOR = "/trainer/help#guide-";
    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Grammar GRAMMAR = Grammar.load();

    private final RestClient aiRestClient;
    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final boolean semanticEnabled;

    private record Slot(String topic, String period) {
    }

    private record Request(int version, String style, List<Slot> slots, List<String> guides) {
    }

    private record Composed(List<String> headings, String closing) {
    }

    CoachComposition(RestClient aiRestClient, SecurityUtils securityUtils, TrainerAccess access,
                     @Value("${fit.trainer.help.semantic-enabled:false}") boolean semanticEnabled) {
        this.aiRestClient = aiRestClient;
        this.securityUtils = securityUtils;
        this.access = access;
        this.semanticEnabled = semanticEnabled;
    }

    /**
     * 트랜잭션 밖에서 부른다. 예외를 던지지 않는다.
     *
     * @param template 첫 단계가 고른 형식. SUMMARY, COMPARE, STEPS 가 아니면 엮지 않는다.
     * @param parts    첫 단계가 고른 순서 그대로의 답. 조회 둘이나 셋, 또는 안내 하나여야 한다.
     * @param fallback parts 를 그 순서대로 이어 붙인 답. 답 말고는 모두 여기서 가져온다.
     * @return 소제목을 넣은 fallback, 또는 fallback 그 자체
     */
    public CoachAskResponse render(String template, List<CoachAskResponse> parts, CoachAskResponse fallback) {
        if (!semanticEnabled) {
            return fallback;
        }
        try {
            Request request = request(template, parts);
            List<Integer> places = request == null ? null : places(parts, fallback);
            if (places == null) {
                return fallback;
            }
            String trainerId = securityUtils.getCurrentUserId();
            // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
            long epoch = access.epoch(trainerId);
            access.requireTrainer(trainerId);
            if (access.outsideOwnSandbox(trainerId)) {
                return fallback;
            }
            Composed composed = ask(request);
            if (composed == null || !access.sameEpoch(trainerId, epoch)) return fallback;
            var rendered = compose(composed, places, fallback);
            log.info("event=coach_composition stage=GROUNDED slots={}", parts.size());
            return rendered;
        } catch (RuntimeException e) {
            // 예외 메시지에는 주소나 응답이 섞일 수 있어 종류만 남긴다.
            refused(e.getClass().getSimpleName());
            return fallback;
        }
    }

    /** 보낼 수 있는 이름만 새로 적는다. 하나라도 정해진 값이 아니면 null 이고 부르지 않는다. */
    private static Request request(String template, List<CoachAskResponse> parts) {
        if (template == null || !STYLES.contains(template) || parts == null || parts.isEmpty()
            || parts.size() > MAX_ITEMS) {
            return null;
        }
        List<Slot> slots = new ArrayList<>();
        for (CoachAskResponse part : parts) {
            Subject subject = Subject.of(part.topic());
            When period = When.of(part.period());
            if (subject == null || subject == Topic.UNKNOWN || period == null || !subject.allows(period)
                || "CLARIFY".equals(part.mode()) || !GRAMMAR.headings().containsKey(subject.name())) {
                return null;
            }
            slots.add(new Slot(subject.name(), period.name()));
        }
        boolean guide = slots.stream().anyMatch(slot -> Topic.GUIDE.name().equals(slot.topic()));
        if (guide ? slots.size() != 1 : slots.size() < 2 || new HashSet<>(slots).size() != slots.size()) {
            return null;
        }
        List<String> guides = guide ? guides(parts.getFirst()) : List.of();
        return guide && guides.isEmpty() ? null : new Request(VERSION, template, slots, guides);
    }

    /** 답의 근거가 된 공개 안내. 목록에 없거나 제목이 다른 안내가 섞였으면 비어 있다. */
    private static List<String> guides(CoachAskResponse part) {
        List<String> slugs = new ArrayList<>();
        for (CoachToolResult.Source source : part.sources()) {
            if (source.path().startsWith(GUIDE_ANCHOR)) {
                String slug = source.path().substring(GUIDE_ANCHOR.length());
                if (!source.title().equals(GRAMMAR.guides().get(slug))) {
                    return List.of();
                }
                if (!slugs.contains(slug)) slugs.add(slug);
            }
        }
        return slugs.size() > MAX_ITEMS ? List.of() : slugs;
    }

    /** fallback 의 답에서 각 답이 시작하는 자리. 순서대로 모두 들어 있지 않으면 null 이다. */
    private static List<Integer> places(List<CoachAskResponse> parts, CoachAskResponse fallback) {
        List<Integer> places = new ArrayList<>();
        int from = 0;
        for (CoachAskResponse part : parts) {
            int place = part.answer().isBlank() ? -1 : fallback.answer().indexOf(part.answer(), from);
            if (place < 0) {
                return null;
            }
            places.add(place);
            from = place + part.answer().length();
        }
        return places;
    }

    private Composed ask(Request plan) {
        return aiRestClient.post().uri("/coach-plan")
            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
            .body(plan)
            .exchange((request, response) -> {
                int status = response.getStatusCode().value();
                if (status != HttpStatus.OK.value()) {
                    return refused("STATUS_" + status);
                }
                if (!modelRan(request.getHeaders(), response.getHeaders())) {
                    return refused("RECEIPT");
                }
                byte[] body = response.getBody().readNBytes(MAX_BODY + 1);
                return body.length > MAX_BODY ? refused("SIZE") : read(JSON.readTree(body), plan.slots());
            });
    }

    /** CoachIntentPlanner 와 같은 기준이다. 이번 예약으로 모델을 실제로 불렀다는 영수증이 있어야 한다. */
    private static boolean modelRan(HttpHeaders sent, HttpHeaders received) {
        List<String> reservation = sent.get(PaidAiInterceptor.RESERVATION_ID_HEADER);
        return reservation != null && reservation.equals(received.get(PaidAiInterceptor.RESERVATION_ID_HEADER))
            && List.of("SETTLED").equals(received.get("X-Fitcore-Usage"));
    }

    /** 모든 칸에 순서대로 하나씩, 그 주제에 허용한 소제목일 때만 받는다. */
    private static Composed read(JsonNode answer, List<Slot> slots) {
        JsonNode version = answer.path("version");
        JsonNode blocks = answer.path("blocks");
        JsonNode closing = answer.path("closing");
        if (!answer.isObject() || answer.size() != 3 || !version.isInt() || version.intValue() != VERSION
            || !blocks.isArray() || blocks.size() != slots.size()
            || !closing.isTextual() || !GRAMMAR.closings().contains(closing.textValue())) {
            return refused("FORMAT");
        }
        List<String> headings = new ArrayList<>();
        for (int i = 0; i < slots.size(); i++) {
            JsonNode block = blocks.get(i);
            JsonNode slot = block.path("slot");
            JsonNode heading = block.path("heading");
            if (!block.isObject() || block.size() != 2 || !slot.isInt() || slot.intValue() != i || !heading.isTextual()
                || !GRAMMAR.headings().get(slots.get(i).topic()).contains(heading.textValue())) {
                return refused("FORMAT");
            }
            headings.add(heading.textValue());
        }
        return new Composed(headings, closing.textValue());
    }

    private static CoachAskResponse compose(Composed composed, List<Integer> places, CoachAskResponse fallback) {
        StringBuilder answer = new StringBuilder(fallback.answer());
        for (int i = places.size() - 1; i >= 0; i--) { // 뒤에서부터 넣어야 앞의 자리가 밀리지 않는다.
            answer.insert(places.get(i), composed.headings().get(i) + "\n");
        }
        if (!composed.closing().isEmpty()) {
            answer.append("\n\n").append(composed.closing());
        }
        return new CoachAskResponse(answer.toString(), fallback.topic(), fallback.period(), fallback.mode(),
            fallback.sources(), fallback.rows(), fallback.suggestions(), fallback.parts());
    }

    private static <T> T refused(String reason) {
        log.info("event=coach_composition_unavailable reason={}", reason);
        return null;
    }

    /** AI 서버와 함께 쓰는 생성 파일(grounding-v4.json)이 허용하는 문구 전부. headings 는 주제마다 가능한 소제목이다. */
    private record Grammar(Map<String, Set<String>> headings, Set<String> closings, Map<String, String> guides) {
        static Grammar load() {
            try (InputStream file = CoachComposition.class.getResourceAsStream("/grounding-v4.json")) {
                JsonNode contract = JSON.readTree(StreamUtils.copyToByteArray(file));
                Map<String, Set<String>> headings = new HashMap<>();
                contract.path("nouns").properties().forEach(topic -> {
                    Set<String> allowed = new HashSet<>();
                    for (JsonNode prefix : contract.path("prefix")) {
                        for (JsonNode noun : topic.getValue()) {
                            for (JsonNode suffix : contract.path("suffix")) {
                                allowed.add(prefix.textValue() + noun.textValue() + suffix.textValue());
                            }
                        }
                    }
                    headings.put(topic.getKey(), Set.copyOf(allowed));
                });
                Set<String> closings = new HashSet<>();
                contract.path("closing").forEach(closing -> closings.add(closing.textValue()));
                Map<String, String> guides = new HashMap<>();
                contract.path("guides").properties()
                    .forEach(guide -> guides.put(guide.getKey(), guide.getValue().textValue()));
                return new Grammar(Map.copyOf(headings), Set.copyOf(closings), Map.copyOf(guides));
            } catch (IOException e) {
                throw new IllegalStateException("grounding-v4.json", e);
            }
        }
    }
}
