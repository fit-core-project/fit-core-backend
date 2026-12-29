package com.fitcore.api.domain.trainer.operations;

import java.util.Comparator;
import java.util.stream.Stream;

/** 뒤로 갈수록 급하다. 확인하지 못한 항목은 정상으로 보이면 안 되므로 UNKNOWN 이 OK 보다 뒤다. */
public enum OperationsLevel {
    OK,
    UNKNOWN,
    WARNING,
    CRITICAL;

    static OperationsLevel worst(Stream<OperationsLevel> levels) {
        return levels.max(Comparator.naturalOrder()).orElse(UNKNOWN);
    }
}
