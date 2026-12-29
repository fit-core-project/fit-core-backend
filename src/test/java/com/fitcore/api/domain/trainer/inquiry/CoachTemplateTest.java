package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fitcore.api.domain.trainer.inquiry.CoachAskRequest.Context;
import com.fitcore.api.domain.trainer.inquiry.CoachAskResponse.Part;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.GlobalExceptionHandler;
import com.fitcore.api.global.error.exception.BusinessException;

import tools.jackson.databind.json.JsonMapper;

/** 요청과 응답의 모양, 여러 답을 합치는 규칙. 모두 합성 자료이고 DB, 네트워크, Spring 컨텍스트를 쓰지 않는다. */
class CoachTemplateTest {
    private static final String SECRET = "SECRET-무릎통증";
    private static final String AGENDA_TODAY = "{\"topic\":\"AGENDA\",\"period\":\"TODAY\"}";
    private static final Source MEMBERS = new Source("회원 관리", "/trainer/members");
    private static final Source WORKOUTS = new Source("운동 기록", "/trainer/shares");
    private static final CoachAskResponse BALANCE = new CoachAskResponse("PT가 3회 남았어요.", "PT_BALANCE", "TODAY", "AI",
        List.of(MEMBERS), List.of(new Row("남은 횟수", "3회")), List.of("다음 일정은?"));
    private static final CoachAskResponse ATTENDANCE = new CoachAskResponse("이번 달 5번 출석했어요.", "ATTENDANCE",
        "THIS_MONTH", "AI", List.of(MEMBERS, WORKOUTS), List.of(new Row("출석", "5회")), List.of("그럼 지난달은?"));
    private static final CoachAskResponse LOWEST = new CoachAskResponse("출석률이 가장 낮은 회원은 1명이에요.", "LOW_ATTENDANCE",
        "LAST_MONTH", "LOCAL", List.of(WORKOUTS), List.of(new Row("출석", "5회")), List.of());

    /** HTTP 응답에 쓰는 Jackson 3. */
    private final JsonMapper json = JsonMapper.builder().build();

    // ---------------------------------------------------------------- 답 하나

    @ParameterizedTest
    @CsvSource({"GUIDE,GUIDE,TODAY", "LOCAL,AGENDA,NEXT_WEEK_MON", "CLARIFY,UNKNOWN,TODAY", "AI,BODY_TREND,LAST_3_MONTHS"})
    void aSingleAnswerIsReturnedUnchangedWhateverTheTemplateSays(String mode, String topic, String period) {
        CoachAskResponse only = new CoachAskResponse("받은 답", topic, period, mode, List.of(MEMBERS),
            List.of(new Row("합계", "3회")), List.of("다음 질문"));
        for (String template : Arrays.asList(null, "", "{1}", "{1} 그리고 {2}", "9회 남았어요. {1}")) {
            assertThat(CoachTemplate.compose(template, List.of(only))).isSameAs(only);
        }
    }

    // ---------------------------------------------------------------- 답 여러 개

    @Test
    void severalAnswersKeepEachPeriodSourceAndRowAndEndWithTheLastContext() {
        CoachAskResponse all = CoachTemplate.compose(null, List.of(BALANCE, ATTENDANCE, LOWEST));

        assertThat(all).isEqualTo(new CoachAskResponse(
            "PT가 3회 남았어요.\n\n이번 달 5번 출석했어요.\n\n출석률이 가장 낮은 회원은 1명이에요.",
            "LOW_ATTENDANCE", "LAST_MONTH", "AI", List.of(MEMBERS, WORKOUTS),
            List.of(new Row("남은 횟수", "3회"), new Row("출석", "5회"), new Row("출석", "5회")), List.of(),
            List.of(new Part(BALANCE.answer(), "PT_BALANCE", "TODAY", BALANCE.mode(), BALANCE.sources(), BALANCE.rows(), BALANCE.suggestions()),
                new Part(ATTENDANCE.answer(), "ATTENDANCE", "THIS_MONTH", ATTENDANCE.mode(), ATTENDANCE.sources(), ATTENDANCE.rows(), ATTENDANCE.suggestions()),
                new Part(LOWEST.answer(), "LOW_ATTENDANCE", "LAST_MONTH", LOWEST.mode(), LOWEST.sources(), LOWEST.rows(), LOWEST.suggestions()))));
        assertThat(CoachTemplate.compose(null, List.of(BALANCE, ATTENDANCE)).suggestions()).isEqualTo(List.of("그럼 지난달은?"));
    }

    /** 문장이 같아도 주제나 기간이 다르면 다른 답이다. 글만 보고 지우지 않는다. */
    @Test
    void equalSentencesForDifferentQuestionsAreBothKept() {
        CoachAskResponse month = answer("기록이 없어요.", "ATTENDANCE", "THIS_MONTH");
        CoachAskResponse before = answer("기록이 없어요.", "ATTENDANCE", "LAST_MONTH");
        CoachAskResponse both = CoachTemplate.compose(null, List.of(month, before));
        assertThat(both.answer()).isEqualTo("기록이 없어요.\n\n기록이 없어요.");
        assertThat(both.parts()).extracting(Part::period).containsExactly("THIS_MONTH", "LAST_MONTH");
    }

    @Test
    void approvedTemplatesOnlyArrangeKnownFacts() {
        var items = List.of(BALANCE, ATTENDANCE);
        assertThat(CoachTemplate.compose("COMPARE", items).answer()).isEqualTo("비교할 기록\nPT가 3회 남았어요.\n\n이번 달 5번 출석했어요.");
        assertThat(CoachTemplate.compose("STEPS", items).answer()).isEqualTo("• PT가 3회 남았어요.\n\n• 이번 달 5번 출석했어요.");
        assertThat(CoachTemplate.compose("SUMMARY", items).answer()).isEqualTo("조회 요약\nPT가 3회 남았어요.\n\n이번 달 5번 출석했어요.");
        assertThat(CoachTemplate.compose("DIRECT", items).answer()).isEqualTo("PT가 3회 남았어요.\n\n이번 달 5번 출석했어요.");
    }

    /** 숫자, 말로 쓴 숫자, 판단, 출처, 빠지거나 겹치거나 순서가 바뀐 칸. 하나라도 있으면 통째로 버린다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "{1}", "{2}", "{1} {1}", "{2} {1}", "{1} {2} {2}", "{1} {2} {3}", "{0} {1} {2}", "{1}{2}",
        "{1}그리고{2}", "-{1} {2}", "{1} 9회 {2}", "{1} 세 번 {2}", "{1} 출석이 낮아요 {2}", "{1} 그리고 그리고 {2}",
        "{1} {2} https://example.com", "{1} [출처](/admin) {2}", "{1} {2} 그리고", "{{1}} {{2}}", "{١} {2}", "$1 $2", "INVENTED"})
    void anUntrustedTemplateNeverChangesTheAnswers(String template) {
        CoachAskResponse both = CoachTemplate.compose(template, List.of(BALANCE, ATTENDANCE));
        assertThat(both).isEqualTo(CoachTemplate.compose(null, List.of(BALANCE, ATTENDANCE)));
        assertThat(both.answer()).isEqualTo("PT가 3회 남았어요.\n\n이번 달 5번 출석했어요.");
    }

    @Test
    void anOverlongTemplateIsIgnored() {
        assertThat(CoachTemplate.compose("{1}" + "\n".repeat(200) + "{2}", List.of(BALANCE, ATTENDANCE)).answer())
            .isEqualTo("PT가 3회 남았어요.\n\n이번 달 5번 출석했어요.");
    }

    @Test
    void slotsInsideAnAnswerStayLiteral() {
        CoachAskResponse odd = answer("{2} $1 \\1 {1}", "AGENDA", "TODAY");
        assertThat(CoachTemplate.compose("{1} {2}", List.of(odd, BALANCE)).answer())
            .isEqualTo("{2} $1 \\1 {1}\n\nPT가 3회 남았어요.");
    }

    @Test
    void onlyOneToThreeAnswersAreAccepted() {
        assertRejected(null);
        assertRejected(List.of());
        assertRejected(Collections.singletonList(null));
        assertRejected(Arrays.asList(BALANCE, null));
        assertRejected(List.of(BALANCE, ATTENDANCE, LOWEST, answer("답", "AGENDA", "TODAY")));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {"GUIDE,GUIDE,TODAY", "CLARIFY,UNKNOWN,TODAY", "LOCAL,GUIDE,TODAY",
        "AI,UNKNOWN,TODAY", "ai,AGENDA,TODAY", "null,AGENDA,TODAY", "AI,SECRET,TODAY", "AI,null,TODAY", "AI,AGENDA,SECRET",
        "AI,AGENDA,null", "AI,ATTENDANCE,NEXT_WEEK_MON", "LOCAL,LOW_ATTENDANCE,NEXT_WEEK"})
    void onlyToolAnswersAreCombined(String mode, String topic, String period) {
        CoachAskResponse other = new CoachAskResponse(SECRET, topic, period, mode, List.of(), List.of(), List.of());
        assertRejected(List.of(BALANCE, other));
        assertRejected(List.of(other, BALANCE));
    }

    @Test
    void repeatedQuestionsAndCombinedAnswersAreNotCombinedAgain() {
        assertRejected(List.of(BALANCE, BALANCE));
        assertRejected(List.of(BALANCE, answer(SECRET, "PT_BALANCE", "TODAY")));
        assertRejected(List.of(CoachTemplate.compose(null, List.of(BALANCE, ATTENDANCE)), LOWEST));
    }

    // ---------------------------------------------------------------- 응답의 모양

    @Test
    void theSevenFieldResponseIsSerializedExactlyAsBefore() {
        CoachAskResponse single = new CoachAskResponse("확인한 답이에요.", "ATTENDANCE", "THIS_MONTH", "LOCAL",
            List.of(MEMBERS), List.of(new Row("합계", "3회")), List.of("그럼 지난달은?"));
        String expected = """
            {"answer":"확인한 답이에요.","topic":"ATTENDANCE","period":"THIS_MONTH","mode":"LOCAL",\
            "sources":[{"title":"회원 관리","path":"/trainer/members"}],\
            "rows":[{"label":"합계","value":"3회"}],"suggestions":["그럼 지난달은?"]}""";
        assertThat(json.writeValueAsString(single)).isEqualTo(expected);
        assertThat(json.writeValueAsString(new CoachAskResponse(single.answer(), single.topic(), single.period(),
            single.mode(), single.sources(), single.rows(), single.suggestions(), null))).isEqualTo(expected);
        // 빈 목록을 빼는 것은 parts 뿐이다.
        assertThat(json.writeValueAsString(new CoachAskResponse("답", "UNKNOWN", "TODAY", "CLARIFY", List.of(), List.of(),
            List.of()))).isEqualTo("{\"answer\":\"답\",\"topic\":\"UNKNOWN\",\"period\":\"TODAY\",\"mode\":\"CLARIFY\","
                + "\"sources\":[],\"rows\":[],\"suggestions\":[]}");
    }

    @Test
    void partsAreSerializedOneLevelDeep() {
        var result = CoachTemplate.compose("DIRECT", List.of(BALANCE, LOWEST));
        var tree = json.readTree(json.writeValueAsString(result));
        assertThat(tree.path("parts").size()).isEqualTo(2);
        assertThat(tree.path("parts").path(0)).isEqualTo(json.readTree(json.writeValueAsString(BALANCE)));
        assertThat(tree.path("parts").path(1)).isEqualTo(json.readTree(json.writeValueAsString(LOWEST)));
        assertThat(tree.path("parts").path(1).has("parts")).isFalse();
    }

    @Test
    void nothingIsPrintedByToString() {
        Context context = new Context(SECRET, SECRET);
        CoachAskResponse both = CoachTemplate.compose(null, List.of(BALANCE, answer(SECRET, "AGENDA", "TODAY")));
        assertThat(both + "").isEqualTo("[redacted]");
        assertThat(both.parts() + "").isEqualTo("[[redacted], [redacted]]");
        assertThat(new CoachAskRequest(SECRET, SECRET, context, List.of(new Context("AGENDA", "TODAY"))) + "")
            .isEqualTo("[redacted]");
    }

    // ---------------------------------------------------------------- 요청의 history

    @Test
    void requestsWithoutHistoryStayValidAndLeaveTheContextToTheService() {
        Context unchecked = new Context(SECRET, SECRET);
        assertThat(new CoachAskRequest("질문", null, unchecked)).isEqualTo(new CoachAskRequest("질문", null, unchecked, null));
        assertThat(new CoachAskRequest("질문", null, null).history()).isEmpty();
        for (String body : List.of("{\"question\":\"질문\"}", "{\"question\":\"질문\",\"history\":null}",
            "{\"question\":\"질문\",\"history\":[]}")) {
            assertThat(json.readValue(body, CoachAskRequest.class)).isEqualTo(new CoachAskRequest("질문", null, null));
        }
    }

    @Test
    void historyKeepsUpToThreeKnownPairsInOrderAndNothingElse() {
        CoachAskRequest request = json.readValue("""
            {"question":"질문","linkId":null,"context":{"topic":"AGENDA","period":"TODAY"},"history":[
              {"topic":"LOW_ATTENDANCE","period":"LAST_MONTH","answer":"SECRET"},
              {"topic":"AGENDA","period":"NEXT_WEEK_MON"},{"topic":"UNKNOWN","period":"TODAY"}]}
            """, CoachAskRequest.class);
        assertThat(request.history()).containsExactly(new Context("LOW_ATTENDANCE", "LAST_MONTH"),
            new Context("AGENDA", "NEXT_WEEK_MON"), new Context("UNKNOWN", "TODAY"));
        assertThat(json.writeValueAsString(request)).doesNotContain("SECRET");

        List<Context> source = new ArrayList<>(List.of(new Context("AGENDA", "TODAY")));
        CoachAskRequest copied = new CoachAskRequest("질문", null, null, source);
        source.add(new Context(SECRET, SECRET));
        assertThat(copied.history()).containsExactly(new Context("AGENDA", "TODAY"));
    }

    @Test
    void aWrongHistoryIsRefusedWithAFixedMessage() {
        Context known = new Context("AGENDA", "TODAY");
        for (List<Context> history : List.of(List.of(known, known, known, known), Arrays.asList(known, null),
            List.of(known, new Context(SECRET, "TODAY")), List.of(new Context("AGENDA", SECRET)),
            List.of(new Context(null, "TODAY")), List.of(new Context("AGENDA", null)))) {
            assertThatThrownBy(() -> new CoachAskRequest("질문", null, null, history))
                .isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE))
                .hasMessageNotContaining("SECRET");
        }
    }

    /** 실제 컨트롤러와 오류 처리기를 지난다. 소문자, 순번, 공백을 아는 값으로 고쳐 읽지 않고 받은 값을 되돌려 주지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {AGENDA_TODAY + "," + AGENDA_TODAY + "," + AGENDA_TODAY + "," + AGENDA_TODAY, "null", "{}", "\"\"", "\"SECRET\"", "[]",
        "{\"topic\":\"SECRET\",\"period\":\"TODAY\"}", "{\"topic\":\"AGENDA\",\"period\":\"SECRET\"}",
        "{\"topic\":\"agenda\",\"period\":\"TODAY\"}", "{\"topic\":\"AGENDA \",\"period\":\"TODAY\"}",
        "{\"topic\":5,\"period\":0}", "{\"topic\":\"5\",\"period\":\"0\"}", "{\"topic\":\"\",\"period\":\"TODAY\"}",
        "{\"topic\":\"AGENDA\"}", "{\"topic\":[\"AGENDA\"],\"period\":\"TODAY\"}", "{\"topic\":true,\"period\":\"TODAY\"}",
        "{\"topic\":\"ATTENDANCE\",\"period\":\"THIS_WEEK_MON\"}", "{\"topic\":\"ROSTER_PLATEAU\",\"period\":\"NEXT_WEEK\"}"})
    void aWrongHistoryIsABadRequestThatEchoesNothing(String items) throws Exception {
        assertBadRequest("[" + items + "]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"SECRET\"", "5", "true", "{}", AGENDA_TODAY})
    void historyThatIsNotAListIsABadRequest(String history) throws Exception {
        assertBadRequest(history);
    }

    @Test
    void aValidHistoryReachesTheServiceAndTheLegacyResponseShapeIsReturned() throws Exception {
        CoachAskService service = mock(CoachAskService.class);
        when(service.ask(any(), any())).thenReturn(BALANCE);
        MockHttpServletResponse response = ask(service, "[" + AGENDA_TODAY + "]");
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json.readTree(response.getContentAsByteArray()).has("parts")).isFalse();
        ArgumentCaptor<CoachAskRequest> request = ArgumentCaptor.forClass(CoachAskRequest.class);
        verify(service).ask(any(), request.capture());
        assertThat(request.getValue()).isEqualTo(
            new CoachAskRequest("질문", null, null, List.of(new Context("AGENDA", "TODAY"))));
    }

    // ---------------------------------------------------------------- 확인

    private static CoachAskResponse answer(String text, String topic, String period) {
        return new CoachAskResponse(text, topic, period, "AI", List.of(), List.of(), List.of());
    }

    private static void assertRejected(List<CoachAskResponse> parts) {
        assertThatThrownBy(() -> CoachTemplate.compose("{1} {2}", parts)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("SECRET").hasNoCause();
    }

    private static void assertBadRequest(String history) throws Exception {
        CoachAskService service = mock(CoachAskService.class);
        MockHttpServletResponse response = ask(service, history);
        String text = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(400);
        assertThat(text).contains(ErrorCode.INVALID_INPUT_VALUE.getMessage()).doesNotContain("SECRET", "AGENDA", "history");
        verifyNoInteractions(service);
    }

    private static MockHttpServletResponse ask(CoachAskService service, String history) throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CoachAskController(service, mock(SecurityUtils.class)))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        return mvc.perform(post("/api/trainer/help/ask").contentType(MediaType.APPLICATION_JSON)
            .content("{\"question\":\"질문\",\"history\":" + history + "}")).andReturn().getResponse();
    }
}
