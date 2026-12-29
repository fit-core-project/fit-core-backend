package com.fitcore.api.infrastructure.ai.client;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext;

@Component
@RequiredArgsConstructor
@Slf4j
public class AiClient {
    private final RestClient aiRestClient;

    /** 요청 필드는 그대로 두고 routineContext 하나만 더한다. toString 은 디버그 로그에 본문이 남지 않게 숨긴다. */
    private record Outbound(
        @JsonUnwrapped AiRoutineRequest request,
        @JsonInclude(JsonInclude.Include.NON_NULL) RoutineContext routineContext
    ) {
        @Override
        public String toString() {
            return "[hidden]";
        }
    }

    /** @param context 서버가 읽은 본인의 기록. 없으면 routineContext 를 보내지 않는다. */
    public AiRoutineResponse generateRoutine(AiRoutineRequest aiRequest, RoutineContext context) {
        log.info("event=ai_request endpoint=generate-routine");
        return aiRestClient.post()
            .uri("/generate-routine")
            .contentType(MediaType.APPLICATION_JSON)
            .body(new Outbound(aiRequest, context))
            .retrieve()
            .body(AiRoutineResponse.class);
    }

}
