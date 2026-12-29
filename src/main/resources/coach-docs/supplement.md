# 영양제 코치

형식과 고치는 방법은 저장소의 coach-docs.md 에 있다.

## 영양제 코치에게 질문하는 방법

<!--
id: supplement-ask
화면: app/ai_supplement/page.tsx
주제어: 영양제
하는 일: 질문
근거: fe:app/ai_supplement/page.tsx#영양제 조합·복용 시간·부작용을 물어보세요
근거: fe:app/ai_supplement/page.tsx#근거 보기
근거: fe:app/ai_supplement/page.tsx#startNewChat
근거: be:src/main/java/com/fitcore/api/domain/ai/controller/AiController.java#supplementChat
근거: be:src/main/java/com/fitcore/api/domain/trainer/paid/PaidAiFeature.java#SUPPLEMENT
근거: be:src/main/java/com/fitcore/api/domain/trainer/paid/PaidAiRoute.java#STT
-->

### 이용 조건

오늘 쓸 수 있는 AI 영양제 횟수가 남아 있어야 해요. 하루 10번까지예요.
음성으로 입력하면 AI 운동 횟수도 1번씩 써요.

### 순서

1. 영양제 코치 화면에서 영양제 조합, 복용 시간, 부작용 가운데 궁금한 내용을 적고 보내요. 마이크 단추를 눌러 말해도 돼요.
2. 답에 주의사항이 있으면 함께 읽고, 근거 보기를 눌러 참고한 자료를 확인해요.
3. 답을 받지 못하고 다시 보내기가 보이면 눌러요.
4. 다른 내용을 물으려면 새 대화를 눌러요. 이전 대화는 화면에서 지워져요.

### 알아 두세요

영양제 코치의 답은 참고용이에요.
먹기 시작하거나 바꾸거나 약과 함께 먹는 일은 의사나 약사에게 확인해야 해요.
코치 도우미는 영양제를 추천하거나 먹어도 되는지 판단하지 않아요.
