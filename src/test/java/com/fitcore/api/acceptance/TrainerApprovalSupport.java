package com.fitcore.api.acceptance;

import java.util.List;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = {
    "fit.trainer.enabled=true",
    "fit.trainer.sharing-enabled=true",
    "app.trainer.applications-enabled=true",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=google",
    "app.trainer.master.subject=" + TrainerApprovalSupport.H2_SUBJECT
})
abstract class TrainerApprovalSupport extends TrainerJourneySupport {
    @Autowired MasterBootstrapService bootstrap;

    static final String ME = "/api/trainer/me";
    static final String INVITES = "/api/trainer/invites";
    static final String LINKS = "/api/trainer/links";

    static final String H2_SUBJECT = "synthetic-acceptance-operator";

    @Override
    Actor registerOperator() {
        if (socialAccounts.findByProviderAndProviderId("google", H2_SUBJECT).isEmpty()) {
            register("operator", H2_SUBJECT);
        }
        var login = socialAccounts.findByProviderAndProviderId("google", H2_SUBJECT).orElseThrow();
        bootstrap.onVerifiedLogin(login);
        var refreshed = users.findById(login.getUser().getUserId()).orElseThrow();
        return new Actor(refreshed, login.getId());
    }

    private void applyAndApprove(Actor applicant) throws Exception {
        var request = json.createObjectNode().put("displayName", "코치" + applicant.id.substring(0, 8))
            .put("noticeVersion", "trainer-apply-v1").put("confirmed", true);
        var pending = body(applicant.call(submit("/api/trainer-applications", request))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING")));
        expectRole(applicant, "MEMBER").andExpect(jsonPath("$.applicationStatus").value("PENDING"));
        applicant.call(get(INVITES)).andExpect(status().isForbidden());
        String approval = "/api/admin/trainer-applications/" + pending.required("applicationId").asText() + "/approve";
        var decision = json.createObjectNode().put("reasonCode", "OWNER_REQUEST");
        applicant.call(submit(approval, decision.deepCopy().put("maxMembers", 10))).andExpect(status().isForbidden());
        owner.call(submit(approval, decision.put("maxMembers", 10))).andExpect(status().isOk());
    }

    @BeforeEach
    void verifyRoles() throws Exception {
        expectRole(owner, "ADMIN");
        expectRole(member, "MEMBER");
        expectRole(otherMember, "MEMBER");
        for (Actor applicant : List.of(trainer, otherTrainer)) {
            expectRole(applicant, "MEMBER");
            applyAndApprove(applicant);
            expectRole(applicant, "TRAINER").andExpect(jsonPath("$.applicationStatus").value("APPROVED"));
        }
    }

    ResultActions expectRole(Actor actor, String role) throws Exception {
        return actor.call(get(ME)).andExpect(status().isOk()).andExpect(jsonPath("$.role").value(role));
    }

    MockHttpServletRequestBuilder submit(String url, ObjectNode payload) {
        return post(url).contentType(MediaType.APPLICATION_JSON).content(payload.toString());
    }

    static final String MEMBERS = "/api/trainer/members";
    static final String CAPACITY = "/api/admin/trainers/{id}/capacity";

    void agreeToService(Actor applicant) throws Exception {
        applicant.call(put(
            "/api/trainer/privacy/consents/SERVICE").contentType(MediaType.APPLICATION_JSON).content(
            json.createObjectNode().put("version", ConsentPurpose.SERVICE.version())
                .put("confirmed", true).toString())).andExpect(status().isOk());
    }

    String applyForMembership(Actor coach, Actor applicant) throws Exception {
        agreeToService(applicant);
        var issued = body(coach.call(post(MEMBERS + "/code")).andExpect(status().is2xxSuccessful()));
        var pending = body(applicant.call(submit(MEMBERS + "/applications",
            json.createObjectNode().set("code", issued.required("code")))).andExpect(status().is2xxSuccessful())
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.linkId").doesNotExist()));
        return pending.required("applicationId").asText();
    }

    ResultActions approve(Actor coach, String applicationId) throws Exception {
        return coach.call(post(MEMBERS + "/{id}/approve", applicationId));
    }

    String approveLink(Actor coach, String applicationId) throws Exception {
        var approved = body(approve(coach, applicationId).andExpect(status().is2xxSuccessful())
            .andExpect(jsonPath("$.status").value("ACTIVE"))
            .andExpect(jsonPath("$.linkId").isNotEmpty()));
        return approved.required("linkId").asText();
    }

    String connect(Actor coach, Actor applicant) throws Exception {
        return approveLink(coach, applyForMembership(coach, applicant));
    }
}
