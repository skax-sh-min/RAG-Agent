# 6c 수정안 검토 — gemma-4-26b (.\gemma-4-26B-A4B-it-QAT-Q4_0.gguf)

각 수정안을 읽고 `수용` 칸에 O(고치지 않고 승인할 만함) / X 를 적는다. 자동 점검은 참고용이다.

## P1 · dep-callBatchNow · deprecate

- 지시: callBatchNow 는 더 이상 사용되지 않습니다. 대신 callBatchAfterCommit 을 사용하세요.
- 청크 `b757982f-3d92-4083-96ca-8f5e91294d96` (47. PUSample.pmEDU99R0001 — 온디맨드 배치 호출) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: callBatchNow · 다듬은 문장이 검사를 통과하지 못해 지시문 문장을 그대로 넣음 · 기준 문장·주변 글에 없는 말이 많다: callbatchnow`은(는, 않으므로, callbatchaftercommit`을(를
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -3 +3 @@
 ### 47.1 개요 (키워드: callBatchNow, 온디맨드)
 
+> **사용 중단** — callBatchNow은(는) 더 이상 사용되지 않습니다. 대신 callBatchAfterCommit을(를) 사용하세요.
+
 `PARAM1~5`의 `key=value`를 Map으로 파싱 후 `callBatchNow(JOB_ID, …)`.
```

## P2 · dep-callBatchNow · deprecate

- 지시: callBatchNow 는 더 이상 사용되지 않습니다. 대신 callBatchAfterCommit 을 사용하세요.
- 청크 `7bb201a3-4d52-424e-b99a-6f4ecf4d011a` (54. PUFwkTest — 온디맨드·대량입출력) · 정답 라벨 **M** · 종류 `edit`
- 근거: 사용 중단 안내: callBatchNow
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -15 +15 @@
 ### 55.1 개요 (키워드: callBatchNow)
 
+> **사용 중단** — `callBatchNow`은(는) 더 이상 사용되지 않습니다. 대신 `callBatchAfterCommit`을(를) 사용하세요.
+
 단순 온디맨드. `inParam.put("PARM1","commandline argument1")`.
```

## P3 · dep-callBatchNow · deprecate

- 지시: callBatchNow 는 더 이상 사용되지 않습니다. 대신 callBatchAfterCommit 을 사용하세요.
- 청크 `624108d4-66bb-4ef4-b5a9-eaaeeafe98e0` (4.7 메서드: `callMethodByNotSupported(java.lang.String,nexcore.framework.core.data.IDataSet,nexcore.framework.core.data.IOnlineContext)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: callBatchNow
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -26 +26 @@
 ### 4.8 메서드: `callBatchNow(java.lang.String,java.util.Map,nexcore.framework.core.data.IOnlineContext)`
 
+> **사용 중단** — `callBatchNow`은(는) 더 이상 사용되지 않습니다. 대신 `callBatchAfterCommit`을(를) 사용하세요.
+
 **패키지:** `nexcore.framework.biz.online`  
 **소속 클래스:** `nexcore.framework.biz.online.FunctionUnit`
```

## P4 · dep-callBatchNow · deprecate

- 지시: callBatchNow 는 더 이상 사용되지 않습니다. 대신 callBatchAfterCommit 을 사용하세요.
- 청크 `0f8458a3-6750-4c6b-8e33-f0e71a3e7511` (배치 어플리케이션 개발) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: callBatchNow
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -12 +12 @@
 | 배치 Job 실행. 지금 즉시 | String callBatchNow(String jobId, Map<String, String> inParam, IOnlineContext onlineCtx) |
 | 배치 Job 실행. Commit 이후 | String callBatchAfterCommit(String jobId, Map<String, String> inParam, IOnlineContext onlineCtx) |
+
+> **사용 중단** — callBatchNow은(는) 더 이상 사용되지 않으므로, 대신 callBatchAfterCommit을(를) 사용하세요.
```

## P5 · dep-callBatchNow · deprecate

- 지시: callBatchNow 는 더 이상 사용되지 않습니다. 대신 callBatchAfterCommit 을 사용하세요.
- 청크 `c2ff5cf8-fad6-47c0-a585-03fcfcef170f` (7.10.6.1 호출 API) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: callBatchNow
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -10 +10 @@
 | void callBatchNow(String jobId, Map<String, String> inParam, IOnlineContext onlineCtx) | 온라인 거래 중 즉시 호출. - jobId : 배치 스케쥴러에 등록된 Job Id - inParam : 추가 입력 파라미터- onlineCtx : 온라인 컨텍스트 |
 | void callBatchAfterCommit(String jobId, Map<String, String> inParam, IOnlineContext onlineCtx) | 온라인 거래 정상 커밋 후 호출. - jobId : 배치 스케쥴러에 등록된 Job Id - inParam : 추가 입력 파라미터- onlineCtx : 온라인 컨텍스트 |
+
+> **사용 중단** — callBatchNow은(는) 더 이상 사용되지 않으므로, 대신 callBatchAfterCommit을(를) 사용하세요.
```

## P6 · dep-callBatchNow · deprecate

- 지시: callBatchNow 는 더 이상 사용되지 않습니다. 대신 callBatchAfterCommit 을 사용하세요.
- 청크 `fb33e957-6e94-485f-8991-4a603c9c5123` (7.10.6 온라인에서 배치 호출(온디맨드 배치)) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: callBatchNow
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -4 +4 @@
 온라인 거래에서 배치를 기동시킬 수 있습니다. 이것을 온디맨드 배치라고 합니다. 배치 스케줄러(잡마인드)에 등록된 job 단위로 수행되며 아래 예제와 같이 사용합니다.
 
+> **사용 중단** — callBatchNow은(는) 더 이상 사용되지 않으므로, 대신 callBatchAfterCommit을(를) 사용하세요.
+
 ```java
```

## P7 · dep-reserveCallTimerService · deprecate

- 지시: reserveCallTimerService 는 이제 사용하지 않습니다.
- 청크 `0a8d1471-9c55-4b65-ab94-7753656ea44e` (6.10 메서드: `callAsyncServiceAfterRollback(java.lang.String,nexcore.framework.core.data.IDataSet,nexcore.framework.core.data.IOnlineContext)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: reserveCallTimerService
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -29 +29 @@
 ### 6.11 메서드: `reserveCallTimerService(java.lang.String,int,nexcore.framework.core.data.IDataSet,nexcore.framework.core.data.IOnlineContext)`
 
+> **사용 중단** — `reserveCallTimerService`은(는) 더 이상 사용되지 않습니다.
+
 **패키지:** `nexcore.framework.biz.online`  
 **소속 클래스:** `nexcore.framework.biz.online.ProcessUnit`
```

## P8 · dep-reserveCallTimerService · deprecate

- 지시: reserveCallTimerService 는 이제 사용하지 않습니다.
- 청크 `86fe0e0c-19c5-473b-b87b-55f41d7530a7` (3.4.9 연동거래) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: reserveCallTimerService
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -20 +20 @@
 | - | boolean cancelCallTimerService ( String delayAsyncId, IOnlineContext onlineCtx ) | 지연시간 대기중인 지연비동기 연동거래 실행을 취소 - 리턴값이 boolean이며, true는 취소성공이고, false는 취소실패(수행중, 수행완료)입니다. [파라미터] delayAsyncId : 비동기 호출키 onlineCtx : 요청 컨텍스트 정보 |
 
+> **사용 중단** — reserveCallTimerService은(는) 더 이상 사용되지 않습니다.
+
 각 호출의 예는 다음과 같습니다.
```

## P9 · dep-reserveCallTimerService · deprecate

- 지시: reserveCallTimerService 는 이제 사용하지 않습니다.
- 청크 `69980cfa-57e9-4a6d-a440-56a81d338463` (3.4.9.6 지연 비동기 연동거래) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: reserveCallTimerService
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -4 +4 @@
 일정 시간 후에 수동 거래가 실행되는 것을 지연비동기 라고 하며, 대외 연계에서 타이머 거래 호출 용도로 주로 사용됩니다.
 
+> **사용 중단** — reserveCallTimerService은(는) 더 이상 사용되지 않습니다.
+
 ```java
 IDataSet pXYZ01002IReq = new DataSet();
```

## P10 · dep-reserveCallTimerService · deprecate

- 지시: reserveCallTimerService 는 이제 사용하지 않습니다.
- 청크 `0f819358-d6d1-45a9-a1b2-b28b8f81937d` (3.9.4.5 수동 타이머 처리 API) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: reserveCallTimerService
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -2 +2 @@
 ##### 3.9.4.5 수동 타이머 처리 API
 
+> **사용 중단** — `reserveCallTimerService`는 더 이상 사용되지 않습니다.
+
 `OutboundTimeoutCallback` 객체를 생성하지 않고 `reserveCallTimerService` (지연비동기) 메소드를 이용하여 타이머 처리를 하는 방식도 가능하며, 파라미터의 값들은 `OutboundTimeoutCallback`의 생성자와 같습니다.
```

## P11 · dep-OldFileDailyCleaner · deprecate

- 지시: OldFileDailyCleaner 클래스는 폐기되었습니다.
- 청크 `5bed4e19-bb7d-4ec3-8daa-1630f1635e01` (39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: OldFileDailyCleaner
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner
 
+> **사용 중단** — OldFileDailyCleaner은(는) 더 이상 사용되지 않습니다.
+
 **패키지:** `nexcore.framework.core.util`  
 **정규화 클래스명:** `nexcore.framework.core.util.OldFileDailyCleaner`
```

## P12 · dep-OldFileDailyCleaner · deprecate

- 지시: OldFileDailyCleaner 클래스는 폐기되었습니다.
- 청크 `a8b09635-bb5e-43da-92bd-cb33130791c6` (39.18 메서드: `setBeanName(java.lang.String)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: OldFileDailyCleaner
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner
+
+> **사용 중단** — OldFileDailyCleaner은(는) 더 이상 사용되지 않습니다.
+
 ### 39.18 메서드: `setBeanName(java.lang.String)`
```

## P13 · dep-OldFileDailyCleaner · deprecate

- 지시: OldFileDailyCleaner 클래스는 폐기되었습니다.
- 청크 `75d06572-f85f-42b7-a055-8f1b8531e52e` (39.15 메서드: `getRetainDays()`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: OldFileDailyCleaner
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner
+
+> **사용 중단** — OldFileDailyCleaner은(는) 더 이상 사용되지 않습니다.
+
 ### 39.15 메서드: `getRetainDays()`
```

## P14 · dep-OldFileDailyCleaner · deprecate

- 지시: OldFileDailyCleaner 클래스는 폐기되었습니다.
- 청크 `f4f76bdf-4447-4316-926f-77bdf1f3592e` (39.12 메서드: `setScheduleTime(java.lang.String)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: OldFileDailyCleaner
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner
+
+> **사용 중단** — OldFileDailyCleaner은(는) 더 이상 사용되지 않습니다.
+
 ### 39.12 메서드: `setScheduleTime(java.lang.String)`
```

## P15 · dep-OldFileDailyCleaner · deprecate

- 지시: OldFileDailyCleaner 클래스는 폐기되었습니다.
- 청크 `7fba6574-240d-4ac8-b192-ec8471be7927` (39.6 메서드: `getFileNameSuffix()`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: OldFileDailyCleaner
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner
+
+> **사용 중단** — OldFileDailyCleaner은(는) 더 이상 사용되지 않습니다.
+
 ### 39.6 메서드: `getFileNameSuffix()`
```

## P16 · dep-OldFileDailyCleaner · deprecate

- 지시: OldFileDailyCleaner 클래스는 폐기되었습니다.
- 청크 `8ab7b1f8-e797-4bb2-902a-68efe8d45d85` (39.3 메서드: `getDirectories()`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: OldFileDailyCleaner
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner
+
+> **사용 중단** — OldFileDailyCleaner은(는) 더 이상 사용되지 않습니다.
+
 ### 39.3 메서드: `getDirectories()`
```

## P17 · dep-OldFileDailyCleaner · deprecate

- 지시: OldFileDailyCleaner 클래스는 폐기되었습니다.
- 청크 `c9ca8579-3b9d-4275-baad-d6fea8eae17d` (39.9 메서드: `setIgnoreFileNames(java.util.List)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: OldFileDailyCleaner
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 39. 클래스: nexcore.framework.core.util.OldFileDailyCleaner
+
+> **사용 중단** — OldFileDailyCleaner은(는) 더 이상 사용되지 않습니다.
+
 ### 39.9 메서드: `setIgnoreFileNames(java.util.List)`
```

## P18 · dep-CaseIgnoreHashMap · deprecate

- 지시: CaseIgnoreHashMap 은 사용 중단되었으니 대신 HashMap 을 쓰세요.
- 청크 `1f12e83a-0f02-4ccc-b84b-a3745b32cf76` (9. 클래스: nexcore.framework.core.util.CaseIgnoreHashMap<K, V>) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: CaseIgnoreHashMap
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 9. 클래스: nexcore.framework.core.util.CaseIgnoreHashMap<K, V>
 
+> **사용 중단** — CaseIgnoreHashMap은 더 이상 사용되지 않으므로, 대신 HashMap을 사용하세요.
+
 **패키지:** `nexcore.framework.core.util`  
 **정규화 클래스명:** `nexcore.framework.core.util.CaseIgnoreHashMap<K, V>`
```

## P19 · dep-CaseIgnoreHashMap · deprecate

- 지시: CaseIgnoreHashMap 은 사용 중단되었으니 대신 HashMap 을 쓰세요.
- 청크 `a062e03a-8493-4fa2-ac61-227a76e07f70` (9.15 메서드: `values()`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: CaseIgnoreHashMap
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 9. 클래스: nexcore.framework.core.util.CaseIgnoreHashMap<K, V>
+
+> **사용 중단** — CaseIgnoreHashMap은 더 이상 사용되지 않으므로, 대신 HashMap을 사용하세요.
+
 ### 9.15 메서드: `values()`
```

## P20 · dep-CaseIgnoreHashMap · deprecate

- 지시: CaseIgnoreHashMap 은 사용 중단되었으니 대신 HashMap 을 쓰세요.
- 청크 `55d49e9a-9f5d-4b0e-bc53-81e80a6c447a` (9.9 메서드: `isEmpty()`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: CaseIgnoreHashMap
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 9. 클래스: nexcore.framework.core.util.CaseIgnoreHashMap<K, V>
+
+> **사용 중단** — CaseIgnoreHashMap은 더 이상 사용되지 않으므로, 대신 HashMap을 사용하세요.
+
 ### 9.9 메서드: `isEmpty()`
```

## P21 · dep-CaseIgnoreHashMap · deprecate

- 지시: CaseIgnoreHashMap 은 사용 중단되었으니 대신 HashMap 을 쓰세요.
- 청크 `9e685a0d-3af2-41c1-8aef-5b0cbdaa5f89` (9.6 메서드: `containsValue(java.lang.Object)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: CaseIgnoreHashMap
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 9. 클래스: nexcore.framework.core.util.CaseIgnoreHashMap<K, V>
+
+> **사용 중단** — CaseIgnoreHashMap은 더 이상 사용되지 않으므로, 대신 HashMap을 사용하세요.
+
 ### 9.6 메서드: `containsValue(java.lang.Object)`
```

## P22 · dep-CaseIgnoreHashMap · deprecate

- 지시: CaseIgnoreHashMap 은 사용 중단되었으니 대신 HashMap 을 쓰세요.
- 청크 `18d2382e-1d15-4447-956b-09c82cde061b` (9.12 메서드: `putAll(java.util.Map)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: CaseIgnoreHashMap
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 9. 클래스: nexcore.framework.core.util.CaseIgnoreHashMap<K, V>
+
+> **사용 중단** — CaseIgnoreHashMap은 더 이상 사용되지 않으므로, 대신 HashMap을 사용하세요.
+
 ### 9.12 메서드: `putAll(java.util.Map)`
```

## P23 · dep-CaseIgnoreHashMap · deprecate

- 지시: CaseIgnoreHashMap 은 사용 중단되었으니 대신 HashMap 을 쓰세요.
- 청크 `986d266d-8ccd-4b72-94b1-ea1e6d198ae2` (9.3 생성자: `<init>(int,float)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: CaseIgnoreHashMap
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 9. 클래스: nexcore.framework.core.util.CaseIgnoreHashMap<K, V>
+
+> **사용 중단** — CaseIgnoreHashMap은 더 이상 사용되지 않으므로, 대신 HashMap을 사용하세요.
+
 ### 9.3 생성자: `<init>(int,float)`
```

## P24 · dep-PaddableDataOutputStream · deprecate

- 지시: PaddableDataOutputStream 은 더 이상 지원하지 않습니다.
- 청크 `4d0693ce-d6d1-4a28-b6ff-6a989142dc5c` (40. 클래스: nexcore.framework.core.util.PaddableDataOutputStream) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: PaddableDataOutputStream
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 40. 클래스: nexcore.framework.core.util.PaddableDataOutputStream
 
+> **사용 중단** — PaddableDataOutputStream은 더 이상 사용되지 않습니다.
+
 **패키지:** `nexcore.framework.core.util`  
 **정규화 클래스명:** `nexcore.framework.core.util.PaddableDataOutputStream`
```

## P25 · dep-PaddableDataOutputStream · deprecate

- 지시: PaddableDataOutputStream 은 더 이상 지원하지 않습니다.
- 청크 `eb47060b-9e97-476d-9ccf-a83ad52e0eb5` (40.3 생성자: `<init>(java.io.OutputStream,java.lang.String)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: PaddableDataOutputStream
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 40. 클래스: nexcore.framework.core.util.PaddableDataOutputStream
+
+> **사용 중단** — PaddableDataOutputStream은 더 이상 사용되지 않습니다.
+
 ### 40.3 생성자: `<init>(java.io.OutputStream,java.lang.String)`
```

## P26 · dep-PaddableDataOutputStream · deprecate

- 지시: PaddableDataOutputStream 은 더 이상 지원하지 않습니다.
- 청크 `0bbd8b4b-3702-4bfe-8faa-bb412a8d9153` (40.13 메서드: `writeStringWithRPadding(java.lang.String,int,byte)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: PaddableDataOutputStream
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 40. 클래스: nexcore.framework.core.util.PaddableDataOutputStream
+
+> **사용 중단** — PaddableDataOutputStream은 더 이상 사용되지 않습니다.
+
 ### 40.13 메서드: `writeStringWithRPadding(java.lang.String,int,byte)`
```

## P27 · dep-PaddableDataOutputStream · deprecate

- 지시: PaddableDataOutputStream 은 더 이상 지원하지 않습니다.
- 청크 `2fc3ae22-205f-4b68-adc6-8f461f74b704` (40.9 메서드: `writeStringWithIntLength(java.lang.String)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: PaddableDataOutputStream
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 40. 클래스: nexcore.framework.core.util.PaddableDataOutputStream
+
+> **사용 중단** — PaddableDataOutputStream은 더 이상 사용되지 않습니다.
+
 ### 40.9 메서드: `writeStringWithIntLength(java.lang.String)`
```

## P28 · dep-PaddableDataOutputStream · deprecate

- 지시: PaddableDataOutputStream 은 더 이상 지원하지 않습니다.
- 청크 `3f694d9d-46f9-4618-93fd-9a6b226f2284` (40.6 메서드: `isLengthOverError()`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: PaddableDataOutputStream
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 40. 클래스: nexcore.framework.core.util.PaddableDataOutputStream
+
+> **사용 중단** — PaddableDataOutputStream은 더 이상 사용되지 않습니다.
+
 ### 40.6 메서드: `isLengthOverError()`
```

## P29 · dep-PaddableDataOutputStream · deprecate

- 지시: PaddableDataOutputStream 은 더 이상 지원하지 않습니다.
- 청크 `f2e58dae-25fc-47c3-9d9c-a724b0a4a664` (40.11 메서드: `writeWithIntLength(nexcore.framework.core.util.ByteArrayWrap)`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: PaddableDataOutputStream
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 40. 클래스: nexcore.framework.core.util.PaddableDataOutputStream
+
+> **사용 중단** — PaddableDataOutputStream은 더 이상 사용되지 않습니다.
+
 ### 40.11 메서드: `writeWithIntLength(nexcore.framework.core.util.ByteArrayWrap)`
```

## P30 · dep-FUAttcFileMng · deprecate

- 지시: FUAttcFileMng 는 더 이상 쓰이지 않습니다. 대신 FUFileMng 를 사용하세요.
- 청크 `1b50fde8-09d4-4c39-8d3c-f3f96adefa6f` (2. MyBizComponent — 공통기능 컴포넌트) · 정답 라벨 **A** · 종류 `edit`
- 근거: 사용 중단 안내: FUAttcFileMng
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -37 +37 @@
 ## 3. FUAttcFileMng.fmFileReg — 파일등록
 
+> **사용 중단** — FUAttcFileMng은(는) 더 이상 사용되지 않습니다. 대신 FUFileMng을(를) 사용하세요.
+
 ### 3.1 개요
```

## P31 · dep-FUAttcFileMng · deprecate

- 지시: FUAttcFileMng 는 더 이상 쓰이지 않습니다. 대신 FUFileMng 를 사용하세요.
- 청크 `52c06f51-fd05-4a26-b428-8134fc80c984` (3.4 처리 흐름) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: FUAttcFileMng
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 3. FUAttcFileMng.fmFileReg — 파일등록
+
+> **사용 중단** — FUAttcFileMng은(는) 더 이상 사용되지 않습니다. 대신 FUFileMng을(를) 사용하세요.
+
 ### 3.4 처리 흐름
```

## P32 · dep-FUAttcFileMng · deprecate

- 지시: FUAttcFileMng 는 더 이상 쓰이지 않습니다. 대신 FUFileMng 를 사용하세요.
- 청크 `7e812ad8-54e4-42ee-8dac-b1eeea0cb880` (3.15.8 첨부파일 관리 (대량 입력 거래)) · 정답 라벨 **D** · 종류 `edit`
- 근거: 사용 중단 안내: FUAttcFileMng
- 자동 점검: OK 안내 블록 있음
- 수용: ☐

```diff
@@ -7 +7 @@
 [이미지 설명: 이 다이어그램은 사용자 인터페이스(UI)가 MCI 서버를 통해 요청을 보내고, 이 요청이 업무 서버의 핵심 로직을 거쳐 처리되는 시스템 아키텍처를 보여줍니다. 데이터는 NAS 공유 디스크와 같은 공통 자원 및 DB 테이블에 저장되며, 각 구성 요소들이 유기적으로 연결되어 기능을 수행하는 구조입니다.]
 
+> **사용 중단** — FUAttcFileMng은 더 이상 사용되지 않으므로, 대신 FUFileMng을 사용하세요.
+
 서버에 업로드 된 파일의 정보 관리를 위해 프레임워크 FM(FUAttcFileMng, 첨부파일관리)을 사용합니다. FUAttcFileMng(fwk-comfnct-njava)가 관리하는 항목과 fm 사용방법은 아래와 같습니다.
```

## P33 · rm-isSingleJvmBatch · remove

- 지시: isSingleJvmBatch 에 대한 설명을 삭제해
- 청크 `97959659-d1f5-4790-bee4-25f8585387b5` (유형1 – 반복 데이터 메모리 캐시 이용) · 정답 라벨 **M** · 종류 `edit`
- 근거: 내용 삭제: isSingleJvmBatch · 일부 작업을 버림 — 대상(isSingleJvmBatch)과 관련된 구간이 아니다 — 인용에도 그 섹션 제목에도 대상이 없다
- 자동 점검: OK 대상이 사라짐 · 지운 글자 631 (원문의 39%)
- 수용: ☐

```diff
@@ -13 +13 @@
 YYYYMMDD 일자 값을 입력으로 받아 BCA_HLDDM 테이블에서 휴일 여부를 확인하는 로직입니다. 일자를 key로 하여 휴일여부 값을 Cache로 관리하면 DB 조회 부하를 줄이고 시간 단축이 가능합니다.
 
-```java
-if (BaseUtils.isSingleJvmBatch()) {
-    // 휴일여부 캐시 객체
-    ICache cache = BaseUtils.getCacheManager().getCacheOrAdd("BCA_HLDD_DT");
-    String useYn = (String)cache.get(baseDt);
-    if (useYn == null) { //처음 조회일 경우 DB 에서 읽음
-        // 산출일자 공휴일여부 확인
-        IDataSet selectReq = new DataSet();
-        selectReq.put("HLDD_DT", baseDt);
 
-        // @@ 메소드 호출 (업무공통_휴일기본 단건조회 DUBCA_HLDDM_00.select)
-        IDataSet selectRes = dUBCA_HLDDM_00.select(selectReq, onlineCtx);
-
-        useYn = "Y".equals(selectRes.getString("USE_YN")) ? "Y" : "N";
-        // 휴일여부 등록
-        cache.put(baseDt, useYn);
-    }
-    return useYn;
-}
-```
 
 먼저 캐시에 있는지 확인합니다. (캐시명: AppCode(3) _ 의미있는업무명)
```

## P34 · rm-isSingleJvmBatch · remove

- 지시: isSingleJvmBatch 에 대한 설명을 삭제해
- 청크 `51689137-c905-43c7-9621-496116dc4dfb` (유형1 – 반복 데이터 메모리 캐시 사용) · 정답 라벨 **M** · 종류 `edit`
- 근거: 내용 삭제: isSingleJvmBatch
- 자동 점검: OK 대상이 사라짐 · 지운 글자 35 (원문의 2%)
- 수용: ☐

```diff
@@ -37 +37 @@
 ```
 IRecord record = null;
-if (BaseUtils.isSingleJvmBatch()) {
+
```

## P35 · rm-waitForAllReceiveEnd · remove

- 지시: waitForAllReceiveEnd 관련 내용은 지워줘
- 청크 `ee166be2-54a0-4b44-a80b-389bcec2768c` (5.6 메서드: `waitForAllReceiveEnd()`) · 정답 라벨 **D** · 종류 `edit`
- 근거: 내용 삭제: waitForAllReceiveEnd · 일부 작업을 버림 — 대상(waitForAllReceiveEnd)과 관련된 구간이 아니다 — 인용에도 그 섹션 제목에도 대상이 없다
- 자동 점검: OK 대상이 사라짐 · 지운 글자 611 (원문의 68%)
- 수용: ☐

```diff
@@ -1 +1 @@
 ## 5. 클래스: nexcore.framework.batch.appbase.mem.SharedQueue
-### 5.6 메서드: `waitForAllReceiveEnd()`
 
-**패키지:** `nexcore.framework.batch.appbase.mem`
-**소속 클래스:** `nexcore.framework.batch.appbase.mem.SharedQueue`
-**멤버 종류:** `메서드`
-
-```java
-public void waitForAllReceiveEnd ()
-```
-
-receiver들이 queue에 것을 모두 빼갈 때까지 wait 함. 무한히 wait 함.
-
-### 5.7 메서드: `waitForAllReceiveEnd(long)`
-
-**패키지:** `nexcore.framework.batch.appbase.mem`
-**소속 클래스:** `nexcore.framework.batch.appbase.mem.SharedQueue`
-**멤버 종류:** `메서드`
-
-```java
-public boolean waitForAllReceiveEnd (long timeoutInMillis)
-```
-
-receiver들이 queue에 것을 모두 빼갈 때까지 wait 함. 무한히 wait 함.
-
-#### 5.7.1 반환값
-
-- true if 정상종료. false if timeouted
 
 ### 5.8 메서드: `getSenderMap()`
```

## P36 · rm-waitForAllReceiveEnd · remove

- 지시: waitForAllReceiveEnd 관련 내용은 지워줘
- 청크 `9668db79-78c0-4927-b6b8-2c0575287d19` (7.11.3.7 큐 API 상세) · 정답 라벨 **D** · 종류 `edit`
- 근거: 내용 삭제: waitForAllReceiveEnd · 일부 작업을 버림 — 대상(waitForAllReceiveEnd)과 관련된 구간이 아니다 — 인용에도 그 섹션 제목에도 대상이 없다
- 자동 점검: OK 대상이 사라짐 · 지운 글자 270 (원문의 20%)
- 수용: ☐

```diff
@@ -18 +18 @@
 | boolean **isSendFinished**() | 모든 Sender 의 finish()를 호출한 상태이면 true 리턴 |
 | boolean **isReceiveAllEnded**() | 모든 Receiver가 destroy()를 호출한 상태이면 true 리턴 |
-| void **waitForAllReceiveEnd**() | isReceiveAllEnded()가 true 될 때까지 this 쓰레드를 wait 함 |
-| boolean **waitForAllReceiveEnd** ( long timeoutInMillis) | isReceiveAllEnded()가 true 될 때까지 this 쓰레디를 wait 함. Timeout 시간(밀리초) 이내에 정상 종료되면 true 리턴하며, timeout 시간까지 종료되지 않으면 false 리턴함 |
+
 
 SharedQueueSender 주요 API
```

## P37 · rm-readLines · remove

- 지시: readLines 메서드 설명은 문서에서 빼 줘
- 청크 `071bcadd-a0b3-45a9-abba-0921ff3410d2` (26.46 메서드: `readLines(java.io.File)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: readLines
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 26. 클래스: nexcore.framework.core.util.FileUtils
### 26.46 메서드: `readLines(java.io.File)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.FileUtils`  
**멤버 종류:** `메서드`

```java
@Deprecated public static List < String > readLines ( File file) throws IOException
```

**상태:** `Deprecated`

#### 26.46.1 Deprecated

- Deprecated. 이 API는 더 이상 사용을 권장하지 않습니다.

#### 26.46.2 대체 사용

- `readLines(File, Charset)` 를 사용하세요.

Reads the contents of a file line by line to a List of Strings using the default encoding for the VM.
The file is always closed.

#### 26.46.3 매개변수

- `file` - the file to read, must not be `null`

#### 26.46.4 반환값

- the list of Strings representing each line in the file, never `null`

#### 26.46.5 예외

- `IOException` - in case of an I/O error

### 26.46 메서드: `readLines(java.io.File)`
#### 26.46.6 도입 버전

- 1.3
```

## P38 · rm-readLines · remove

- 지시: readLines 메서드 설명은 문서에서 빼 줘
- 청크 `f1af649c-30d1-44fd-a372-f31aa67ee291` (26.45 메서드: `readLines(java.io.File,java.lang.String)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: readLines
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 26. 클래스: nexcore.framework.core.util.FileUtils
### 26.45 메서드: `readLines(java.io.File,java.lang.String)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.FileUtils`  
**멤버 종류:** `메서드`

```java
public static List < String > readLines ( File file, String encoding) throws IOException
```

Reads the contents of a file line by line to a List of Strings. The file is always closed.

#### 26.45.1 매개변수

- `file` - the file to read, must not be `null`
- `encoding` - the encoding to use, `null` means platform default

#### 26.45.2 반환값

- the list of Strings representing each line in the file, never `null`

#### 26.45.3 예외

- `IOException` - in case of an I/O error
- `UnsupportedCharsetException` - thrown instead of `.UnsupportedEncodingException` in version 2.2 if the encoding is not supported.

### 26.45 메서드: `readLines(java.io.File,java.lang.String)`
#### 26.45.4 도입 버전

- 1.1
```

## P39 · rm-readLines · remove

- 지시: readLines 메서드 설명은 문서에서 빼 줘
- 청크 `fec468a2-f267-4a17-95ad-db91eff1844e` (32.51 메서드: `readLines(java.io.InputStream,java.lang.String)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: readLines
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.51 메서드: `readLines(java.io.InputStream,java.lang.String)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static List < String > readLines ( InputStream input, String encoding) throws IOException
```

Gets the contents of an `InputStream` as a list of Strings,
one entry per line, using the specified character encoding.

Character encoding names can be found at
IANA.

This method buffers the input internally, so there is no need to use a
`BufferedInputStream`.

#### 32.51.1 매개변수

- `input` - the `InputStream` to read from, not null
- `encoding` - the encoding to use, null means platform default

#### 32.51.2 반환값

- the list of Strings, never null

### 32.51 메서드: `readLines(java.io.InputStream,java.lang.String)`
#### 32.51.3 예외

- `NullPointerException` - if the input is null
- `IOException` - if an I/O error occurs
- `UnsupportedCharsetException` - thrown instead of `.UnsupportedEncodingException` in version 2.2 if the
encoding is not supported.

#### 32.51.4 도입 버전

- 1.1
```

## P40 · rm-readLines · remove

- 지시: readLines 메서드 설명은 문서에서 빼 줘
- 청크 `432ffd5e-81e8-4547-a8b5-431282190e5e` (32.50 메서드: `readLines(java.io.InputStream,java.nio.charset.Charset)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: readLines
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.50 메서드: `readLines(java.io.InputStream,java.nio.charset.Charset)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static List < String > readLines ( InputStream input, Charset encoding) throws IOException
```

Gets the contents of an `InputStream` as a list of Strings,
one entry per line, using the specified character encoding.

This method buffers the input internally, so there is no need to use a
`BufferedInputStream`.

#### 32.50.1 매개변수

- `input` - the `InputStream` to read from, not null
- `encoding` - the encoding to use, null means platform default

#### 32.50.2 반환값

- the list of Strings, never null

#### 32.50.3 예외

- `NullPointerException` - if the input is null
- `IOException` - if an I/O error occurs

### 32.50 메서드: `readLines(java.io.InputStream,java.nio.charset.Charset)`
#### 32.50.4 도입 버전

- 2.3
```

## P41 · rm-callAsyncServiceAfterCommit · remove

- 지시: callAsyncServiceAfterCommit 에 대한 내용을 삭제해
- 청크 `42015e7b-63cd-49fc-a988-85dda66dc3e1` (35. PUFepCallSample2.pmEDU04R0051 — FEP 비동기 AfterCommit + 후속 비동기사비스) · 정답 라벨 **A** · 종류 `edit`
- 근거: 내용 삭제: callAsyncServiceAfterCommit · 일부 작업을 버림 —  · 1개 인용 실패
- 자동 점검: 확인 필요 — 대상이 아직 남음 · 지운 글자 193 (원문의 13%)
- 수용: ☐

```diff
@@ -3 +3 @@
 ### 35.1 개요 (키워드: FEP async, AfterCommit, callAsyncServiceAfterCommit)
 
-KBCD 스타일 JSON, `ITFC_ID=CBK_F_KBCD_A_BCE04_KBCD06_0200040030`, 타이머키 수동 설정 후 AfterCommit 송신. 이어서 `callAsyncServiceAfterCommit("EDU04C0050", …)`.
+KBCD 스타일 JSON, `ITFC_ID=CBK_F_KBCD_A_BCE04_KBCD06_0200040030`, 타이머키 수동 설정 후 AfterCommit 송신. 
 
 ### 35.2 언제 쓰는가
@@ -21 +21 @@
 1. 하드코딩 JSON → `setITFC_ID` + `setOTSD_CHNL_TMER_KEY_VAL`
 2. `sendOutboundAfterCommit`
-3. `callAsyncServiceAfterCommit("EDU04C0050", requestData, onlineCtx)`
+
 4. `IS_ERROR=정상`
 
@@ -45 +45 @@
 ### 35.7 연관 호출
 
-- `sendOutboundAfterCommit`, `callAsyncServiceAfterCommit("EDU04C0050")`
+
 - (주석) `callBatchJobAfterCommit`
```

## P42 · rm-callAsyncServiceAfterCommit · remove

- 지시: callAsyncServiceAfterCommit 에 대한 내용을 삭제해
- 청크 `86fe0e0c-19c5-473b-b87b-55f41d7530a7` (3.4.9 연동거래) · 정답 라벨 **D** · 종류 `edit`
- 근거: 내용 삭제: callAsyncServiceAfterCommit
- 자동 점검: OK 대상이 사라짐 · 지운 글자 581 (원문의 32%)
- 수용: ☐

```diff
@@ -16 +16 @@
 | - | IDataSet callServiceByRequiresNew( String tranCd, IDataSet requestData, IOnlineContext onlineCtx) | 동기식 연동 거래 호출 (트랜잭션 분리 됨) tranCd : 거래코드 requestData : IDataSet타입의 요청데이터 수동거래에서 리턴하는 DataSet 이 callServiceByRequiresNew 의 리턴값으로 리턴됨 |
 | 비동기 | String callAsyncServiceNow( String tranCd, IDataSet requestData, IOnlineContext onlineCtx ) | 비동기식 연동거래 호출. 기동 거래와 분리된 별도의 쓰레드 또는 인스턴스 또는 서버에서 실행됨. 호출 즉시 큐에 요청이 들어가 실행을 준비함. 리턴값 : 수동 거래 GUID |
-| - | String callAsyncServiceAfterCommit( String tranCd, IDataSet requestData, IOnlineContext onlineCtx ) | 비동기식 연동거래 호출. 기동 거래와 분리된 별도의 쓰레드 또는 인스턴스 또는 서버에서 실행됨. 기동 거래가 정상 commit 된 후에 수동 거래 실행됨. 기동 거래 에러 발생시 수동 거래도 실행 취소됨. 리턴값 : 수동 거래 GUID |
-| - | String reserveCallTimerService( String tranCd, int delaySeconds, IDataSet requestData, IOnlineContext onlineCtx ) | 본 서비스와 독립적으로 수동 서비스를 지연시간 대기 후 실행하도록 호출 - 비동기 연동거래 키값이 리턴됩니다. - 대외 async 거래후 응답전문 미수신시 Timeout 처리를 위해 사용됩니다. tranCd : 거래코드 delaySeconds : 지연시간(초) requestData : IDataSet타입의 요청데이터 onlineCtx : 요청 컨텍스트 정보 리턴값 : 비동기 호출 키 |
+
 | - | boolean cancelCallTimerService ( String delayAsyncId, IOnlineContext onlineCtx ) | 지연시간 대기중인 지연비동기 연동거래 실행을 취소 - 리턴값이 boolean이며, true는 취소성공이고, false는 취소실패(수행중, 수행완료)입니다. [파라미터] delayAsyncId : 비동기 호출키 onlineCtx : 요청 컨텍스트 정보 |
```

## P43 · rm-addErrorCountAmount · remove

- 지시: addErrorCountAmount 설명을 지워
- 청크 `931b66f3-1e2f-493c-8c61-c33e19d35856` (10. BEDU2002 — File → DB (고정길이 + 에러재처리)) · 정답 라벨 **M** · 종류 `edit`
- 근거: 내용 삭제: addErrorCountAmount · 일부 작업을 버림 — 대상(addErrorCountAmount)과 관련된 구간이 아니다 — 인용에도 그 섹션 제목에도 대상이 없다
- 자동 점검: OK 대상이 사라짐 · 지운 글자 61 (원문의 2%)
- 수용: ☐

```diff
@@ -65 +65 @@
 public void handleErrorRecord(IRecord record, long position, Throwable e) {
     log.error("[에러발생] (" + position + ") (" + e.getMessage() + ") " + record.toString().trim());
-    context.addErrorCountAmount(1, record.getDouble("ACC_BLNC"));
+    
 }
 ```
```

## P44 · rm-addErrorCountAmount · remove

- 지시: addErrorCountAmount 설명을 지워
- 청크 `0641f105-d475-4179-a0dd-8471a61437bc` (6.86 메서드: `addErrorCountAmount(long,java.math.BigDecimal)`) · 정답 라벨 **D** · 종류 `edit`
- 근거: 내용 삭제: addErrorCountAmount
- 자동 점검: 확인 필요 — 대상이 아직 남음 · 지운 글자 88 (원문의 8%)
- 수용: ☐

```diff
@@ -6 +6 @@
 **멤버 종류:** `메서드`
 
-```java
-public void addErrorCountAmount (long count, BigDecimal amount)
-```
 
-에러건수, 금액 증가
 
 #### 6.86.1 구현
```

## P45 · rm-closeQuietly · remove

- 지시: closeQuietly 에 관한 설명을 삭제해 주세요
- 청크 `7e13de0e-d646-484f-bd4d-09aa924866b7` (32.7 메서드: `closeQuietly(java.io.Closeable...)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: closeQuietly
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.7 메서드: `closeQuietly(java.io.Closeable...)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( Closeable ... closeables)
```

Closes a `Closeable` unconditionally.

Equivalent to `Closeable.close()`, except any exceptions will be ignored.

This is typically used in finally blocks to ensure that the closeable is closed
even if an Exception was thrown before the normal close statement was reached.

It should not be used to replace the close statement(s)
which should be present for the non-exceptional case.

It is only intended to simplify tidying up where normal processing has already failed
and reporting close failure as well is not necessary or useful.

Example code:

```java
Closeable closeable = null;
try {
closeable = new FileReader("foo.txt");
// processing using the closeable; may throw an Exception
closeable.close(); // Normal close - exceptions not ignored
} catch (Exception e) {
// error handling
} finally {
IOUtils.closeQuietly(closeable); // In case normal close was skipped due to Exception
}
```

Closing all streams:

```java
try {
return IOUtils.copy(inputStream, outputStream);
} finally {
IOUtils.closeQuietly(inputStream, outputStream);
}
```

### 32.7 메서드: `closeQuietly(java.io.Closeable...)`
#### 32.7.1 매개변수

- `closeables` - the objects to close, may be null or already closed

#### 32.7.2 도입 버전

- 2.5

#### 32.7.3 참고

- `closeQuietly(Closeable)`
```

## P46 · rm-closeQuietly · remove

- 지시: closeQuietly 에 관한 설명을 삭제해 주세요
- 청크 `49cbb655-424f-440d-aab7-43fa6f4e94f1` (32.3 메서드: `closeQuietly(java.io.Writer)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: closeQuietly
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.3 메서드: `closeQuietly(java.io.Writer)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( Writer output)
```

Closes an `Writer` unconditionally.

Equivalent to `Writer.close()`, except any exceptions will be ignored.
This is typically used in finally blocks.

Example code:

```java
Writer out = null;
try {
out = new StringWriter();
out.write("Hello World");
out.close(); //close errors are handled
} catch (Exception e) {
// error handling
} finally {
IOUtils.closeQuietly(out);
}
```

#### 32.3.1 매개변수

- `output` - the Writer to close, may be null or already closed

### 32.4 메서드: `closeQuietly(java.io.InputStream)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( InputStream input)
```

Closes an `InputStream` unconditionally.

Equivalent to `InputStream.close()`, except any exceptions will be ignored.
This is typically used in finally blocks.

Example code:

```java
byte[] data = new byte[1024];
InputStream in = null;
try {
in = new FileInputStream("foo.txt");
in.read(data);
in.close(); //close errors are handled
} catch (Exception e) {
// error handling
} finally {
IOUtils.closeQuietly(in);
}
```

### 32.4 메서드: `closeQuietly(java.io.InputStream)`
#### 32.4.1 매개변수

- `input` - the InputStream to close, may be null or already closed
```

## P47 · rm-closeQuietly · remove

- 지시: closeQuietly 에 관한 설명을 삭제해 주세요
- 청크 `a84d0ab4-ccc4-404f-8208-498cfa44ff4d` (32.8 메서드: `closeQuietly(java.net.Socket)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: closeQuietly
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.8 메서드: `closeQuietly(java.net.Socket)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( Socket sock)
```

Closes a `Socket` unconditionally.

Equivalent to `Socket.close()`, except any exceptions will be ignored.
This is typically used in finally blocks.

Example code:

```java
Socket socket = null;
try {
socket = new Socket("http://www.foo.com/", 80);
// process socket
socket.close();
} catch (Exception e) {
// error handling
} finally {
IOUtils.closeQuietly(socket);
}
```

#### 32.8.1 매개변수

- `sock` - the Socket to close, may be null or already closed

#### 32.8.2 도입 버전

- 2.0

### 32.9 메서드: `closeQuietly(java.nio.channels.Selector)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( Selector selector)
```

Closes a `Selector` unconditionally.

Equivalent to `Selector.close()`, except any exceptions will be ignored.
This is typically used in finally blocks.

Example code:

```java
Selector selector = null;
try {
selector = Selector.open();
// process socket
} catch (Exception e) {
// error handling
} finally {
IOUtils.closeQuietly(selector);
}
```

### 32.9 메서드: `closeQuietly(java.nio.channels.Selector)`
#### 32.9.1 매개변수

- `selector` - the Selector to close, may be null or already closed

#### 32.9.2 도입 버전

- 2.2
```

## P48 · rm-closeQuietly · remove

- 지시: closeQuietly 에 관한 설명을 삭제해 주세요
- 청크 `4b840f14-7b40-4159-b5d2-8aabcd811d7d` (32.6 메서드: `closeQuietly(java.io.Closeable)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: closeQuietly
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.6 메서드: `closeQuietly(java.io.Closeable)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( Closeable closeable)
```

Closes a `Closeable` unconditionally.

Equivalent to `Closeable.close()`, except any exceptions will be ignored. This is typically used in
finally blocks.

Example code:

```java
Closeable closeable = null;
try {
closeable = new FileReader("foo.txt");
// process closeable
closeable.close();
} catch (Exception e) {
// error handling
} finally {
IOUtils.closeQuietly(closeable);
}
```

Closing all streams:

```java
try {
return IOUtils.copy(inputStream, outputStream);
} finally {
IOUtils.closeQuietly(inputStream);
IOUtils.closeQuietly(outputStream);
}
```

### 32.6 메서드: `closeQuietly(java.io.Closeable)`
#### 32.6.1 매개변수

- `closeable` - the objects to close, may be null or already closed

#### 32.6.2 도입 버전

- 2.0
```

## P49 · rm-closeQuietly · remove

- 지시: closeQuietly 에 관한 설명을 삭제해 주세요
- 청크 `cc2aa6a1-8a17-4bdc-bd41-0c5b8e46791c` (32.5 메서드: `closeQuietly(java.io.OutputStream)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: closeQuietly
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.5 메서드: `closeQuietly(java.io.OutputStream)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( OutputStream output)
```

Closes an `OutputStream` unconditionally.

Equivalent to `OutputStream.close()`, except any exceptions will be ignored.
This is typically used in finally blocks.

Example code:

```java
byte[] data = "Hello, World".getBytes();
OutputStream out = null;
try {
out = new FileOutputStream("foo.txt");
out.write(data);
out.close(); //close errors are handled
} catch (IOException e) {
// error handling
} finally {
IOUtils.closeQuietly(out);
}
```

#### 32.5.1 매개변수

- `output` - the OutputStream to close, may be null or already closed
```

## P50 · rm-closeQuietly · remove

- 지시: closeQuietly 에 관한 설명을 삭제해 주세요
- 청크 `92ed84cd-0d44-4793-a6ef-15ce000a5813` (32.10 메서드: `closeQuietly(java.net.ServerSocket)`) · 정답 라벨 **D** · 종류 `delete_chunk`
- 근거: 청크 삭제: closeQuietly
- 자동 점검: OK 청크 삭제(제목에 대상)
- 수용: ☐

```diff
(청크 전체 삭제)
## 32. 클래스: nexcore.framework.core.util.IOUtils
### 32.10 메서드: `closeQuietly(java.net.ServerSocket)`

**패키지:** `nexcore.framework.core.util`  
**소속 클래스:** `nexcore.framework.core.util.IOUtils`  
**멤버 종류:** `메서드`

```java
public static void closeQuietly ( ServerSocket sock)
```

Closes a `ServerSocket` unconditionally.

Equivalent to `ServerSocket.close()`, except any exceptions will be ignored.
This is typically used in finally blocks.

Example code:

```java
ServerSocket socket = null;
try {
socket = new ServerSocket();
// process socket
socket.close();
} catch (Exception e) {
// error handling
} finally {
IOUtils.closeQuietly(socket);
}
```

#### 32.10.1 매개변수

- `sock` - the ServerSocket to close, may be null or already closed

#### 32.10.2 도입 버전

- 2.2
```

## P51 · note-getJobExecutionId · add_note

- 지시: getJobExecutionId 에 '같은 Job 을 재실행하면 실행 ID 가 새로 발급된다' 는 주의 사항을 추가해
- 청크 `eaf95617-d4b1-4c94-b4ba-6bc558d0f993` (12.1 메서드: `getBatchObject()`) · 정답 라벨 **A** · 종류 `edit`
- 근거: 주의 사항 추가: getJobExecutionId · 다듬은 문장이 검사를 통과하지 못해 지시문 문장을 그대로 넣음 · 기준 문장·주변 글에 없는 말이 많다: 동일한, 경우, 발급됩니다
- 자동 점검: OK 주의 블록 있음
- 수용: ☐

```diff
@@ -60 +60 @@
 배치 JOB EXECUTION ID를 반환한다.
 
+> **주의** — 같은 Job 을 재실행하면 실행 ID 가 새로 발급된다
+
 ### 12.4 메서드: `getJobExecutionId()`
 #### 12.4.1 반환값
```

## P52 · note-CSVFileOption · add_note

- 지시: CSVFileOption 에 '인코딩을 지정하지 않으면 서버 기본 인코딩이 쓰인다' 는 주의 사항을 추가해
- 청크 `a1bfa375-18c7-4123-bb94-70c416e7c40f` (7. 클래스: nexcore.framework.biz.online.SQLIO.CSVFileOption) · 정답 라벨 **D** · 종류 `edit`
- 근거: 주의 사항 추가: CSVFileOption
- 자동 점검: OK 주의 블록 있음
- 수용: ☐

```diff
@@ -34 +34 @@
 인코딩 (미지정시 시스템 기본 인코딩 사용)
 
+> **주의** — 인코딩을 지정하지 않으면 서버 기본 인코딩이 사용됩니다.
+
 ### 7.2 메서드: `getEncoding()`
 #### 7.2.1 반환값
```

## P53 · note-dbSelectMulti · add_note

- 지시: dbSelectMulti 와 관련해 '조회 건수가 많으면 메모리가 부족해질 수 있다' 는 주의 사항을 추가해
- 청크 `39e1aa81-f22d-4632-b749-f2a17d2ba332` (16. BEDU4001 — 공유 FM + 배치 SELECT) · 정답 라벨 **M** · 종류 `edit`
- 근거: 주의 사항 추가: dbSelectMulti · 다듬은 문장이 검사를 통과하지 못해 지시문 문장을 그대로 넣음 · 기준 문장·주변 글에 없는 말이 많다: 많을, 경우, 발생할, 있습니다
- 자동 점검: OK 주의 블록 있음
- 수용: ☐

```diff
@@ -56 +56 @@
 ```
 
+> **주의** — 조회 건수가 많으면 메모리가 부족해질 수 있다
+
 ## 16. BEDU4001 — 공유 FM + 배치 SELECT
 ### 16.6 추가 예제 / 변형
```

## P54 · note-copyFile · add_note

- 지시: copyFile 에 '대상 파일이 이미 있으면 덮어쓴다' 는 주의 사항을 넣어줘
- 청크 `2489489b-d7dd-4b4b-8d7c-d5930915eb2e` (26.23 메서드: `copyFile(java.io.File,java.io.File)`) · 정답 라벨 **D** · 종류 `edit`
- 근거: 주의 사항 추가: copyFile · 다듬은 문장이 검사를 통과하지 못해 지시문 문장을 그대로 넣음 · 기준 문장·주변 글에 없는 말이 많다: 존재할, 경우, 해당, 덮어씁니다
- 자동 점검: OK 주의 블록 있음
- 수용: ☐

```diff
@@ -17 +17 @@
 method will overwrite it.
 
+> **주의** — 대상 파일이 이미 있으면 덮어쓴다
+
 Note: This method tries to preserve the file's last
 modified date/times using `File.setLastModified(long)`, however
```

## P55 · note-cancelCallTimerService · add_note

- 지시: cancelCallTimerService 에 '취소에 실패하면 false 를 돌려주므로 반드시 결과를 확인해야 한다' 는 주의 사항을 추가해
- 청크 `12f300a1-bf2b-4e3f-b844-1b6565524a18` (3.9.4.7 타이머 해제) · 정답 라벨 **D** · 종류 `edit`
- 근거: 주의 사항 추가: cancelCallTimerService
- 자동 점검: OK 주의 블록 있음
- 수용: ☐

```diff
@@ -17 +17 @@
 
 `cancelCallTimerService()`의 리턴 값이 `true`이면 정상적으로 타이머가 꺼진 상태이고, `false`이면 이미 타이머가 실행된 경우이므로 이때는 업무 로직에 따라 별도의 에러처리를 해야 합니다.
+
+> **주의** — 취소에 실패하면 false를 반환하므로 반드시 결과값을 확인해야 합니다.
```

## P56 · note-sendDummyReturnNow · add_note

- 지시: sendDummyReturnNow 에 '비동기 요청 거래에서만 호출해야 한다' 는 주의 사항을 추가해
- 청크 `615b7ce8-98b6-42f4-b545-9d84007bc63a` (3.9.4.6 sendDummyReturn) · 정답 라벨 **D** · 종류 `edit`
- 근거: 주의 사항 추가: sendDummyReturnNow
- 자동 점검: OK 주의 블록 있음
- 수용: ☐

```diff
@@ -4 +4 @@
 비동기 요청 전문 전송 후 요청거래는 최초 채널로 아무 응답을 주지 않고 마칩니다. 비동기 요청 거래에서 `sendDummyReturn`을 호출하면 즉시 Http 세션에 더미 응답 데이터를 전송하여 MCI/FEP/EAI로부터 받은 Http 세션을 풀어줍니다.
 
+> **주의** — 이 함수는 비동기 요청 거래에서만 호출해야 합니다.
+
 | **API** |
 | --- |
```

