# 말로 식단 기록

형식과 고치는 방법은 저장소의 coach-docs.md 에 있다.

## 말로 식단을 기록하고 저장하는 방법

<!--
id: quicklog-save
화면: app/ai_quicklog/page.tsx > 저장 전 확인
화면: app/nutrition/page.tsx > 오늘 식단 기록
주제어: 식단, 퀵로그, 음성+기록, 음성+저장
다른 주제: 운동
하는 일: 기록, 저장, 수정
근거: fe:app/nutrition/page.tsx#말로 기록
근거: fe:app/ai_quicklog/page.tsx#handleSaveLog
근거: fe:app/ai_quicklog/page.tsx#voiceAllowed
근거: fe:utils/quicklogDraft.ts#quicklogSaveLabel
근거: fe:docs/nutrition_feature_guideline.md#N1-3
근거: be:src/main/java/com/fitcore/api/domain/nutrition/service/DietLogService.java#saveBatch
근거: be:src/main/java/com/fitcore/api/domain/trainer/paid/PaidAiFeature.java#DIET
근거: be:src/main/java/com/fitcore/api/domain/trainer/paid/PaidAiFeature.java#IMAGE
근거: be:src/main/java/com/fitcore/api/domain/trainer/paid/PaidAiRoute.java#STT
-->

### 이용 조건

오늘 쓸 수 있는 AI 식단 횟수가 남아 있어야 해요. 하루 10번까지예요.
음성으로 입력하면 AI 운동 횟수도 1번씩 써요.

### 순서

1. 식단과 영양 화면에서 말로 기록을 눌러요.
2. 먹은 음식을 끼니, 양과 함께 문장으로 적고 보내요. 마이크 단추를 눌러 말하면 글자로 바뀌어요.
3. 저장 전 확인에서 날짜와 끼니를 고르고, 음식을 눌러 이름과 양, 영양 정보를 고쳐요.
4. 식단 저장을 눌러요. 지난 날짜를 고르면 단추에 그 날짜가 나와요.
5. 저장한 식단은 식단과 영양 화면에서 확인해요.

### 알아 두세요

문장을 보낸 것만으로는 저장되지 않아요. 식단 저장까지 눌러야 해요.
오늘 이후 날짜로는 저장할 수 없어요.
사진은 받지 않아요.
운동은 이 화면에서 저장하지 않아요.

## 식단 저장이 안 될 때 해결하는 방법

<!--
id: quicklog-trouble
화면: app/ai_quicklog/page.tsx > 저장 전 확인
주제어: 식단, 퀵로그, 음성+저장
다른 주제: 운동
하는 일: 저장, 해결
근거: fe:app/ai_quicklog/page.tsx#영양 정보 없음
근거: fe:app/ai_quicklog/page.tsx#값이 너무 커요
근거: fe:utils/quicklogDraft.ts#DIET_LIMITS
근거: fe:docs/nutrition_feature_guideline.md#N2-4b
근거: be:src/main/java/com/fitcore/api/domain/nutrition/request/DietLogRequest.java#kcal
근거: be:src/main/java/com/fitcore/api/domain/nutrition/service/DietLogService.java#resolveKcal
-->

### 이용 조건

말로 식단 기록 화면의 저장 전 확인에 음식이 나와 있어야 해요.

### 순서

1. 날짜가 오늘이나 지난 날짜인지 확인해요.
2. 음식에 영양 정보 없음이 보이면 눌러서 칼로리나 탄수화물, 단백질, 지방을 적어요.
3. 값이 너무 커요가 보이면 눌러서 고쳐요. 음식 하나에 칼로리는 5,000kcal, 탄수화물, 단백질, 지방은 각각 1,000g, 양은 5,000g까지예요.
4. 저장할 음식이 없어요가 보이면 음식 이름을 더 구체적으로 적어 다시 보내요.
5. 고친 뒤 식단 저장을 다시 눌러요. 저장하지 못했다고 나오면 잠시 뒤에 다시 눌러요.

### 알아 두세요

영양 정보가 없는 음식은 저장에서 빠지고 나머지만 저장돼요.
저장할 수 있는 음식이 하나도 없거나 날짜가 맞지 않으면 저장 단추를 누를 수 없어요.
