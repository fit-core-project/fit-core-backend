package com.fitcore.api.domain.ai.controller;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * The optional {@code reference} of a parsed food: which food its values were estimated from.
 * It is only displayed and never stored, so only known diet fields are relayed to the client.
 */
final class DietReference {
    private static final String FIELD = "reference";
    private static final int MAX_TEXT = 255;
    private static final List<String> TEXTS = List.of("food_name", "unit", "source");
    private static final List<String> NUMBERS = List.of("amount", "amount_g", "kcal", "protein_g", "carbs_g",
        "fat_g", "sugar_g", "fiber_g", "sodium_mg");

    private DietReference() {}

    /** Replace each reference with its known fields, or remove it. Returns whether any item had one. */
    static boolean filter(JsonNode items) {
        boolean found = false;
        for (JsonNode item : items) {
            if (!(item instanceof ObjectNode food) || !food.has(FIELD)) continue;
            found = true;
            ObjectNode known = knownFields(food.get(FIELD));
            if (known.isEmpty()) {
                food.remove(FIELD);
            } else {
                food.set(FIELD, known);
            }
        }
        return found;
    }

    /** One malformed known field empties the result: a partial reference would mislead. */
    private static ObjectNode knownFields(JsonNode reference) {
        ObjectNode known = JsonNodeFactory.instance.objectNode();
        for (String field : TEXTS) {
            if (!reference.hasNonNull(field)) continue;
            JsonNode value = reference.get(field);
            if (!value.isTextual() || value.textValue().length() > MAX_TEXT) return known.removeAll();
            if (!value.textValue().isBlank()) known.set(field, value);
        }
        for (String field : NUMBERS) {
            if (!reference.hasNonNull(field)) continue;
            JsonNode value = reference.get(field);
            if (!value.isNumber() || !Double.isFinite(value.doubleValue()) || value.doubleValue() < 0) {
                return known.removeAll();
            }
            known.set(field, value);
        }
        return known;
    }
}
