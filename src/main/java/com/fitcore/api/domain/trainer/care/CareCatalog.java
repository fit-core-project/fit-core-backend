package com.fitcore.api.domain.trainer.care;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 운동 카탈로그. 이름을 찾는 순서는 공유 화면(ShareItems)과 같다. */
final class CareCatalog {
    static final String SQL = "SELECT id, name_kr, name_en, equipment_req, movement_type FROM exercise_tier ORDER BY id";
    /** 카탈로그에 없는 이름은 자유 입력일 수 있어 내보내지 않는다. */
    private static final String CUSTOM_EXERCISE = "직접 입력한 운동";

    private final Map<Long, Row> rows;
    private final List<Row> ordered;

    CareCatalog(List<Row> rows) {
        this.ordered = rows;
        this.rows = rows.stream().collect(Collectors.toMap(Row::id, row -> row));
    }

    record Row(long id, String nameKr, String nameEn, String equipment, String movement) {
        private String displayName() {
            return Stream.of(nameKr == null ? "" : nameKr.strip(), nameEn == null ? "" : nameEn.strip())
                .filter(name -> !name.isEmpty()).findFirst().orElse(null);
        }

        private boolean named(String name) {
            return Stream.of(nameKr, nameEn).filter(Objects::nonNull).anyMatch(each -> name.equalsIgnoreCase(each.strip()));
        }
    }

    /** 기록에 적힌 종목 번호. 카탈로그에 없으면 null 이고, 이름으로 짐작하지 않는다. */
    Long id(String exerciseId) {
        Long id = exerciseId != null && exerciseId.matches("[0-9]{1,18}") ? Long.valueOf(exerciseId) : null;
        return id != null && rows.containsKey(id) ? id : null;
    }

    String name(String exerciseId, String snapshot) {
        Long id = id(exerciseId);
        String name = id == null ? null : rows.get(id).displayName();
        if (name != null) return name;
        if (snapshot == null || snapshot.isBlank()) return CUSTOM_EXERCISE;
        return ordered.stream().filter(row -> row.named(snapshot.strip())).map(Row::displayName)
            .filter(Objects::nonNull).findFirst().orElse(CUSTOM_EXERCISE);
    }

    /**
     * 바벨로만 하는 근력 운동인지. 이때만 적힌 kg 이 언제나 전체 무게다. 운동 기록에는 한 손 무게인지, 보조 중량인지, 어느 기구인지가
     * 없어, 다른 기구로도 할 수 있는 종목은 번호와 kg 이 같아도 견줄 수 없다.
     */
    boolean wholeWeight(Long id) {
        Row row = id == null ? null : rows.get(id);
        return row != null && "barbell".equals(key(row.equipment()))
            && Set.of("compound", "isolation").contains(key(row.movement()));
    }

    static String key(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }
}
