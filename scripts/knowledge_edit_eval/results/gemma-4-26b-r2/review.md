# 6c 수정안 검토 — gemma-4-26b-r2 (.\gemma-4-26B-A4B-it-QAT-Q4_0.gguf)

각 수정안을 읽고 `수용` 칸에 O(고치지 않고 승인할 만함) / X 를 적는다. 자동 점검은 참고용이다.

## P1 · rm-isSingleJvmBatch · remove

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

## P2 · rm-waitForAllReceiveEnd · remove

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

## P3 · rm-waitForAllReceiveEnd · remove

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

## P4 · rm-readLines · remove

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

## P5 · rm-readLines · remove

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

## P6 · rm-readLines · remove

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

## P7 · rm-readLines · remove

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

## P8 · rm-callAsyncServiceAfterCommit · remove

- 지시: callAsyncServiceAfterCommit 에 대한 내용을 삭제해
- 청크 `42015e7b-63cd-49fc-a988-85dda66dc3e1` (35. PUFepCallSample2.pmEDU04R0051 — FEP 비동기 AfterCommit + 후속 비동기사비스) · 정답 라벨 **A** · 종류 `edit`
- 근거: 내용 삭제: callAsyncServiceAfterCommit · 일부 작업을 버림 — 대상(callAsyncServiceAfterCommit)과 관련된 구간이 아니다 — 인용에도 그 섹션 제목에도 대상이 없다
- 자동 점검: 확인 필요 — 대상이 아직 남음 · 지운 글자 497 (원문의 35%)
- 수용: ☐

```diff
@@ -3 +3 @@
 ### 35.1 개요 (키워드: FEP async, AfterCommit, callAsyncServiceAfterCommit)
 
-KBCD 스타일 JSON, `ITFC_ID=CBK_F_KBCD_A_BCE04_KBCD06_0200040030`, 타이머키 수동 설정 후 AfterCommit 송신. 이어서 `callAsyncServiceAfterCommit("EDU04C0050", …)`.
-
-### 35.2 언제 쓰는가
-
-- AfterCommit 비동기 + 커밋 후 비동기 서비스 기동
-
-### 35.3 입출력
-
-| 필드명 | 타입/의미 | 필수여부 |
-|--------|-----------|----------|
-| `QUERY_ID`,`CUST_NAME` | in (로그/후속 서비스) | 샘플 |
-| `IS_ERROR` | `"정상"` | 출력 |
-| `OTSD_CHNL_TMER_KEY_VAL` | 헤더에 `"1234567890AAAAABBBBCCC"` | 설정 |
-
-### 35.4 처리 흐름
-
-1. 하드코딩 JSON → `setITFC_ID` + `setOTSD_CHNL_TMER_KEY_VAL`
-2. `sendOutboundAfterCommit`
-3. `callAsyncServiceAfterCommit("EDU04C0050", requestData, onlineCtx)`
+KBCD 스타일 JSON, `ITFC_ID=CBK_F_KBCD_A_BCE04_KBCD06_0200040030`, 타이머키 수동 설정 후 AfterCommit 송신. 
 4. `IS_ERROR=정상`
```

## P9 · rm-callAsyncServiceAfterCommit · remove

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

## P10 · rm-addErrorCountAmount · remove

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

## P11 · rm-addErrorCountAmount · remove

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

## P12 · rm-closeQuietly · remove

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

## P13 · rm-closeQuietly · remove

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

## P14 · rm-closeQuietly · remove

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

## P15 · rm-closeQuietly · remove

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

## P16 · rm-closeQuietly · remove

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

## P17 · rm-closeQuietly · remove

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

## P18 · rev-dbSelectSingleLockRetry · revise

- 지시: dbSelectSingleLockRetry 의 재시도 간격은 0.5초가 아니라 1초다
- 청크 `bd5a9e46-8365-4f19-bd6d-2ccce96598e6` (1.3 메서드: `dbSelectSingleLockRetry(java.lang.String,int,java.lang.Object,java.lang.String,nexcore.framework.core.data.IOnlineContext)`) · 정답 라벨 **D** · 종류 `edit`
- 근거: 설명 수정: dbSelectSingleLockRetry
- 자동 점검: OK 새 값이 들어감
- 수용: ☐

```diff
@@ -10 +10 @@
 ```
 
-SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 0.5 초 sleep 후 재시도한다.
+SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 1초 sleep 후 재시도한다.
 
 #### 1.3.1 매개변수
```

## P19 · rev-dbSelectSingleLockRetry · revise

- 지시: dbSelectSingleLockRetry 의 재시도 간격은 0.5초가 아니라 1초다
- 청크 `503fa0e6-fc3f-4d3b-a278-bb4f051846c0` (1.2 메서드: `dbSelectSingleLockRetry(java.lang.String,int,java.lang.Object,nexcore.framework.core.data.IOnlineContext)`) · 정답 라벨 **D** · 종류 `edit`
- 근거: 설명 수정: dbSelectSingleLockRetry
- 자동 점검: OK 새 값이 들어감
- 수용: ☐

```diff
@@ -10 +10 @@
 ```
 
-SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 0.5 초 sleep 후 재시도한다.
+SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 1초 sleep 후 재시도한다.
 
 #### 1.2.1 매개변수
```

## P20 · rev-dbSelectSingleLockRetry · revise

- 지시: dbSelectSingleLockRetry 의 재시도 간격은 0.5초가 아니라 1초다
- 청크 `500b1092-ace6-42ed-9a9f-a13785016913` (1.5 메서드: `dbSelectSingleLockRetry(java.lang.String,int,int,java.lang.Object,java.lang.String,nexcore.framework.core.data.IOnlineContext)`) · 정답 라벨 **D** · 종류 `edit`
- 근거: 설명 수정: dbSelectSingleLockRetry
- 자동 점검: OK 새 값이 들어감
- 수용: ☐

```diff
@@ -10 +10 @@
 ```
 
-SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 `sleepMillSec` 밀리초 sleep 후 재시도한다.
+SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 `sleepMillSec` 1초 sleep 후 재시도한다.
 
 #### 1.5.1 매개변수
```

## P21 · rev-dbSelectSingleLockRetry · revise

- 지시: dbSelectSingleLockRetry 의 재시도 간격은 0.5초가 아니라 1초다
- 청크 `aadffed5-b7ca-4430-ab24-029852dad5e2` (1.4 메서드: `dbSelectSingleLockRetry(java.lang.String,int,int,java.lang.Object,nexcore.framework.core.data.IOnlineContext)`) · 정답 라벨 **D** · 종류 `edit`
- 근거: 설명 수정: dbSelectSingleLockRetry
- 자동 점검: OK 새 값이 들어감
- 수용: ☐

```diff
@@ -10 +10 @@
 ```
 
-SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 `sleepMillSec` 밀리초 sleep 후 재시도한다.
+SELECT FOR UPDATE NOWAIT 조회에서 SQL 오류 코드 54 또는 30006으로 잠금 획득에 실패한 경우 재시도한다. 이 경우 여기에 지정된 `tryCnt` 만큼 재시도하여 lock 획득을 시도하며, `tryCnt` 시도 후에도 lock 획득에 실패할 경우 에러가 발생한다. 재시도 시 `sleepMillSec` 1초 sleep 후 재시도한다.
 
 #### 1.4.1 매개변수
```

## P22 · rev-dbSelectSingleLockRetry · revise

- 지시: dbSelectSingleLockRetry 의 재시도 간격은 0.5초가 아니라 1초다
- 청크 `02734e5d-aa71-44e7-b748-ae49b55844cd` (온라인 서비스 개발) · 정답 라벨 **D** · 종류 `edit`
- 근거: 설명 수정: dbSelectSingleLockRetry
- 자동 점검: OK 새 값이 들어감
- 수용: ☐

```diff
@@ -5 +5 @@
 - **For Update Lock Retry**
 - SELECT FOR UPDATE NOWAIT 쿼리시 해당 ROW를 이미 다른 세션이 Lock 잡고 있으면 Lock 에러 발생
-- dbSelectSingleLockRetry 안에서는 sleep 0.5 초 후 지정된 횟수만큼 재시도 함
+- dbSelectSingleLockRetry 안에서는 sleep 1초 후 지정된 횟수만큼 재시도 함
 
 [도형 그룹]
```

## P23 · rev-sendErrorResponseOnFail · revise

- 지시: sendDummyReturnNow 의 sendErrorResponseOnFail 기본값은 true 가 아니라 false 다
- 청크 `615b7ce8-98b6-42f4-b545-9d84007bc63a` (3.9.4.6 sendDummyReturn) · 정답 라벨 **D** · 종류 `edit`
- 근거: 설명 수정: sendErrorResponseOnFail
- 자동 점검: OK 새 값이 들어감
- 수용: ☐

```diff
@@ -8 +8 @@
 | void **sendDummyReturnNow**(IOnlineContext onlineCtx);<br>void **sendDummyReturnNow**(IOnlineContext onlineCtx, boolean sendErrorResponseOnFail ); |
 
-`sendErrorResponseOnFail`은 기본값 `true`이며, 이 값이 `true`일 경우 `sendDummyReturnNow` 호출하여 Http 세션을 닫은 후에 뒤에서 에러가 발생할 경우, 프레임워크에서 에러 전문을 생성하여 MCI/FEP/EAI로 에러 전문을 PUSH 전송하는 기능을 합니다. 그러나 에러와 상관없이 계속 dummy 상태를 유지하기 위해서는 `false`를 주어야 합니다.
+`sendErrorResponseOnFail`은 기본값 `false`이며, 이 값이 `true`일 경우 `sendDummyReturnNow` 호출하여 Http 세션을 닫은 후에 뒤에서 에러가 발생할 경우, 프레임워크에서 에러 전문을 생성하여 MCI/FEP/EAI로 에러 전문을 PUSH 전송하는 기능을 합니다. 그러나 에러와 상관없이 계속 dummy 상태를 유지하기 위해서는 `false`를 주어야 합니다.
```

## P24 · rev-getSharedQueue · revise

- 지시: getSharedQueue 의 Timeout 기본값은 10초가 아니라 30초다
- 청크 `26e13ad2-5a01-4edb-bbc0-24ba9aaf782b` (23. BEDU5004 — 병렬 SharedQueue Processor (멀티 큐)) · 정답 라벨 **M** · 종류 `edit`
- 근거: 설명 수정: getSharedQueue
- 자동 점검: 확인 필요 — 새 값 "30초" 이 없음
- 수용: ☐

```diff
@@ -47 +47 @@
 this.sharedQueueId = StringUtils.nvl(context.getInParameter("QUEUE_ID"),
         StringUtils.nvl(context.getInParameter("PARENT.JOB_EXE_ID"), "DEFAULT"));
-this.sharedQueue = getSharedQueue(this.sharedQueueId + "_" + (threadNo - 1), 10);
+this.sharedQueue = getSharedQueue(this.sharedQueueId + "_" + (threadNo - 1), 30);
 this.sharedQueueReceiver = sharedQueue.createReceiver(context);
 // execute
```

## P25 · rev-callAsyncServiceNow · revise

- 지시: callAsyncServiceNow 는 기동 거래가 에러로 끝나면 수동 거래를 실행하지 않는다
- 청크 `040e6152-45aa-4d6f-a075-46d3fae18d5b` (3.4.9.5 비동기 연동거래 수동거래의 응답 Merge) · 정답 라벨 **A** · 종류 `edit`
- 근거: 설명 수정: callAsyncServiceNow
- 자동 점검: 확인 필요 — 새 값 "기동 거래가 에러로 끝나면 수동 거래를 실행하지 않는다" 이 없음
- 수용: ☐

```diff
@@ -20 +20 @@
 ```
 
-callAsyncServiceNow 호출시 각 수동거래를 구분할 수 있는 키 값 (일련번호) 을 CAS_SEQ_NO 로 부여하고, 수동거래들에서는 거래 실행 완료 후 결과 값 DataSet 을 자신에게 할당된 CAS_SEQ_NO 를 키로 하여 resultHolderMap 에 put 합니다.
+callAsyncServiceNow 호출시 각 수동거래를 구분할 수 있는 키 값 (일련번호) 을 CAS_SEQ_NO 로 부여하고, 수동거래들에서는 거래 실행 완료 후 결과 값 DataSet 을 자신에게 할당된 CAS_SEQ_NO 를 키로 하여 resultHolderMap 에 put 합니다. 단, 기동 거래가 에러로 끝나면 수동 거래를 실행하지 않습니다.
 
 - 수동 프로그램. 업무 로직 수행 후 결과 저장 부분
```

