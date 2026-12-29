package com.fitcore.api.domain.trainer.paid;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.util.StreamUtils;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;

/**
 * /coach-plan 의 두 단계를 본문으로 구분한다. 첫 단계는 v1~v3 의 도구 선택이고, 둘째 단계(v4)는 첫 단계가 고른 주제를 같은
 * 순서로 다시 적은 것만 인정한다. 정해진 이름만 통과하므로 질문, 이름, 수치, 주소가 섞인 본문은 보내지 않는다.
 *
 * <p>읽지 못하는 본문은 예외 없이 "아니다"로 답한다.
 */
final class CoachPlanStage {
    /** v3 응답과 v4 요청의 최대 크기. */
    static final int MAX_BODY = 1024;

    private static final String GUIDE = "GUIDE";
    private static final Set<String> RANKINGS = Set.of("LOW_ATTENDANCE", "ROSTER_PLATEAU");
    private static final Set<String> PERIODS = Set.of("TODAY", "THIS_WEEK", "NEXT_WEEK", "THIS_MONTH", "LAST_MONTH",
        "LAST_14_DAYS", "LAST_3_MONTHS");
    private static final Set<String> DAYS = Set.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    private static final Set<String> STYLES = Set.of("COMPARE", "SUMMARY", "STEPS");
    private static final Set<String> TEMPLATES = Set.of("DIRECT", "SUMMARY", "COMPARE", "STEPS");

    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    /** 주제와 공개 안내의 이름은 AI 서버와 함께 쓰는 생성 파일이 정한다. */
    private static final Set<String> TOPICS;
    private static final Set<String> GUIDES;

    static {
        try (InputStream file = CoachPlanStage.class.getResourceAsStream("/grounding-v4.json")) {
            JsonNode contract = JSON.readTree(StreamUtils.copyToByteArray(file));
            TOPICS = Set.copyOf(names(contract.path("nouns")));
            GUIDES = Set.copyOf(names(contract.path("guides")));
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private CoachPlanStage() {
    }

    /** 첫 단계로 보낼 수 있는 본문의 버전(1~3). 아니면 0. */
    static int firstVersion(byte[] body) {
        JsonNode version = parse(body).path("version");
        return version.isInt() && version.intValue() >= 1 && version.intValue() <= 3 ? version.intValue() : 0;
    }

    /**
     * v3 응답이 둘째 단계를 부를 수 있는 선택이면 고른 주제를 순서대로 준다. 도구가 둘 이상이거나 안내 하나일 때뿐이고, 되묻기나
     * 약속과 조금이라도 다른 응답이면 비어 있다.
     */
    static List<String> selected(byte[] response) {
        JsonNode plan = response.length > MAX_BODY ? parse(new byte[0]) : parse(response);
        JsonNode calls = plan.path("toolCalls");
        if (!exactly(plan, "version", "toolCalls", "template") || !is(plan.path("version"), 3) || !calls.isArray()
            || calls.isEmpty() || calls.size() > 3 || !oneOf(plan.path("template"), TEMPLATES)) {
            return List.of();
        }
        List<String> topics = new ArrayList<>();
        Set<JsonNode> distinct = new HashSet<>();
        for (JsonNode call : calls) {
            JsonNode name = call.path("name");
            JsonNode arguments = call.path("arguments");
            JsonNode period = arguments.path("period");
            if (!exactly(call, "name", "arguments") || !exactly(arguments, "period") || !oneOf(name, TOPICS)
                || !period.isTextual() || !distinct.add(call)
                || !"DEFAULT".equals(period.textValue()) && !allows(name.textValue(), period.textValue())) {
                return List.of();
            }
            topics.add(name.textValue());
        }
        return composable(topics) ? List.copyOf(topics) : List.of();
    }

    /** 약속한 v4 본문과 정확히 같고, 첫 단계가 고른 주제를 그 순서대로 담았는지. */
    static boolean follows(byte[] body, List<String> selected) {
        JsonNode plan = body.length > MAX_BODY ? parse(new byte[0]) : parse(body);
        JsonNode slots = plan.path("slots");
        JsonNode guides = plan.path("guides");
        if (!exactly(plan, "version", "style", "slots", "guides") || !is(plan.path("version"), 4)
            || !oneOf(plan.path("style"), STYLES) || !slots.isArray() || !guides.isArray()) {
            return false;
        }
        List<String> topics = new ArrayList<>();
        Set<JsonNode> distinct = new HashSet<>();
        for (JsonNode slot : slots) {
            JsonNode topic = slot.path("topic");
            JsonNode period = slot.path("period");
            if (!exactly(slot, "topic", "period") || !oneOf(topic, TOPICS) || !period.isTextual()
                || !allows(topic.textValue(), period.textValue()) || !distinct.add(slot)) {
                return false;
            }
            topics.add(topic.textValue());
        }
        for (JsonNode guide : guides) {
            if (!oneOf(guide, GUIDES) || !distinct.add(guide)) {
                return false;
            }
        }
        boolean counted = topics.contains(GUIDE) ? !guides.isEmpty() && guides.size() <= 3 : guides.isEmpty();
        return counted && composable(topics) && topics.equals(selected);
    }

    /** 안내는 혼자, 조회는 둘이나 셋일 때만 엮을 것이 있다. */
    private static boolean composable(List<String> topics) {
        return topics.contains(GUIDE) ? topics.size() == 1 : topics.size() == 2 || topics.size() == 3;
    }

    /** 하루는 일정에만, 다음 주는 회원 비교가 아닌 주제에만 있다. */
    private static boolean allows(String topic, String period) {
        if (PERIODS.contains(period)) {
            return !"NEXT_WEEK".equals(period) || !RANKINGS.contains(topic);
        }
        return "AGENDA".equals(topic) && period.matches("(?:THIS|NEXT)_WEEK_[A-Z]{3}")
            && DAYS.contains(period.substring(period.length() - 3));
    }

    private static JsonNode parse(byte[] body) {
        try {
            JsonNode tree = JSON.readTree(body);
            return tree == null ? JSON.createObjectNode() : tree;
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    private static boolean exactly(JsonNode node, String... names) {
        return node.isObject() && node.size() == names.length && names(node).equals(Set.of(names));
    }

    private static Set<String> names(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static boolean is(JsonNode version, int expected) {
        return version.isInt() && version.intValue() == expected;
    }

    private static boolean oneOf(JsonNode value, Set<String> known) {
        return value.isTextual() && known.contains(value.textValue());
    }
}
