package com.fitcore.api.domain.trainer.share;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.ConsentWithdrawnEvent;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

/** 읽기와 등록은 두 스위치와 세 컴포넌트가 모두 필요하다. 본인의 철회만 소유권 검사를 허용한다. */
class TrainerShareDisabledTest {
    private final String linkId = UUID.randomUUID().toString();
    private final String id = UUID.randomUUID().toString();

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void everythingIsNotFoundUnlessBothSwitchesAreOn(boolean trainer, boolean sharing) {
        assertClosed(gate(trainer, sharing, true, true, true));
    }

    @ParameterizedTest
    @CsvSource({"false,true,true", "true,false,true", "true,true,false"})
    void aMissingComponentKeepsTheFeatureClosed(boolean access, boolean links, boolean consent) {
        assertClosed(gate(true, true, access, links, consent));
    }

    @Test
    void theGateOpensWhenEverythingIsPresent() {
        ShareGate gate = gate(true, true, true, true, true);
        assertThat(gate.ready()).isTrue();
        assertThat(gate.parties(linkId)).isPresent();
        assertThat(gate.parties(linkId.toUpperCase())).isEmpty();
        assertThat(gate.sensitiveEpoch("m")).hasValue(1L);
        assertThat(gate.sensitiveAllowed("m", 1L)).isTrue();
        assertThat(gate.sensitiveAllowed("m", 2L)).isFalse();
    }

    /** 꺼 둔 동안의 철회를 놓치면 다시 켰을 때 예전 공유가 남는다. */
    @Test
    void aSensitiveWithdrawalIsAppliedEvenWhileTheFeatureIsOff() {
        ShareStore store = mock(ShareStore.class);
        ShareConsentListener listener = new ShareConsentListener(
            new TrainerShareService(gate(false, false, false, false, false), store, null));

        listener.on(new ConsentWithdrawnEvent("m", ConsentPurpose.QUALITY, 9L));
        listener.on(new ConsentWithdrawnEvent("m", ConsentPurpose.SERVICE, 9L));
        verifyNoInteractions(store);

        listener.on(new ConsentWithdrawnEvent("m", ConsentPurpose.SENSITIVE, 3L));
        verify(store).withdrawUpTo(eq("m"), eq(3L), any());
    }

    private void assertClosed(ShareGate gate) {
        ShareStore store = mock(ShareStore.class);
        TrainerShareService service = new TrainerShareService(gate, store, null);
        Stream.<ThrowingCallable>of(
            () -> service.consent("m", linkId),
            () -> service.grant("m", linkId, new ConsentRequest(ShareNotice.VERSION, true)),
            () -> service.withdraw("m", linkId),
            () -> service.preview("m", new PreviewRequest(linkId, ShareItemType.DIET, id)),
            () -> service.create("m", new CreateRequest(linkId, ShareItemType.DIET, id, "0", ShareNotice.VERSION, true)),
            () -> service.mine("m", linkId),
            () -> service.revoke("m", id),
            () -> service.received("t", linkId),
            () -> service.receivedOne("t", linkId, id)
        ).forEach(call -> assertThat(org.assertj.core.api.Assertions.catchThrowableOfType(ShareException.class, call)
            .getStatus()).isEqualTo(HttpStatus.NOT_FOUND));

        assertThat(gate.parties(linkId)).isEmpty();
        assertThat(gate.sensitiveEpoch("m")).isEmpty();
        assertThat(gate.sensitiveAllowed("m", 1L)).isFalse();
        assertThat(new TrainerShares(service).active(linkId, id)).isFalse();
        service.recheck(id);
        // Unknown or non-owner ids still get 404 above. No data read or other write is permitted.
        verify(store).withdraw(eq("m"), eq(linkId), any());
        verify(store).revoke(eq("m"), eq(id), any());
        verifyNoMoreInteractions(store);
    }

    private ShareGate gate(boolean trainer, boolean sharing, boolean withAccess, boolean withLinks, boolean withConsent) {
        TrainerAccess access = mock(TrainerAccess.class);
        when(access.activeMember("m")).thenReturn(true);
        when(access.activeTrainer("t")).thenReturn(true);
        TrainerLinks links = mock(TrainerLinks.class);
        when(links.active(anyString())).thenReturn(true);
        when(links.memberId(anyString())).thenReturn("m");
        when(links.trainerId(anyString())).thenReturn("t");
        TrainerConsent consent = mock(TrainerConsent.class);
        when(consent.sensitiveEpoch("m")).thenReturn(OptionalLong.of(1L));
        when(consent.sensitiveAllowed("m", 1L)).thenReturn(true);

        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (withAccess) beans.addBean("access", access);
        if (withLinks) beans.addBean("links", links);
        if (withConsent) beans.addBean("consent", consent);
        return new ShareGate(trainer, sharing, beans.getBeanProvider(TrainerAccess.class),
            beans.getBeanProvider(TrainerLinks.class), beans.getBeanProvider(TrainerConsent.class));
    }
}
