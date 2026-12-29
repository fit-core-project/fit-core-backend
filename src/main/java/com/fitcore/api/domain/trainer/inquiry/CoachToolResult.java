package com.fitcore.api.domain.trainer.inquiry;

import java.util.List;

public record CoachToolResult(String answer, List<Source> sources, List<Row> rows, List<String> suggestions) {
    public record Source(String title, String path) {}
    public record Row(String label, String value) {}
}
