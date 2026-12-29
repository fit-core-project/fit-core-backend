# 무게와 체중

형식과 고치는 방법은 저장소의 coach-docs.md 에 있다.

## 루틴 추천 무게에 운동 기록이 반영되는 방법

<!--
id: weight-next
화면: app/ai_routine/page.tsx
주제어: 추천+무게, 루틴+무게
다른 주제: 식단, 영양제, 체중
하는 일: 반영, 추천, 설정
근거: be:weight-actuals.md#Load is only an actual weight with actual reps
근거: be:weight-actuals.md#Pain reported today: blocked
근거: be:src/main/java/com/fitcore/api/domain/routine/service/RoutineService.java#overrideWeights
근거: be:src/main/java/com/fitcore/api/domain/weight/recommend/WeightRecommendationService.java#NO_HISTORY
근거: be:src/main/java/com/fitcore/api/domain/weight/history/ActualSet.java#boolean load()
근거: be:src/main/java/com/fitcore/api/domain/weight/history/ActualFacts.java#painToday
-->

### 이용 조건

그 운동을 실제로 한 무게와 횟수까지 남긴 기록이 있어야 해요.

### 순서

1. 운동할 때 추천과 다르게 했으면 실제로 한 무게와 횟수를 기록해요.
2. 루틴을 새로 받으면 본인의 최근 운동 기록으로 본 세트의 추천 무게를 정해요.
3. 추천 무게가 비어 있으면 근거로 쓸 기록이 없거나 확인이 더 필요한 경우예요.

### 알아 두세요

추천 무게는 AI가 아니라 저장된 기록으로 정해요.
준비 세트의 무게는 근거로 쓰지 않아요.
추천만 받고 실제 무게와 횟수를 남기지 않았으면 다음 추천에 반영되지 않아요.
오늘 통증이 있다고 남긴 운동은 무게를 추천하지 않아요.

## 코치 도우미에서 회원 체중 변화를 확인하는 방법

<!--
id: body-trend
화면: app/trainer/help/page.tsx
주제어: 체중, 체성분, 골격근량, 체지방률
다른 주제: 운동, 식단
하는 일: 확인
필요한 안내: shared-records
근거: be:src/main/java/com/fitcore/api/domain/trainer/inquiry/CoachIntent.java#최근 3개월 체중 변화 알려줘
근거: be:src/main/java/com/fitcore/api/domain/trainer/inquiry/CoachHealthTools.java#bodyChange
근거: be:src/main/java/com/fitcore/api/domain/trainer/inquiry/CoachHealthTools.java#BODY_DAYS
근거: be:src/main/java/com/fitcore/api/domain/trainer/inquiry/CoachMetricGrantService.java#GRANT_DAYS
-->

### 이용 조건

연결된 회원이 민감정보 공유에 동의하고, 체성분 추세를 볼 수 있게 따로 허용해야 해요.

### 순서

1. 코치 도우미 화면에서 담당 회원을 골라요.
2. 질문에 '최근 3개월 체중 변화 알려줘'라고 적고 질문하기를 눌러요.
3. 체중, 골격근량, 체지방률마다 첫 측정과 마지막 측정의 차이를 확인해요.

### 알아 두세요

최근 90일 안에 측정한 날짜가 있는 기록만 비교해요.
회원이 허용한 때부터 30일이 지나면 다시 허용해야 볼 수 있어요.
같은 지표를 이틀 이상 측정한 기록이 없으면 변화를 계산하지 않아요.
원인이나 좋고 나쁨은 판단하지 않아요.
볼 수 없다고 나와도 기록이 없다는 뜻은 아니에요.
