package com.fitcore.api.domain.trainer.sessions;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** 세 플래그가 모두 true 일 때만 빈을 등록한다. 기본값은 모두 꺼짐이고, 하나라도 꺼지면 경로 자체가 404 다. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnProperty(
    name = {"fit.trainer.enabled", "fit.trainer.pt.enabled", "fit.trainer.pt.sessions.enabled"}, havingValue = "true")
@interface PtSessionsEnabled {
}
