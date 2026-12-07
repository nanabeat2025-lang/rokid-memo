# Rokid Memo

MemoMind One의 **Memo+** 기능(상시 기록·하루 요약·기억 질문·맥락 힌트)을 Rokid Glasses에서 무료로 쓰기 위한 휴대폰 앱입니다.

## 구조

```
휴대폰 마이크 ─▶ sherpa-onnx 한국어 음성인식 (오프라인, 무료)
                    │
                    ▼
               기억 저장소 (휴대폰 안 SQLite)
                    │
        ┌───────────┼────────────┐
        ▼           ▼            ▼
   중간 메모     하루 요약     질문 답변 / 대화 힌트   ◀─ Groq 무료 LLM
                                 │
                                 ▼
             CXR-L (Hi Rokid 앱 경유) ─▶ Rokid Glasses HUD
```

- 안경에는 앱을 설치하지 않습니다. Hi Rokid 앱에서 안경이 연결돼 있으면 됩니다.
- 녹음 내용은 휴대폰 안에서 텍스트로 바뀌고, 요약·질문 때만 텍스트가 Groq로 전송됩니다(Groq는 입력을 학습에 쓰지 않음).

## 설치

1. [Releases](../../releases/latest)에서 `RokidMemo-*.apk`를 휴대폰으로 받아 설치합니다.
2. 앱에서 **음성인식 모델 받기**(약 160MB, Wi-Fi 권장).
3. [console.groq.com/keys](https://console.groq.com/keys)에서 무료 API 키를 받아 **설정**에 붙여넣고 저장.
4. **안경 연결** → Hi Rokid 권한 승인.
5. **기록 시작**.

## 사용법

| 기능 | 방법 |
|---|---|
| 상시 기록 | 기록 시작. HUD 오른쪽 위에 `● REC`가 계속 표시됩니다 |
| 기억 질문 | "메모야, 어제 김부장이 뭐라고 했지?" 라고 말하거나 앱에서 입력 |
| 하루 요약·분류 | 앱의 오늘/어제 버튼. 지난날은 3시간마다 자동 요약 |
| 맥락 힌트 | 대화 중 기본 3분 간격으로 도움이 될 한 줄을 HUD에 표시 |

## 주의

본인이 참여한 대화만 녹음하세요. 다른 사람들끼리의 대화를 녹음하면 통신비밀보호법 위반이 될 수 있습니다.

## 빌드

`main`에 푸시하면 GitHub Actions가 APK를 빌드해 Release로 올립니다.
사용 라이브러리: Rokid CXR-L 1.0.4, sherpa-onnx 2.0.3, 모델 `kangkyu/icefall-asr-ko-streaming-zipformer-174m`(Apache-2.0).
