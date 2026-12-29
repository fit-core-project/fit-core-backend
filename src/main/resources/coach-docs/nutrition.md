# 식단과 영양

형식과 고치는 방법은 저장소의 coach-docs.md 에 있다.

## 식단을 기록하고 수정하는 방법

<!--
id: nutrition-record
화면: app/nutrition/page.tsx > 오늘 식단 기록
화면: app/ai_quicklog/page.tsx
주제어: 식단
다른 주제: 운동
하는 일: 기록, 저장, 수정, 삭제
근거: fe:app/nutrition/page.tsx#직접 기록
근거: fe:app/my/nutrition/NutritionTab.tsx#기록 수정
근거: fe:docs/nutrition_feature_guideline.md#N1-7
근거: fe:docs/nutrition_feature_guideline.md#N2-4a
근거: be:src/main/java/com/fitcore/api/domain/nutrition/service/DietLogService.java#resolveKcal
근거: be:src/main/java/com/fitcore/api/domain/nutrition/request/DietLogUpdateRequest.java#foodName
근거: be:src/main/java/com/fitcore/api/domain/nutrition/controller/DietLogController.java#delete
-->

### 이용 조건

로그인한 본인 계정에만 기록돼요.

### 순서

1. 식단과 영양 화면에서 직접 기록을 눌러요. 문장이나 음성으로 적으려면 말로 기록을 눌러요.
2. 음식 이름과 칼로리를 적고 저장해요. 칼로리 대신 탄수화물, 단백질, 지방을 적어도 돼요.
3. 저장한 음식은 오늘 식단 기록에 끼니별로 모여요. 지난 날짜의 식단은 식단 캘린더에서 그 날짜를 눌러 추가해요.
4. 기록을 고치거나 삭제하려면 목록에서 그 음식을 눌러요.

### 알아 두세요

칼로리와 탄수화물, 단백질, 지방을 모두 비우면 저장되지 않아요.
저장한 기록의 날짜는 바꿀 수 없어요. 날짜가 틀렸으면 삭제하고 다시 기록해야 해요.
음식 하나에 칼로리는 5,000kcal, 탄수화물, 단백질, 지방은 각각 1,000g까지예요.

## 식단 칼로리가 계산되는 방법

<!--
id: nutrition-calories
화면: app/nutrition/page.tsx > 오늘 식단 기록
주제어: 칼로리
다른 주제: 운동
하는 일: 계산
근거: fe:app/my/nutrition/NutritionTab.tsx#SourceTag
근거: fe:utils/quicklogDraft.ts#applyDraftEdit
근거: fe:docs/nutrition_feature_guideline.md#1-4. kcal 계산 정책
근거: be:src/main/java/com/fitcore/api/domain/nutrition/service/DietLogService.java#resolveKcal
-->

### 이용 조건

식단에 음식이 기록되어 있어야 해요.

### 순서

1. 식단과 영양 화면의 오늘 식단 기록에서 음식 이름 옆의 표시를 봐요.
2. 식품 DB 표시가 있으면 식품 자료에서 찾은 칼로리예요.
3. AI 추정 표시가 있으면 추정한 탄수화물, 단백질, 지방으로 계산한 칼로리예요.
4. 직접 입력 표시가 있으면 적은 칼로리 그대로예요. 칼로리를 비워 두면 탄수화물, 단백질, 지방으로 계산해요.

### 알아 두세요

탄수화물과 단백질은 1g에 4kcal, 지방은 1g에 9kcal로 계산해요.
AI 추정은 실제 음식과 다를 수 있어요.
말로 기록한 음식을 저장 전에 고치면 직접 입력으로 바뀌어요.

## 오늘 영양과 식단 캘린더를 확인하는 방법

<!--
id: nutrition-overview
화면: app/nutrition/page.tsx > 오늘 영양
주제어: 식단, 영양, 칼로리, 탄수화물, 단백질, 지방
다른 주제: 운동
하는 일: 확인
근거: fe:app/nutrition/page.tsx#오늘 영양
근거: fe:app/nutrition/page.tsx#이번 주 칼로리
근거: fe:app/nutrition/page.tsx#식단 캘린더
근거: fe:docs/nutrition_feature_guideline.md#N2-3/N2-4/N2-6 확정 구성
근거: be:src/main/java/com/fitcore/api/domain/nutrition/service/DietLogService.java#getSummary
근거: be:src/main/java/com/fitcore/api/domain/nutrition/service/DietLogService.java#getDailyAggregation
-->

### 이용 조건

로그인한 본인의 식단만 볼 수 있어요. 목표와 비교하려면 목표 칼로리를 정해 두어야 해요.

### 순서

1. 식단과 영양 화면의 오늘 영양에서 칼로리와 탄수화물, 단백질, 지방 합계를 확인해요.
2. 이번 주 칼로리에서 이번 주에 기록한 칼로리와 오늘까지의 목표를 비교해요.
3. 오늘 식단 기록에서 저장한 음식을 끼니별로 확인해요.
4. 식단 캘린더에서 날짜를 누르면 지난 날짜의 식단도 볼 수 있어요.

### 알아 두세요

기록한 음식만 더한 값이라 실제로 먹은 전체 양과 다를 수 있어요.
목록을 불러오지 못했으면 다시 불러오기를 눌러요.

## 영양 목표를 정하는 방법

<!--
id: nutrition-targets
화면: app/nutrition/page.tsx > 목표 수정
주제어: 영양+목표, 칼로리+목표, 탄수화물+목표, 단백질+목표, 지방+목표, 당류+목표, 나트륨+목표, 식이섬유+목표, 식단+목표
다른 주제: 운동
하는 일: 설정, 수정, 저장
근거: fe:app/nutrition/page.tsx#목표 정하기
근거: fe:docs/nutrition_feature_guideline.md#N1-9
근거: fe:docs/nutrition_feature_guideline.md#N2-5
근거: be:src/main/java/com/fitcore/api/domain/nutrition/service/NutritionTargetService.java#validateMinMax
근거: be:src/main/java/com/fitcore/api/domain/nutrition/request/NutritionTargetRequest.java#kcalGoal
-->

### 이용 조건

로그인한 본인의 목표만 정할 수 있어요.

### 순서

1. 식단과 영양 화면에서 목표 수정을 눌러요. 목표 칼로리가 아직 없으면 목표 정하기를 눌러도 돼요.
2. 목표 칼로리와 탄수화물, 단백질, 지방의 최소와 최대를 적어요.
3. 당류와 나트륨은 상한을, 식이섬유는 하한을 정할 수 있어요.
4. 저장한 뒤 식단과 영양 화면에서 섭취량과 목표를 비교해요.

### 알아 두세요

최소가 최대보다 크면 저장되지 않아요.
목표 칼로리는 10,000kcal까지 적을 수 있어요.
어떤 숫자가 알맞은지는 이 도우미가 정해 주지 않아요.
