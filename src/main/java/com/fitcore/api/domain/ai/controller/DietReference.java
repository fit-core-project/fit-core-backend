package com.fitcore.api.domain.ai.controller;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * The optional {@code reference} of a {@code db_estimate} food: the published data it was estimated from.
 * It is only displayed and never stored, so only the fields agreed with the AI server are relayed.
 */
final class DietReference {
    private static final String FIELD = "reference";
    private static final int MAX_TEXT = 255;
    private static final List<String> TEXTS = List.of("publisher", "published", "food_id", "basis_unit");
    private static final String OTHER_BASIS_DIFFERS = "other_basis_differs";
    /** Always false in the contract: an estimate never knows the actual recipe. */
    private static final String RECIPE_KNOWN = "recipe_known";

    private DietReference() {}

    /** Replace each reference with its known fields, or remove it. Returns whether any item had one. */
    static boolean filter(JsonNode items) {
        boolean found = false;
        for (JsonNode item : items) {
            if (!(item instanceof ObjectNode food) || !food.has(FIELD)) continue;
            found = true;
            ObjectNode known = knownFields(food);
            if (known.isEmpty()) {
                food.remove(FIELD);
            } else {
                food.set(FIELD, known);
            }
        }
        return found;
    }

    /** Omitted fields stay omitted. One malformed field empties the result: a partial reference would mislead. */
    private static ObjectNode knownFields(ObjectNode food) {
        ObjectNode known = JsonNodeFactory.instance.objectNode();
        if (!"db_estimate".equals(food.path("source").textValue())) return known;
        JsonNode reference = food.get(FIELD);
        for (String field : TEXTS) {
            if (!reference.hasNonNull(field)) continue;
            JsonNode value = reference.get(field);
            if (!value.isTextual() || value.textValue().length() > MAX_TEXT) return known.removeAll();
            if (!value.textValue().isBlank()) known.set(field, value);
        }
        if (reference.hasNonNull(OTHER_BASIS_DIFFERS)) {
            JsonNode value = reference.get(OTHER_BASIS_DIFFERS);
            if (!value.isBoolean()) return known.removeAll();
            known.set(OTHER_BASIS_DIFFERS, value);
        }
        if (reference.hasNonNull(RECIPE_KNOWN)) {
            JsonNode value = reference.get(RECIPE_KNOWN);
            if (!value.isBoolean() || value.booleanValue()) return known.removeAll();
            known.set(RECIPE_KNOWN, value);
        }
        return known;
    }
}
