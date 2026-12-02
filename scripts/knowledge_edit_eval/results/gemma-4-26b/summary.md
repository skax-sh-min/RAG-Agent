# 6c 사전 평가 — gemma-4-26b

모델 `.\gemma-4-26B-A4B-it-QAT-Q4_0.gguf` · 서버 http://127.0.0.1:1234/v1 · 리랭커 http://127.0.0.1:28095 · 생각 끔 · 온도 0.2

**해석** 29건: 유형 29 (100.0%) · 대상까지 27 (93.1%) · 거절 2 · 호출당 7275 ms

## ① 지시 해석

| 사례 | 기대 | 모델 | 유형 | 대상 | 비고 |
|---|---|---|---|---|---|
| dep-callBatchNow | deprecate callBatchNow | deprecate callBatchNow / 대안 callBatchAfterCommit | O | O |  |
| dep-reserveCallTimerService | deprecate reserveCallTimerService | deprecate reserveCallTimerService | O | O |  |
| dep-OldFileDailyCleaner | deprecate OldFileDailyCleaner | deprecate OldFileDailyCleaner | O | O |  |
| dep-CaseIgnoreHashMap | deprecate CaseIgnoreHashMap | deprecate CaseIgnoreHashMap / 대안 HashMap | O | O |  |
| dep-PaddableDataOutputStream | deprecate PaddableDataOutputStream | deprecate PaddableDataOutputStream | O | O |  |
| dep-FUAttcFileMng | deprecate FUAttcFileMng | deprecate FUAttcFileMng / 대안 FUFileMng | O | O |  |
| rm-isSingleJvmBatch | remove isSingleJvmBatch | remove isSingleJvmBatch | O | O |  |
| rm-waitForAllReceiveEnd | remove waitForAllReceiveEnd | remove waitForAllReceiveEnd | O | O |  |
| rm-readLines | remove readLines | remove readLines 메서드 | O | X |  |
| rm-callAsyncServiceAfterCommit | remove callAsyncServiceAfterCommit | remove callAsyncServiceAfterCommit | O | O |  |
| rm-addErrorCountAmount | remove addErrorCountAmount | remove addErrorCountAmount | O | O |  |
| rm-closeQuietly | remove closeQuietly | remove closeQuietly | O | O |  |
| note-getJobExecutionId | add_note getJobExecutionId | add_note getJobExecutionId / 같은 Job 을 재실행하면 실행 ID 가 새로 발급된다 | O | O |  |
| note-CSVFileOption | add_note CSVFileOption | add_note CSVFileOption / 인코딩을 지정하지 않으면 서버 기본 인코딩이 쓰인다 | O | O |  |
| note-dbSelectMulti | add_note dbSelectMulti | add_note dbSelectMulti / 조회 건수가 많으면 메모리가 부족해질 수 있다 | O | O |  |
| note-copyFile | add_note copyFile | add_note copyFile / '대상 파일이 이미 있으면 덮어쓴다' | O | O |  |
| note-cancelCallTimerService | add_note cancelCallTimerService | add_note cancelCallTimerService / 취소에 실패하면 false 를 돌려주므로 반드시 결과를 확인해야 한다 | O | O |  |
| note-sendDummyReturnNow | add_note sendDummyReturnNow | add_note sendDummyReturnNow / '비동기 요청 거래에서만 호출해야 한다' | O | O |  |
| rev-dbSelectSingleLockRetry | revise dbSelectSingleLockRetry | revise dbSelectSingleLockRetry / 1초 | O | O |  |
| rev-sendErrorResponseOnFail | revise sendErrorResponseOnFail | revise sendDummyReturnNow 의 sendErrorResponseOnFail / false | O | X |  |
| rev-getSharedQueue | revise getSharedQueue | revise getSharedQueue / 30초 | O | O |  |
| rev-NEXCORE_RUNTIME_MODE | revise NEXCORE_RUNTIME_MODE | revise NEXCORE_RUNTIME_MODE / 'D' | O | O |  |
| rev-callAsyncServiceNow | revise callAsyncServiceNow | revise callAsyncServiceNow / 기동 거래가 에러로 끝나면 수동 거래를 실행하지 않는다 | O | O |  |
| rev-BaseRuntimeException | revise BaseRuntimeException | revise BaseRuntimeException / 업무 예외의 부모 클래스다 | O | O |  |
| int-replace-1 | replace Job Mind | replace Job Mind → 배치 스케줄러 | O | O |  |
| int-replace-2 | replace MCI | replace MCI → 채널통합 | O | O |  |
| int-replace-3 | replace NEXCORE 9.0 | replace NEXCORE 9.0 → NEXCORE 10 | O | O |  |
| int-unclear-1 | unclear  | unclear  | O | O | 수정 유형을 정하지 못했습니다 — 화면에서 유형과 대상을 직접 고르세요 |
| int-unclear-2 | unclear  | unclear  | O | O | 수정 유형을 정하지 못했습니다 — 화면에서 유형과 대상을 직접 고르세요 |

## ②③ 대상 판정과 가드

| 사례 | 정답 D | 판정 D | 맞음 | recall | precision | 대상 | 수정안 | 바꿀 곳 없음 | 버림(가드 등) |
|---|---|---|---|---|---|---|---|---|---|
| dep-callBatchNow | 2 | 3 | 2 | 1.00 | 0.67 | 6 | 6 | 0 | 0 |
| dep-reserveCallTimerService | 4 | 3 | 3 | 0.75 | 1.00 | 4 | 4 | 0 | 0 |
| dep-OldFileDailyCleaner | 1 | 1 | 1 | 1.00 | 1.00 | 7 | 7 | 0 | 0 |
| dep-CaseIgnoreHashMap | 1 | 1 | 1 | 1.00 | 1.00 | 6 | 6 | 0 | 0 |
| dep-PaddableDataOutputStream | 1 | 1 | 1 | 1.00 | 1.00 | 6 | 6 | 0 | 0 |
| dep-FUAttcFileMng | 4 | 2 | 2 | 0.50 | 1.00 | 3 | 3 | 0 | 0 |
| rm-isSingleJvmBatch | 1 | 6 | 1 | 1.00 | 0.17 | 6 | 2 | 0 | 4 |
| rm-waitForAllReceiveEnd | 3 | 4 | 2 | 0.67 | 0.50 | 4 | 2 | 0 | 2 |
| rm-readLines | 5 | 5 | 5 | 1.00 | 1.00 | 7 | 4 | 0 | 3 |
| rm-callAsyncServiceAfterCommit | 2 | 1 | 1 | 0.50 | 1.00 | 3 | 2 | 0 | 1 |
| rm-addErrorCountAmount | 3 | 4 | 3 | 1.00 | 0.75 | 5 | 2 | 0 | 3 |
| rm-closeQuietly | 6 | 6 | 6 | 1.00 | 1.00 | 7 | 6 | 0 | 1 |
| note-getJobExecutionId | 1 | 0 | 0 | 0.00 | - | 1 | 1 | 0 | 0 |
| note-CSVFileOption | 1 | 1 | 1 | 1.00 | 1.00 | 1 | 1 | 0 | 0 |
| note-dbSelectMulti | 2 | 3 | 2 | 1.00 | 0.67 | 1 | 1 | 0 | 0 |
| note-copyFile | 4 | 4 | 4 | 1.00 | 1.00 | 1 | 1 | 0 | 0 |
| note-cancelCallTimerService | 3 | 5 | 2 | 0.67 | 0.40 | 1 | 1 | 0 | 0 |
| note-sendDummyReturnNow | 4 | 5 | 4 | 1.00 | 0.80 | 1 | 1 | 0 | 0 |
| rev-dbSelectSingleLockRetry | 6 | 7 | 6 | 1.00 | 0.86 | 7 | 0 | 1 | 6 |
| rev-sendErrorResponseOnFail | 2 | 2 | 2 | 1.00 | 1.00 | 2 | 0 | 0 | 2 |
| rev-getSharedQueue | 2 | 5 | 1 | 0.50 | 0.20 | 6 | 0 | 0 | 6 |
| rev-NEXCORE_RUNTIME_MODE | 1 | 1 | 1 | 1.00 | 1.00 | 1 | 0 | 0 | 1 |
| rev-callAsyncServiceNow | 4 | 4 | 4 | 1.00 | 1.00 | 5 | 0 | 1 | 4 |
| rev-BaseRuntimeException | 1 | 0 | 0 | 0.00 | - | 0 | 0 | 0 | 0 |

**판정**: 정답 설명함 64 · 판정 설명함 74 · 맞음 55 → recall 0.86 · precision 0.74 (애매 라벨 제외)
**가드**: 대상 91 → 수정안 56 · 바꿀 곳 없음 2 · 버림 33 → 통과율(바꿀 곳 없음 제외) 0.63 · 다듬은 문장 대체 4
**지연**: 판정 210회 평균 12708 ms · 편집/다듬기 91회 평균 17010 ms

## 유형별

| 유형 | 해석 유형 | 해석 대상 | recall | precision | 가드 통과 | 자동 점검 통과 |
|---|---|---|---|---|---|---|
| deprecate | 6/6 | 6/6 | 0.77 | 0.91 | 1.00 | 1.00 |
| remove | 6/6 | 5/6 | 0.90 | 0.69 | 0.56 | 0.89 |
| add_note | 6/6 | 6/6 | 0.87 | 0.72 | 1.00 | 1.00 |
| revise | 6/6 | 5/6 | 0.88 | 0.74 | 0.00 | - |
| replace | 3/3 | 3/3 | - | - | - | - |
| unclear | 2/2 | 2/2 | - | - | - | - |

## 판정이 정답과 다른 청크

- dep-callBatchNow 7bb201a3 정답 M · 판정 describes (54. PUFwkTest — 온디맨드·대량입출력)
- dep-reserveCallTimerService 46df9dd6 정답 D · 판정 mentions (온라인 서비스 개발)
- dep-FUAttcFileMng 8063d6fd 정답 D · 판정 mentions (4. FUAttcFileMng.fmFileInqSingle — 파일조회-단건)
- dep-FUAttcFileMng f10e3358 정답 D · 판정 mentions (6. FUAttcFileMng.fmFileDel — 파일삭제)
- rm-isSingleJvmBatch 97959659 정답 M · 판정 describes (유형1 – 반복 데이터 메모리 캐시 이용)
- rm-isSingleJvmBatch 1332a6bf 정답 M · 판정 describes (유형1 – 반복 데이터 메모리 캐시 사용)
- rm-isSingleJvmBatch 4fe326c5 정답 M · 판정 describes (유형1 – 반복 데이터 메모리 캐시 사용)
- rm-isSingleJvmBatch 51689137 정답 M · 판정 describes (유형1 – 반복 데이터 메모리 캐시 사용)
- rm-isSingleJvmBatch ec2578fb 정답 M · 판정 describes (유형2 – 건건이 select 하지 않고 전체를 bulk 로 조회)
- rm-waitForAllReceiveEnd fdeb839d 정답 M · 판정 describes (7.11.3.2 단일큐 예제 - Reader)
- rm-waitForAllReceiveEnd 301a3841 정답 M · 판정 describes (7.11.3.5 멀티큐 예제 - Reader)
- rm-waitForAllReceiveEnd 2fae6c21 정답 D · 판정 mentions (4. AutoCommitRecordHandler / AbsRecordHandler / SharedQueue 옵션)
- rm-callAsyncServiceAfterCommit 9549695b 정답 D · 판정 mentions (온라인 서비스 개발)
- rm-addErrorCountAmount 931b66f3 정답 M · 판정 describes (10. BEDU2002 — File → DB (고정길이 + 에러재처리))
- note-getJobExecutionId 0bdaa7e5 정답 D · 판정 mentions (6.1.5 IBatchContext)
- note-dbSelectMulti 39e1aa81 정답 M · 판정 describes (16. BEDU4001 — 공유 FM + 배치 SELECT)
- note-cancelCallTimerService 6f9db640 정답 M · 판정 describes (온라인 서비스 개발)
- note-cancelCallTimerService 86fe0e0c 정답 D · 판정 mentions (3.4.9 연동거래)
- note-cancelCallTimerService 69980cfa 정답 M · 판정 describes (3.4.9.6 지연 비동기 연동거래)
- note-cancelCallTimerService b21d0272 정답 M · 판정 describes (3.9.8 비동기 응답 예제)
- note-sendDummyReturnNow b21d0272 정답 M · 판정 describes (3.9.8 비동기 응답 예제)
- rev-dbSelectSingleLockRetry debf28d7 정답 M · 판정 describes (9. DUNJFC_EVENT_LOG_00 — 이벤트 로그 DU)
- rev-getSharedQueue de40151d 정답 M · 판정 describes (7.11.3.3 단일큐 예제 – Processor)
- rev-getSharedQueue ae4fd27e 정답 M · 판정 describes (7.11.3.6 멀티큐 예제 – Processor)
- rev-getSharedQueue 2fae6c21 정답 D · 판정 mentions (4. AutoCommitRecordHandler / AbsRecordHandler / SharedQueue 옵션)
- rev-getSharedQueue 92833882 정답 M · 판정 describes (21. BEDU5002 — 병렬 SharedQueue Processor (단일 큐))
- rev-getSharedQueue 26e13ad2 정답 M · 판정 describes (23. BEDU5004 — 병렬 SharedQueue Processor (멀티 큐))
- rev-BaseRuntimeException b8d63f5b 정답 D · 판정 mentions (3.5 예외 및 메시지 처리)

## 대상이었지만 수정안이 되지 않은 청크

- rm-isSingleJvmBatch 4fe326c5 [정답 M] 가드 위반 — 끝 인용이 여러 곳에 있다: }
- rm-isSingleJvmBatch ec2578fb [정답 M] 가드 위반 — 대상(isSingleJvmBatch)과 관련된 구간이 아니다 — 인용에도 그 섹션 제목에도 대상이 없다 · 끝 인용이 여러 곳에 있다: }
- rm-isSingleJvmBatch 1332a6bf [정답 M] 가드 위반 — 끝 인용이 여러 곳에 있다: }
- rm-isSingleJvmBatch 04c3b3d8 [정답 D] 청크 전체 삭제를 제안했지만 청크의 본문이 전부 대상 섹션 안에 있지 않다
- rm-waitForAllReceiveEnd 301a3841 [정답 M] 가드 위반 — 대상(waitForAllReceiveEnd)과 관련된 구간이 아니다 — 인용에도 그 섹션 제목에도 대상이 없다 · 코드 펜스가 깨졌다
- rm-waitForAllReceiveEnd fdeb839d [정답 M] 가드 위반 — 코드 펜스가 깨졌다
- rm-readLines 1115e67f [정답 A] 가드 위반 — 인용이 여러 곳에 있다: ### 26.44 메서드: `readLines(java.io.File,j… · 인용이 여러 곳에 있다: ### 26.44 메서드: `readLines(java.io.File,j…
- rm-readLines c950b511 [정답 A] 청크 전체 삭제를 제안했지만 청크의 본문이 전부 대상 섹션 안에 있지 않다
- rm-readLines c42d7394 [정답 D] 가드 위반 — 다른 작업과 구간이 겹친다 · 다른 작업과 구간이 겹친다
- rm-callAsyncServiceAfterCommit f98c4db6 [정답 A] 가드 위반 — 인용이 여러 곳에 있다: ### 6.9 메서드: `callAsyncServiceAfterCommi… · 인용이 여러 곳에 있다: ### 6.9 메서드: `callAsyncServiceAfterCommi…
- rm-addErrorCountAmount 6e858da9 [정답 D] 가드 위반 — 끝 인용을 원문에서 찾지 못했다: \| 에러 발생하여 별도 처리한 건수, 금액 정보를 이 API를 사용하여 …
- rm-addErrorCountAmount 5b1ab2f4 [정답 D] 가드 위반 — 인용이 여러 곳에 있다: 에러 건수와 금액을 증가시킨다.
- rm-addErrorCountAmount a5f2e166 [정답 A] 가드 위반 — 인용이 여러 곳에 있다: ```java
- rm-closeQuietly a1390050 [정답 A] 가드 위반 — 인용이 여러 곳에 있다: ### 32.2 메서드: `closeQuietly(java.io.Read… · 인용이 여러 곳에 있다: ### 32.2 메서드: `closeQuietly(java.io.Read…
- rev-dbSelectSingleLockRetry bd5a9e46 [정답 D] 편집 응답을 읽지 못했다
- rev-dbSelectSingleLockRetry 503fa0e6 [정답 D] 편집 응답을 읽지 못했다
- rev-dbSelectSingleLockRetry 02734e5d [정답 D] 편집 응답을 읽지 못했다
- rev-dbSelectSingleLockRetry debf28d7 [정답 M] 편집 응답을 읽지 못했다
- rev-dbSelectSingleLockRetry 500b1092 [정답 D] 편집 응답을 읽지 못했다
- rev-dbSelectSingleLockRetry aadffed5 [정답 D] 편집 응답을 읽지 못했다
- rev-dbSelectSingleLockRetry 38628c35 [정답 D] 모델이 바꿀 곳이 없다고 판단했다 (지시사항에 해당하는 dbSelectSingleLockRetry의 재시도 간격에 대한 설명이 원문에 포함되어 있지 않습니다.)
- rev-sendErrorResponseOnFail 615b7ce8 [정답 D] 편집 응답을 읽지 못했다
- rev-sendErrorResponseOnFail d006ef6b [정답 D] 편집 응답을 읽지 못했다
- rev-getSharedQueue 9668db79 [정답 D] 편집 응답을 읽지 못했다
- rev-getSharedQueue 92833882 [정답 M] 편집 응답을 읽지 못했다
- rev-getSharedQueue de40151d [정답 M] 편집 응답을 읽지 못했다
- rev-getSharedQueue ae4fd27e [정답 M] 편집 응답을 읽지 못했다
- rev-getSharedQueue 26e13ad2 [정답 M] 편집 응답을 읽지 못했다
- rev-getSharedQueue 13f0dd3d [정답 A] 편집 응답을 읽지 못했다
- rev-NEXCORE_RUNTIME_MODE 04c3b3d8 [정답 D] 편집 응답을 읽지 못했다
- rev-callAsyncServiceNow 9549695b [정답 D] 편집 응답을 읽지 못했다
- rev-callAsyncServiceNow 86fe0e0c [정답 D] 편집 응답을 읽지 못했다
- rev-callAsyncServiceNow 3f0d9518 [정답 D] 편집 응답을 읽지 못했다
- rev-callAsyncServiceNow 040e6152 [정답 A] 편집 응답을 읽지 못했다
- rev-callAsyncServiceNow f98c4db6 [정답 D] 모델이 바꿀 곳이 없다고 판단했다 (지시사항에 따른 `callAsyncServiceNow`에 대한 설명 중 수정해야 할 문장이 원문에 존재하지 않습니다.)
