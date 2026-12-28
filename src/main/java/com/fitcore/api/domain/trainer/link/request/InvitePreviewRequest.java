package com.fitcore.api.domain.trainer.link.request;

/** No bean validation on the code: Spring's binding errors carry the rejected value into logs. */
public record InvitePreviewRequest(String code) {
    @Override
    public String toString() {
        return "InvitePreviewRequest[code=***]";
    }
}
