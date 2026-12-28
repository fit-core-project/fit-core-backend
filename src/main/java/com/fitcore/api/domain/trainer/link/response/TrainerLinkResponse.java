package com.fitcore.api.domain.trainer.link.response;

import java.time.Instant;

public record TrainerLinkResponse(String linkId, String partnerAlias, Instant createdAt) {
}
