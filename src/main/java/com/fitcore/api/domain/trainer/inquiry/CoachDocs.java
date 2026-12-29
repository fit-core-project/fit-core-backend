package com.fitcore.api.domain.trainer.inquiry;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;

/**
 * CoachGuides 에 없는 기본 기능(식단, 영양제, 무게, 체중)의 검토한 설명. resources/coach-docs 의 Markdown 에서 읽는다.
 *
 * <p>절마다 근거(원본 문서나 코드의 위치)를 적지만 답에는 내보내지 않는다. 답에 나가는 화면 주소는 문서에 직접 쓰지 못하고
 * {@link Screen} 에 있는 원본 화면 파일을 골라야 한다. 형식이 틀리면 서버가 뜨지 않는다. 고치는 방법은 coach-docs.md 에 있다.
 */
final class CoachDocs {
    private static final List<String> FILES = List.of("nutrition.md", "quicklog.md", "supplement.md", "body-weight.md");

    /** 답에 붙일 수 있는 화면 전부. 주소는 원본 화면 파일에서 만들어 둘이 어긋날 수 없다. */
    enum Screen {
        NUTRITION("app/nutrition/page.tsx", "식단과 영양 화면"),
        QUICKLOG("app/ai_quicklog/page.tsx", "말로 식단 기록 화면"),
        SUPPLEMENT("app/ai_supplement/page.tsx", "영양제 코치 화면"),
        ROUTINE("app/ai_routine/page.tsx", "루틴 화면"),
        HELPER("app/trainer/help/page.tsx", "코치 도우미 화면");

        final String file;
        final String label;

        Screen(String file, String label) {
            this.file = file;
            this.label = label;
        }

        String path() {
            return file.substring("app".length(), file.length() - "/page.tsx".length());
        }

        static Screen of(String file) {
            return Arrays.stream(values()).filter(screen -> screen.file.equals(file)).findFirst()
                .orElseThrow(() -> new IllegalStateException("unknown screen in coach docs: " + file));
        }
    }

    /**
     * @param topics  이 가운데 한 묶음의 말이 모두 질문에 있어야 이 절에 대한 질문이다
     * @param others  이 말이 있으면 다른 기능에 대한 질문이다
     * @param actions 이 절이 방법을 알려 주는 일. 질문이 다른 일을 물으면 답하지 않는다
     * @param needs   함께 보여야 하는 안내(CoachGuide)의 id. 그 기능이 꺼지면 이 절도 숨는다
     * @param origins 원본 위치. 확인용이며 답에 넣지 않는다
     */
    record Section(String id, String title, List<Source> sources, List<Set<String>> topics, Set<String> others,
                   Set<String> actions, Set<String> needs, List<String> origins,
                   String conditions, List<String> steps, String limitations) {
    }

    private static final Pattern FIELD = Pattern.compile("([^:]+): (.+)");
    private static final Pattern STEP = Pattern.compile("\\d+\\. (.+)");
    private static final Set<String> FIELDS = Set.of("id", "화면", "주제어", "다른 주제", "하는 일", "필요한 안내", "근거");
    private static final Set<String> PARTS = Set.of("이용 조건", "순서", "알아 두세요");

    /** 위의 상수로 읽으므로 그보다 뒤에 있어야 한다. */
    static final List<Section> ALL = load();

    private CoachDocs() {
    }

    private static List<Section> load() {
        List<Section> sections = new ArrayList<>();
        for (String file : FILES) {
            try (InputStream in = CoachDocs.class.getResourceAsStream("/coach-docs/" + file)) {
                if (in == null) throw new IllegalStateException("missing coach doc: " + file);
                sections.addAll(parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        Set<String> ids = new HashSet<>();
        for (Section section : sections) {
            if (!ids.add(section.id())) throw new IllegalStateException("duplicate coach doc: " + section.id());
        }
        return List.copyOf(sections);
    }

    /** "## 제목" 마다 한 절이다. 그 위의 글은 읽지 않는다. */
    static List<Section> parse(String markdown) {
        String[] blocks = markdown.replace("\r\n", "\n").split("(?m)^## ");
        return Stream.of(blocks).skip(1).map(CoachDocs::section).toList();
    }

    private static Section section(String block) {
        List<String> lines = block.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        String title = lines.getFirst();
        Map<String, List<String>> fields = new LinkedHashMap<>();
        Map<String, List<String>> parts = new LinkedHashMap<>();
        boolean comment = false;
        List<String> part = null;
        for (String line : lines.subList(1, lines.size())) {
            if (line.equals("<!--") || line.equals("-->")) {
                comment = line.equals("<!--");
            } else if (comment) {
                Matcher field = FIELD.matcher(line);
                if (!field.matches() || !FIELDS.contains(field.group(1))) throw broken(title, line);
                fields.computeIfAbsent(field.group(1), key -> new ArrayList<>()).add(field.group(2));
            } else if (line.startsWith("### ")) {
                part = new ArrayList<>();
                if (!PARTS.contains(line.substring(4)) || parts.put(line.substring(4), part) != null) {
                    throw broken(title, line);
                }
            } else if (part == null) {
                throw broken(title, line);
            } else {
                part.add(line);
            }
        }
        for (String required : List.of("id", "화면", "주제어", "하는 일", "근거")) {
            if (!fields.containsKey(required)) throw broken(title, required);
        }
        for (String required : PARTS) {
            if (parts.getOrDefault(required, List.of()).isEmpty()) throw broken(title, required);
        }
        return new Section(fields.get("id").getFirst(), title,
            fields.get("화면").stream().map(CoachDocs::source).toList(),
            list(fields, "주제어").stream().map(topic -> Set.of(topic.split("\\+"))).toList(),
            Set.copyOf(list(fields, "다른 주제")), Set.copyOf(list(fields, "하는 일")),
            Set.copyOf(list(fields, "필요한 안내")), List.copyOf(fields.get("근거")),
            String.join(" ", parts.get("이용 조건")), parts.get("순서").stream().map(line -> {
                Matcher step = STEP.matcher(line);
                if (!step.matches()) throw broken(title, line);
                return step.group(1);
            }).toList(), String.join(" ", parts.get("알아 두세요")));
    }

    /** "화면 파일 > 화면에 보이는 구역 이름". 구역은 없어도 된다. */
    private static Source source(String value) {
        String[] place = value.split(" > ", 2);
        Screen screen = Screen.of(place[0]);
        return new Source(place.length == 1 ? screen.label : screen.label + " · " + place[1], screen.path());
    }

    private static List<String> list(Map<String, List<String>> fields, String name) {
        return fields.getOrDefault(name, List.of()).stream().flatMap(value -> Stream.of(value.split(", "))).toList();
    }

    private static IllegalStateException broken(String title, String at) {
        return new IllegalStateException("broken coach doc: " + title + " / " + at);
    }
}
