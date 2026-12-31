# Changelog

## 3.3.0 - 2027-01-01

## English

TinyHttpd 3.3.0 turns on three protections that 3.2.0 offered as options. The API is source and binary compatible, but defaults change: read the list below before upgrading.

### Changed defaults

| Protection | Now | To restore the old behavior |
|---|---|---|
| Trailing slash in `Router` | `/admin/` no longer matches the route `/admin` and gets 404, so a filter that compares paths cannot be bypassed with it. Mounts and `{name*}` routes still accept the slash. | `router.strictTrailingSlash(false)` |
| Forwarded host names | `ForwardedHeadersFilter` checks `X-Forwarded-Host` against the server's `allowedHosts`; other names get 421. IP addresses and `localhost` always pass. | Add your public name to `allowedHosts(...)`. A list set on the filter itself keeps working as before. |
| Slow readers | A client that takes a response slower than 240 bytes per second, counted once writes have been blocked for 5 seconds in total, is disconnected. | `minResponseRate(0)` |

### Added

- A `Router` pattern that ends with a slash, such as `/docs/`, matches exactly that path. Before, it never matched.

### Who should check

- Apps behind a reverse proxy that use `ForwardedHeadersFilter`: register the public host name, or requests get 421.
- Apps whose links or clients add a slash to a route: register that spelling too.

No dependencies were added. BSD 3-Clause and the original NanoHttpd notices are included in every JAR.

## 한국어

TinyHttpd 3.3.0은 3.2.0에서 옵션으로 제공하던 보호 기능 세 가지를 기본으로 켭니다. API는 소스와 바이너리 모두 호환되지만 기본 동작이 바뀌므로, 업그레이드하기 전에 아래 표를 확인하세요.

### 바뀐 기본값

| 보호 기능 | 바뀐 동작 | 이전 동작으로 되돌리기 |
|---|---|---|
| `Router`의 끝 슬래시 | `/admin/`은 `/admin` 라우트와 일치하지 않고 404를 받습니다. 경로를 비교하는 필터를 끝 슬래시로 우회할 수 없습니다. 마운트와 `{name*}` 라우트는 계속 슬래시를 받습니다. | `router.strictTrailingSlash(false)` |
| 프록시가 전달한 호스트 이름 | `ForwardedHeadersFilter`가 `X-Forwarded-Host`를 서버의 `allowedHosts`로 검사하고, 다른 이름은 421로 거부합니다. IP 주소와 `localhost`는 항상 허용합니다. | 공개 이름을 `allowedHosts(...)`에 추가하세요. 필터에 직접 지정한 목록은 전과 같이 동작합니다. |
| 느리게 읽는 클라이언트 | 쓰기가 막힌 시간이 모두 5초를 넘은 뒤, 응답을 초당 240바이트보다 느리게 받는 클라이언트의 연결을 끊습니다. | `minResponseRate(0)` |

### 추가

- `/docs/`처럼 슬래시로 끝나는 `Router` 패턴은 정확히 그 경로와 일치합니다. 전에는 어떤 요청과도 일치하지 않았습니다.

### 확인이 필요한 앱

- 리버스 프록시 뒤에서 `ForwardedHeadersFilter`를 쓰는 앱: 공개 호스트 이름을 등록하지 않으면 421을 받습니다.
- 링크나 클라이언트가 라우트 끝에 슬래시를 붙이는 앱: 그 표기도 등록하세요.

의존성은 추가하지 않았습니다. 모든 JAR에 BSD 3-Clause 및 원본 NanoHttpd 고지를 포함합니다.

## 3.2.1 - 2026-12-31

## English

TinyHttpd 3.2.1 closes the remaining window in which a symbolic link could lead `StaticFileHandler` outside its root. The public API is unchanged.

### Fixed

- **Files**: someone able to create links inside a served directory could swap a link in while a file was being opened and, rarely, have a file outside the root sent. Android now checks the file that was actually opened, and Linux JVMs open it without following links. macOS and Windows JVMs offer neither and keep the 3.2.0 check, which refuses nearly every such attempt.

### Behavior change to check

- On Linux JVMs every directory between the root and a served file must be readable by the server process. Directories with only search permission (mode 0711 owned by another user) can no longer be served from.

### Verified on Android

- On an Android 5.0 emulator (API 21), 3.1.1 refused an address after 32 connections, while the current code served 200 of 200. This confirms the main fix of 3.2.0 on the platform itself. The file check was also exercised on API 21 and API 36 emulators, including from an installed app and on shared storage. No physical device was used.

No dependencies were added. BSD 3-Clause and the original NanoHttpd notices are included in every JAR.

## 한국어

TinyHttpd 3.2.1은 심볼릭 링크를 이용해 `StaticFileHandler`의 루트 밖 파일을 받을 수 있던 남은 틈을 막습니다. 공개 API는 그대로입니다.

### 수정

- **파일**: 서빙하는 디렉터리 안에 링크를 만들 수 있는 사람이 파일을 여는 순간 링크로 바꿔치기하면, 드물게 루트 밖 파일이 전송될 수 있었습니다. 이제 Android에서는 실제로 열린 파일을 확인하고, Linux JVM에서는 링크를 따라가지 않고 엽니다. macOS와 Windows JVM에는 두 방법이 모두 없어 3.2.0의 검사를 유지합니다. 이 검사는 그런 시도를 거의 모두 거부합니다.

### 확인이 필요한 동작 변경

- Linux JVM에서는 루트와 파일 사이의 모든 디렉터리를 서버 프로세스가 읽을 수 있어야 합니다. 들어갈 수만 있는 디렉터리(다른 사용자가 소유한 0711 권한) 안의 파일은 더 이상 서빙하지 않습니다.

### Android에서 확인한 것

- Android 5.0 에뮬레이터(API 21)에서 3.1.1은 32번 연결한 뒤 주소를 거부했고, 현재 코드는 200번 모두 응답했습니다. 3.2.0의 가장 중요한 수정을 실제 플랫폼에서 확인한 것입니다. 파일 검사는 API 21과 API 36 에뮬레이터에서 시험했으며, 설치한 앱과 공유 저장소도 포함합니다. 실기기는 쓰지 않았습니다.

의존성은 추가하지 않았습니다. 모든 JAR에 BSD 3-Clause 및 원본 NanoHttpd 고지를 포함합니다.

## 3.2.0 - 2026-12-30

## English

TinyHttpd 3.2.0 is a security and robustness release. Upgrade from every earlier version, most urgently on Android 5.0 to 6.0. Existing public API is kept; behavior changes are listed below.

### Fixed

- **Android 5.0-6.0**: connections were not released from the per-address limit, so an address was refused with 503 after 32 connections until the server restarted.
- **Timeouts over TLS**: idle, body, drain and closing timeouts now hold for incomplete TLS records. A client that starts a second TLS 1.2 handshake on a connection is disconnected.
- **Clock changes**: setting the system time no longer drops connections or stretches timeouts.
- **Resource shortages**: the acceptor, watchdog and worker pool survive a failed thread start, an out-of-memory error or a logger that throws. Silent new connections no longer keep every worker from queued ones.
- **WebSocket**: messages after `close()` are discarded and the connection ends within seconds; `close()` and server `stop()` no longer wait for a peer that does not read; oversized fragmented messages are refused from their announced length; an `http://` origin is no longer the same origin as an `https://` server.
- **Requests**: invalid control characters in header values, empty transfer codings and invalid hosts in absolute-form targets are answered with 400; the target's host replaces a contradicting `Host` header; chunk extensions are bounded; degenerate `Accept-Encoding` and `X-Forwarded-*` headers no longer cause errors.
- **Bodies**: `minRequestBodyRate` also applies to large reads; multipart parsing takes linear time and handles an unlimited part-header size; `readForm` allocates as data arrives and accepts at most 10,000 fields.
- **Sessions**: a logged-out session cannot return through a concurrent `rotate`; an address at its session limit replaces its oldest anonymous session instead of refusing logins; expiry no longer depends on the wall clock alone.
- **Files and filters**: large directory listings are streamed; a file replaced by a link while opening is not sent; errors after compression started are sent uncompressed; closed event streams are released on the next subscription; `X-Forwarded-For` entries that are not IP addresses are ignored.

### Added

- `WebSocket.queueText`, `queueBinary` and `abort`; `WebSocketHandler.sendTimeout` and `maxQueuedBytes`; `UpgradedConnection.setWriteTimeout`, `getWriteTimeout` and `closeAfter`.
- `minResponseRate` and `maxUpgradedConnectionsPerAddress` server options.
- `StaticFileHandler.serveHidden`, `ForwardedHeadersFilter.allowedHosts`, `AccessLogFilter.logQuery`, `Router.strictTrailingSlash`, `SessionFilter.maxLifetime`.

### Behavior changes to check

- `StaticFileHandler` answers 404 for names starting with `.` (except `/.well-known/`) and for `/file.txt/`. Use `serveHidden(true)` to serve hidden files.
- One client address may hold half of `maxUpgradedConnections`, but at least 8 (8 by default). Raise `maxUpgradedConnectionsPerAddress` behind a reverse proxy.
- `CsrfFilter` checks every method except GET, HEAD, OPTIONS, TRACE, PROPFIND, REPORT and SEARCH.
- `Session.rotate` also renews the CSRF token, and throws `IllegalStateException` if the session was invalidated meanwhile.
- `WebSocket.close` throws `IllegalArgumentException` for codes that may not be sent.
- `outputBufferBytes` must be at least 256.

No dependencies were added. Java 8 bytecode and Android API 21 API checks remain; physical Android device verification is still pending. See the user guide for uploads, proxies and Internet-facing servers. BSD 3-Clause and the original NanoHttpd notices are included in every JAR.

## 한국어

TinyHttpd 3.2.0은 보안과 안정성을 개선한 릴리스입니다. 이전 버전을 쓰고 있다면 모두 업데이트하세요. Android 5.0~6.0에서는 특히 서둘러야 합니다. 기존 공개 API는 유지하며, 달라진 동작은 아래에 적었습니다.

### 수정

- **Android 5.0~6.0**: 끝난 연결이 주소별 제한에서 빠지지 않아, 한 주소가 32번 연결하면 서버를 재시작할 때까지 503을 받던 문제를 고쳤습니다.
- **TLS 시간 제한**: 유휴·바디·잔여 바디·종료 시간 제한이 완성되지 않은 TLS 레코드에도 적용됩니다. 한 연결에서 TLS 1.2 핸드셰이크를 다시 시작하는 클라이언트는 끊습니다.
- **시계 변경**: 시스템 시각을 바꿔도 연결이 끊기거나 시간 제한이 늘어나지 않습니다.
- **자원 부족**: 스레드 시작 실패, 메모리 부족, 예외를 던지는 로거가 있어도 연결 수락·감시·워커 풀이 계속 동작합니다. 아무것도 보내지 않는 새 연결이 모든 워커를 붙잡아 대기 중인 연결을 막지 못합니다.
- **WebSocket**: `close()` 뒤에 온 메시지는 버리고 몇 초 안에 연결을 끝냅니다. `close()`와 서버 `stop()`은 읽지 않는 상대를 기다리지 않습니다. 너무 큰 조각 메시지는 선언된 길이만 보고 거부합니다. `http://` 출처를 `https://` 서버와 같은 출처로 보지 않습니다.
- **요청**: 헤더 값의 제어 문자, 빈 전송 코딩, 절대 형식 대상의 잘못된 호스트는 400입니다. 대상의 호스트와 다른 `Host` 헤더는 대상의 호스트로 바꿉니다. 청크 확장의 크기를 제한합니다. 비정상적인 `Accept-Encoding`과 `X-Forwarded-*` 헤더가 오류를 일으키지 않습니다.
- **바디**: `minRequestBodyRate`가 큰 읽기에도 적용됩니다. multipart 해석은 크기에 비례하는 시간만 쓰며, 파트 헤더 크기를 무제한으로 둬도 동작합니다. `readForm`은 받은 만큼만 메모리를 할당하고 필드를 10,000개까지 받습니다.
- **세션**: 로그아웃한 세션이 동시에 실행된 `rotate`로 되살아나지 않습니다. 주소별 세션 제한에 닿으면 로그인을 거부하는 대신 그 주소의 가장 오래된 익명 세션을 교체합니다. 만료가 시스템 시계에만 의존하지 않습니다.
- **파일과 필터**: 큰 디렉터리 목록을 나눠서 보냅니다. 여는 동안 링크로 바뀐 파일은 보내지 않습니다. 압축을 시작한 뒤의 오류 응답은 압축하지 않습니다. 닫힌 이벤트 스트림을 다음 구독 때 정리합니다. IP 주소가 아닌 `X-Forwarded-For` 값은 무시합니다.

### 추가

- `WebSocket.queueText`, `queueBinary`, `abort`, `WebSocketHandler.sendTimeout`, `maxQueuedBytes`, `UpgradedConnection.setWriteTimeout`, `getWriteTimeout`, `closeAfter`
- 서버 옵션 `minResponseRate`, `maxUpgradedConnectionsPerAddress`
- `StaticFileHandler.serveHidden`, `ForwardedHeadersFilter.allowedHosts`, `AccessLogFilter.logQuery`, `Router.strictTrailingSlash`, `SessionFilter.maxLifetime`

### 확인이 필요한 동작 변경

- `StaticFileHandler`는 `.`으로 시작하는 이름(`/.well-known/` 제외)과 `/file.txt/`에 404로 답합니다. 숨김 파일을 서빙하려면 `serveHidden(true)`를 사용하세요.
- 클라이언트 주소 하나는 `maxUpgradedConnections`의 절반(최소 8개, 기본 설정에서 8개)까지 쓸 수 있습니다. 리버스 프록시 뒤에서는 `maxUpgradedConnectionsPerAddress`를 올리세요.
- `CsrfFilter`는 GET, HEAD, OPTIONS, TRACE, PROPFIND, REPORT, SEARCH를 뺀 모든 메서드를 검사합니다.
- `Session.rotate`는 CSRF 토큰도 새로 만들며, 그사이 세션이 무효화됐으면 `IllegalStateException`을 던집니다.
- `WebSocket.close`는 보낼 수 없는 코드에 `IllegalArgumentException`을 던집니다.
- `outputBufferBytes`는 256 이상이어야 합니다.

의존성은 추가하지 않았습니다. Java 8 바이트코드와 Android API 21 API 검사를 유지하며, Android 실기기 검증은 아직 진행 전입니다. 업로드·프록시·인터넷 노출 설정은 사용 가이드를 참고하세요. 모든 JAR에 BSD 3-Clause 및 원본 NanoHttpd 고지를 포함합니다.

## 3.1.1 - 2026-10-29

## English

TinyHttpd 3.1.1 adds an explicit request-target policy for frameworks such as NaruServe. Existing servers keep their strict defaults. Published 3.1.0 is unchanged.

- Opt in with `TinyHttpd.builder().requestTargetPolicy(RequestTargetPolicy.RAW)`, using `com.snoworca.tinyhttpd.RequestTargetPolicy`.
- RAW handlers read the original path and query through `getRequestURI()` and `getQueryString()`, preserving percent-escape spelling, repeated slashes and malformed encodings for framework-owned validation.
- `getPath()` retains strict decoding and its existing source signature. Invalid RAW paths throw an unchecked `IllegalArgumentException`; before response commitment the engine answers 400, and after commitment it aborts without finishing the body.
- Request-line, Host and HTTP body-framing validation remain enabled. Built-in decoded-path routing and static-file containment remain strict. WebSocket paths are validated before the listener factory and irreversible 101 upgrade.
- No new dependencies. Java 8 bytecode and Android API 21 API checks remain required; physical Android device verification is separate.

Use `com.snoworca:tinyhttpd-core:3.1.1` and optional TinyHttpd modules at the same version. RAW applications must validate paths before routing or filesystem access. The five modules provide binary, sources and Javadoc JARs; project and original NanoHttpd BSD notices are preserved.

## 한국어

TinyHttpd 3.1.1은 NaruServe 같은 프레임워크를 위한 명시적 요청 경로 정책을 추가합니다. 기존 서버의 엄격한 기본값과 배포된 3.1.0은 변경하지 않습니다.

- `com.snoworca.tinyhttpd.RequestTargetPolicy`를 사용해 `.requestTargetPolicy(RequestTargetPolicy.RAW)`로 선택합니다.
- RAW 핸들러는 `getRequestURI()`·`getQueryString()`으로 이스케이프 표기·중복 슬래시·잘못된 인코딩을 포함한 원본을 받아 직접 검증합니다.
- `getPath()`의 엄격한 디코딩과 기존 소스 시그니처는 유지합니다. 잘못된 RAW 경로에는 unchecked `IllegalArgumentException`을 던지며, 엔진은 응답 확정 전에는 400을 보내고 확정 후에는 바디를 완료하지 않고 중단합니다.
- 요청행·Host·HTTP 바디 framing 검사, 기본 라우터·정적 파일의 경로 격리는 유지합니다. WebSocket은 팩터리 호출과 101 업그레이드 전에 경로를 검증합니다.
- 새 의존성을 추가하지 않습니다. Java 8 바이트코드·Android API 21 API 검사를 유지하며 실기기 검증은 별도입니다.

`com.snoworca:tinyhttpd-core:3.1.1`과 같은 버전의 선택 모듈을 사용하십시오. RAW 애플리케이션은 라우팅·파일 접근 전에 경로를 검증해야 합니다. 5개 모듈의 바이너리·소스·Javadoc JAR에 프로젝트 및 원본 NanoHttpd BSD 고지를 보존합니다.

## 3.1.0 - 2026-10-24

## English

TinyHttpd 3.1.0 adds the published contracts required by the NaruServe adapter. It preserves the immutable 3.0.0 release.

- `Request.getHeaderEntries()` exposes every header in received order, preserving duplicate names and their original case. Wrappers delegate it; the default implementation keeps older Request implementations compatible.
- A non-101 response with `Upgrade` and `Connection: Upgrade` now preserves the upgrade offer, including HTTP 426 responses.
- `Response.abort()` cancels the active connection without sending a synthetic error response or completing the body. It supports GET and HEAD, wakes blocked writers, closes SSE owners, and prevents reuse of the cancelled connection. Aborting a completed response does not cancel the next request on a reused connection.
- Body streams and Writers reject writes and flushes after cancellation. `ResponseWrapper` delegates abort; older custom Response implementations inherit a default method that throws `UnsupportedOperationException`.

Use `com.snoworca:tinyhttpd-core:3.1.0` and optional modules at the same version. Published 3.0.0 does not contain these new APIs. Java 8 bytecode and Android API 21 API checks remain in place; physical Android device verification remains pending.

Downloads contain binary, sources and Javadoc JARs for all five modules, plus `SHA256SUMS` and license notices. TinyHttpd independently continues NanoHttpd; BSD 3-Clause and the original NanoHttpd notices remain included in every JAR. Preserve those notices when redistributing.

## 한국어

TinyHttpd 3.1.0은 NaruServe 어댑터에 필요한 계약을 정식 배포합니다. 기존 3.0.0 배포 파일은 변경하지 않습니다.

- `Request.getHeaderEntries()`로 중복 헤더와 원래 이름 표기를 보존하면서 수신 순서대로 모든 헤더를 읽습니다. 래퍼는 호출을 전달하며 기본 메서드는 기존 Request 구현의 호환성을 유지합니다.
- 101 이외의 응답에서 `Upgrade`와 `Connection: Upgrade`를 함께 지정하면 HTTP 426을 포함한 업그레이드 제안을 유지합니다.
- `Response.abort()`는 오류 응답이나 바디 종료를 만들어 보내지 않고 활성 연결을 중단합니다. GET·HEAD, 막힌 쓰기 깨우기, SSE 소유자 종료를 지원하고 중단된 연결의 재사용을 막습니다. 완료된 응답을 중단해도 재사용 연결의 다음 요청은 취소되지 않습니다.
- 중단 후 바디 스트림·Writer의 쓰기와 flush는 실패합니다. `ResponseWrapper`는 중단을 전달하며, 기존 사용자 정의 Response는 `UnsupportedOperationException`을 던지는 기본 메서드를 상속합니다.

`com.snoworca:tinyhttpd-core:3.1.0`과 같은 버전의 선택 모듈을 사용하십시오. 기존에 배포한 3.0.0에는 새 API가 없습니다. Java 8 바이트코드와 Android API 21 API 검사를 유지하며, Android 실기기 검증은 아직 진행 전입니다.

5개 모듈의 바이너리·소스·Javadoc JAR, `SHA256SUMS`, 라이선스 고지를 제공합니다. TinyHttpd는 NanoHttpd를 독립적으로 계승·개선했으며 모든 JAR에 BSD 3-Clause 및 원본 NanoHttpd 고지를 포함합니다. 재배포 시 해당 고지를 보존하십시오.

## 3.0.0 - 2026-10-22

## English

TinyHttpd 3.0.0 is the first TinyHttpd release: a lightweight embedded HTTP server for Java and Android, independently continued from NanoHttpd. It is based on NanoHttpd's `2.3.2-SNAPSHOT` development commit `efb2ebf85a2b06f7c508aba9eaad5377e3a01e81` (2019-07-03), with a rewritten engine and redesigned public API. This is a TinyHttpd version, not an upstream NanoHttpd release.

### Highlights

- No external runtime dependencies; five composable library modules.
- On-demand bounded workers, connection limits, reusable buffers, configurable timeouts, and graceful shutdown.
- HTTP/1.1 keep-alive and chunked bodies; streaming multipart uploads and file downloads with Range and conditional-request support.
- Request/Response/Handler/Filter API, static file serving, method/path routing, optional sessions and CSRF protection.
- SSE, optional WebSocket support, and configurable TLS using the platform's supported protocols and cipher suites.
- Java 8 bytecode; Android API 21 compatibility checks in the build. Physical Android device validation remains pending.

### Downloads and usage

The assets include a binary JAR, sources JAR, and Javadoc JAR for each module:

- `tinyhttpd-core`
- `tinyhttpd-webserver`
- `tinyhttpd-websocket`
- `tinyhttpd-router`
- `tinyhttpd-session`

For a local Java application, put the core JAR and the binary JARs for the optional modules you use on the classpath. Optional modules require the core. Sources and Javadoc JARs are for IDE browsing. See the bilingual README for a runnable tutorial. `SHA256SUMS` covers all download files except itself.

The API package is `com.snoworca.tinyhttpd`. Existing NanoHttpd applications must migrate their code; the old `serve()` API is not compatible. Memory usage depends on configuration, workload, and platform.

### License and provenance

BSD 3-Clause. Each library JAR contains the TinyHttpd license, attribution notice, and unmodified NanoHttpd license under `META-INF/`. The same documents are provided as standalone release assets. Preserve the original copyright notices, conditions, and disclaimers when redistributing source or binaries. NanoHttpd authors include Paul S. Hawke, Jarno Elonen, and Konstantinos Togias. No endorsement by the NanoHttpd organization or its contributors is claimed.

---

## 한국어

TinyHttpd 3.0.0은 Java·Android용 경량 임베디드 HTTP 서버 TinyHttpd의 첫 릴리스입니다. NanoHttpd `2.3.2-SNAPSHOT` 개발 버전의 `efb2ebf85a2b06f7c508aba9eaad5377e3a01e81` 커밋(2019-07-03)에서 출발해 HTTP 엔진과 공개 API를 다시 설계하고 독립적으로 개선했습니다. 이 번호는 TinyHttpd의 버전이며 원본 NanoHttpd의 릴리스 번호가 아닙니다.

### 주요 변경

- 외부 런타임 의존성 없이 필요한 모듈을 조합하는 5개 라이브러리 구성.
- 필요 시 생성하는 워커와 연결 수 상한, 버퍼 재사용, 설정 가능한 타임아웃과 정상 종료 대기.
- HTTP/1.1 keep-alive·청크 전송, 스트리밍 multipart 업로드, Range·조건부 요청을 지원하는 파일 다운로드.
- Request/Response/Handler/Filter API, 정적 파일 서버, 메서드·경로 라우팅, 선택형 세션·CSRF 보호.
- SSE, 선택형 WebSocket, 플랫폼이 지원하는 프로토콜·암호군에 맞춰 설정하는 TLS.
- Java 8 바이트코드와 Android API 21 호환성 빌드 검사. Android 실기기 검증은 아직 진행 전입니다.

### 다운로드와 사용

각 모듈의 바이너리·소스·Javadoc JAR를 제공합니다.

- `tinyhttpd-core`
- `tinyhttpd-webserver`
- `tinyhttpd-websocket`
- `tinyhttpd-router`
- `tinyhttpd-session`

로컬 Java 앱에서는 코어 JAR와 사용하는 선택 모듈의 바이너리 JAR를 클래스패스에 넣으세요. 선택 모듈은 코어에 의존합니다. 소스·Javadoc JAR는 IDE에서 코드를 탐색할 때 사용합니다. 실행 예제는 영문·한국어 README에 있습니다. `SHA256SUMS`에는 자기 자신을 제외한 다운로드 파일의 체크섬이 들어 있습니다.

API 패키지는 `com.snoworca.tinyhttpd`입니다. 기존 NanoHttpd 앱은 코드를 이식해야 하며 기존 `serve()` API와 직접 호환되지 않습니다. 메모리 사용량은 설정·부하·플랫폼에 따라 달라집니다.

### 라이선스와 출처

BSD 3-Clause입니다. 각 라이브러리 JAR의 `META-INF/`에 TinyHttpd 라이선스·출처 고지·수정하지 않은 NanoHttpd 원본 라이선스를 포함했습니다. 같은 문서를 릴리스 첨부 파일로도 제공합니다. 소스·바이너리 재배포 시 원저작권 고지·조건·면책 조항을 유지하세요. NanoHttpd 원저작자에는 Paul S. Hawke, Jarno Elonen, Konstantinos Togias가 포함됩니다. NanoHttpd 조직이나 기여자의 보증·추천을 주장하지 않습니다.
