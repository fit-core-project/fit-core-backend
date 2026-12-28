package com.fitcore.api.domain.trainer.link.request;

/** No bean validation on the code: Spring's binding errors carry the rejected value into logs. */
public record InviteAcceptRequest(String code, String inviteId, Boolean confirmed) {
    @Override
    public String toString() {
        return "InviteAcceptRequest[code=***, inviteId=" + inviteId + ", confirmed=" + confirmed + "]";
    }
}
