package com.fitcore.api.domain.trainer.share;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 메시지에 id 나 기록 내용을 넣지 않는다. */
@Getter
class ShareException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private ShareException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    /** 없는 연결, 남의 기록, 끝난 공유, 꺼진 기능을 구분하지 않는다. */
    static ShareException notFound() {
        return new ShareException(HttpStatus.NOT_FOUND, "SHARE_NOT_FOUND", "공유 정보를 찾을 수 없어요.");
    }

    static ShareException sensitiveConsentRequired() {
        return conflict("SHARE_SENSITIVE_CONSENT_REQUIRED", "민감정보 처리 동의가 먼저 필요해요.");
    }

    static ShareException consentRequired() {
        return conflict("SHARE_CONSENT_REQUIRED", "이 트레이너에게 제공하는 동의가 필요해요.");
    }

    static ShareException noticeChanged() {
        return conflict("SHARE_NOTICE_CHANGED", "고지 내용이 바뀌었어요. 다시 확인해 주세요.");
    }

    static ShareException previewChanged() {
        return conflict("SHARE_PREVIEW_CHANGED", "미리보기 뒤에 기록이 바뀌었어요. 다시 확인해 주세요.");
    }

    static ShareException limitReached() {
        return conflict("SHARE_LIMIT", "공유 중인 항목이 너무 많아요. 일부를 멈춘 뒤 다시 시도해 주세요.");
    }

    private static ShareException conflict(String code, String message) {
        return new ShareException(HttpStatus.CONFLICT, code, message);
    }
}
