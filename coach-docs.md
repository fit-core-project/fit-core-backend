# 코치 도우미의 기능 설명 (coach-docs)

`CoachHelpTools` 는 트레이너 안내(`CoachGuides`)에서 먼저 찾고, 없을 때만 `src/main/resources/coach-docs/*.md` 의 절에서 찾는다.
절은 원본을 그대로 옮긴 것이 아니라, 원본과 코드를 대조해 사용자에게 보일 말로 다시 쓴 것이다. 모델과 네트워크를 쓰지 않는다.

## 원본과 절

프런트 원본은 이 저장소에 없다. 기준은 프런트 커밋 `80c02b3af356756d80fc54352a3a74d58218abcc` 이다.

| 파일 | 절 | 원본 |
| --- | --- | --- |
| `nutrition.md` | `nutrition-record`, `nutrition-calories`, `nutrition-overview`, `nutrition-targets` | FE `app/nutrition/page.tsx`, `app/my/nutrition/NutritionTab.tsx`, `utils/quicklogDraft.ts`, `docs/nutrition_feature_guideline.md` / BE `domain/nutrition` |
| `quicklog.md` | `quicklog-save`, `quicklog-trouble` | FE `app/ai_quicklog/page.tsx`, `utils/quicklogDraft.ts`, `docs/nutrition_feature_guideline.md` / BE `domain/nutrition`, `trainer/paid` |
| `supplement.md` | `supplement-ask` | FE `app/ai_supplement/page.tsx` / BE `AiController`, `trainer/paid` |
| `body-weight.md` | `weight-next`, `body-trend` | BE `weight-actuals.md`, `domain/weight`, `trainer/inquiry` |

원본 문서와 코드가 다르면 코드를 따른다. FE `docs/quicklog_save_integration_analysis.md` 는 저장 기능을 만들기 전의 분석이라
지금 코드와 맞지 않는다. 근거로 쓰지 않는다.

확인하지 못해 뺀 것: 체중을 기록하는 화면, 추천 무게가 보이는 자리, 회원이 체성분 추세를 허용하는 화면(원본을 받지 못함), 사진으로
식단 기록(서버가 받지 않음). 영양제 추천이나 복용법 같은 조언은 넣지 않는다.

## 절의 형식

`## 제목` 아래 주석에 다음을 적고 `### 이용 조건`, `### 순서`, `### 알아 두세요` 를 모두 쓴다. 틀리면 서버와 테스트가 멈춘다.

- `화면`: 원본 화면 파일. ` > 구역 이름` 을 붙일 수 있다. 주소와 화면 이름은 `CoachDocs.Screen` 에서만 나온다. 문서에 주소를 쓰지 않는다.
- `주제어`: 쉼표로 나눈 것 가운데 하나가 질문에 있어야 한다. `영양+목표` 는 둘 다 있어야 한다.
- `다른 주제`: 이 말이 있으면 다른 기능에 대한 질문이다.
- `하는 일`: 방법을 알려 주는 일. 쓸 수 있는 말은 `CoachDocSearch.ACTIONS` 에 있다.
- `필요한 안내`: 함께 켜져 있어야 하는 `CoachGuide` id. 기능 플래그를 따로 적지 않고 그 안내를 따른다.
- `근거`: `fe:원본 경로#위치` 또는 `be:저장소 경로#파일 안의 글자`. 답에는 나가지 않는다.

## 다른 낱말로 물은 질문

두 곳에서 모두 찾지 못하면 `CoachAskService.guide()` 가 `CoachDocsQuery` 로 같은 뜻인 안내의 제목을 정해 한 번 더 묻는다. 답과 출처는
이때도 안내와 절에서만 나온다. 질문의 말을 모두 알고 맞는 안내가 하나뿐일 때만 정하므로, 낱말을 더할 때는 질문 하나에 맞추지 말고 뜻
(`Term`)에 더하고 `CoachDocsQueryTest` 에 바꾸면 안 되는 질문도 함께 더한다. 제목을 고치면 `CoachDocsQuery` 의 제목도 고친다.

## 고치는 순서

1. 프런트의 새 커밋에서 위 원본을 저장소 밖이나 `reference/` 에 받는다. `reference/` 는 커밋하지 않는다.
2. 절마다 `근거` 의 위치를 찾아 문장과 비교한다. 프런트 근거는 테스트가 확인하지 못하므로 직접 본다.
3. 절을 고치고 위의 커밋 값을 바꾼다. 화면이 늘면 `CoachDocs.Screen` 에, 파일이 늘면 `CoachDocs.FILES` 에 더한다.
4. 새 절은 `CoachDocsTest` 에 찾아야 할 질문과 찾지 말아야 할 질문을 함께 더한다.
5. `./gradlew --offline --max-workers=1 test --tests "*CoachDocs*Test" --tests "*CoachHelpToolsTest"`
