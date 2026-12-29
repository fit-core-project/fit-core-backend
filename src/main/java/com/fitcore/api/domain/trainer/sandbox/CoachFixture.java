package com.fitcore.api.domain.trainer.sandbox;

import java.time.LocalDate;
import java.util.List;

/** Created only after the real owner and the synthetic accounts have been locked and validated. */
record CoachFixture(String ownerId, String trainerId, LocalDate baseDate, List<Member> members) {
    CoachFixture {
        members = List.copyOf(members);
    }

    record Member(int number, String userId, String linkId) {
        boolean shared() {
            return number >= 1 && number <= 8;
        }
    }
}

