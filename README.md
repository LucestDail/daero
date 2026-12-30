# daero (대로)

**열린 대중교통 경로 엔진** — GTFS 표준 데이터로 국내 대중교통(버스·지하철·철도·여객선)
door-to-door 경로를 탐색하는 오픈 API 서버. 자체 **RAPTOR** 알고리즘, **API 키 불필요**, 자가호스팅.

## 빠른 시작
```bash
./start-backend.sh          # 포트 8090 (GTFS 적재 ~30초)
cd backend && ./mvnw test   # 회귀 테스트(미니 GTFS 기반, 운영 데이터 불필요)
```
- GTFS 경로: `application.properties` 의 `daero.gtfs.path`(디렉토리 또는 .zip). 없으면 빈 피드로 기동.
- 웹 UI: 브라우저에서 `http://localhost:8090/` — 지도 클릭 또는 **정류장 이름 검색**으로 출발·도착 지정.
- Docker: `docker compose up -d --build` (스냅샷 `data/timetable.bin` 을 볼륨 마운트). 상세 [`deploy/OPERATIONS.md`](./deploy/OPERATIONS.md).

---

## Open API

Base URL: `https://daero.duckdns.org` (공개 서버) · 자가호스팅은 `http://<host>:8090`  ·  인증: **없음(공개)**  ·  응답: `application/json; UTF-8`

### 외부에서 쓰는 분께
- **User-Agent 에 서비스 이름과 연락처를 넣어 주세요.** 예: `User-Agent: my-commute-app/1.2 (+https://example.com; dev@example.com)`.
  문제가 생겼을 때 막기 전에 먼저 연락드릴 수 있어요. `Go-http-client`·`python-requests` 같은 기본값은 누군지 알 수 없어요.
- 대량으로 부를 때는 같은 질의를 반복하지 말고 결과를 저장해 쓰세요. 서버도 같은 질의를 3분 동안 캐시해요(아래).
- 쿼리 값(한글 등)은 URL 인코딩해서 보내 주세요. 인코딩하지 않으면 400 이에요.
- 문의: lucestdail@kakao.com

### `GET /api/plan/coords` — 좌표 door-to-door 경로
| 파라미터 | 타입 | 설명 |
|---|---|---|
| `fromLat`, `fromLon` | double | 출발 좌표 |
| `toLat`, `toLon` | double | 도착 좌표 |
| `time` | string | 출발 시각 `HH:MM` (미지정 시 현재 시각 KST) |
| `date` | string | 출발 날짜 `YYYY-MM-DD` 또는 `YYYYMMDD` (미지정 시 오늘 KST, 2017~2030년). 평일·토요일·휴일(일요일·공휴일)을 가려요 |
| `alternatives` | int | 대안 경로 수 0~10 (기본 1). 파레토 경로로 모자라면 이미 쓴 주요 노선을 빼고 더 찾아 채워요(`다른 노선`, 서버가 붐비면 건너뜀) |

- 좌표는 소수 4자리(약 11m)로 반올림해서 계산해요.
- **결과 캐시**: 같은 질의(반올림한 좌표, 출발 시각의 분, 날짜, `alternatives`)는 3분 동안 저장한 결과로 답하고 `"cached": true` 를 붙여요.
  실시간 도착(`realtimeMin`)은 캐시하지 않고 응답할 때마다 새로 붙여요.

```jsonc
{
  "found": true,
  "queryMs": 140,
  "tag": "추천", "departure": "09:00", "arrival": "09:29",
  "durationMin": 29, "transfers": 1, "estimatedFareKrw": 1350,
  "modes": ["BUS"],
  "legs": [
    { "mode": "BUS", "route": "262", "from": "서울역버스환승센터", "to": "종로2가",
      "depart": "09:01", "arrive": "09:07", "min": 6,
      "fromLat": 37.55, "fromLon": 126.97, "toLat": 37.57, "toLon": 126.98 }
  ],
  "options": [ /* 추천 / 지하철·철도 우선 / 환승 최소 — 각 객체는 위와 동일 구조 + tag */ ]
}
```
- `mode`: `BUS` | `SUBWAY` | `RAIL` | `AIR` | `FERRY` | `WALK`
- `options`: 트레이드오프가 다른 대안 경로 목록(추천·지하철철도 우선·환승 최소). 최상위 필드는 추천 경로와 동일(하위호환).
- 날짜(2026-12-21~): `date`(조회 날짜), `day`(`평일`·`토요일`·`일요일`·공휴일 이름), `dayType`(`weekday`·`saturday`·`holiday`).
  주말·공휴일이면 `timetableNote` 로 어떤 시각표를 썼는지 알려 줘요. 도시철도는 그날 시각표, 버스는 평일 시각표예요.
- 대중교통 leg 에는 `fromStopId`·`toStopId` 가 있어요.
- **철도 구간(`RAIL`)**: 그날 실제 열차(TAGO 열차정보)와 출발 시각(3분 안)으로 맞춰 `trainNo`·`trainGrade`·`fareKrw`(어른 운임)를 붙여요.
  그 시각 열차가 그날 없으면 `trainCheck` 와 그 뒤 첫 열차 두 편(`nextTrains`)을 붙이고, 확인된 대안이 있으면 그것을 추천으로 올려요.
  모든 철도 구간의 운임을 알면 `estimatedFareKrw` 에 더하고 `railFareKrw`·`fareNote` 를 붙여요. 3초 안에 못 받으면 빼고, 그 응답은 캐시하지 않아요.

### `GET /api/plan` — 정류장 ID 간 경로
`fromStop`, `toStop`(정류장 ID), `time`, `date`. 응답은 위와 동일.

### `GET /api/plan/search?q=이름&limit=20` — 정류장 검색
### `GET /api/plan/near?lat=&lon=&radius=800` — 좌표 근처 정류장(모드 접두어 포함)
### `GET /api/realtime?cityCode=&nodeId=` — 실시간 버스 도착(TAGO)
정류소의 실시간 도착(`arrivals[]`: `routeNo`·`routeType`·`stopsLeft`·`etaSec`·`etaMin`). BIS 커버 도시만 제공. 인증키(`TAGO_KEY`) 미설정 시 비활성(경로탐색은 정상).
`status` 로 결과를 구분해요: `ok`(도착 정보 있음) · `no_arrivals`(정상 응답, 다가오는 버스 없음) · `error`(원본 조회 실패, 직전 캐시가 있으면 그 목록) · `disabled`.

**경로 응답의 실시간 부착**: 추천 경로의 첫 대중교통이 버스면 그 leg 에 `realtimeMin`·`realtimeSec`·`realtimeStopsLeft` 를 붙여요.
- 서울(도시코드 11)은 서울시 버스도착 API(`SEOUL_BUS_KEY`), 경기(31…, 서울·인천으로 적힌 `GGB` 번호 포함)·울산(26)은 그 지역 API를 디지털융합플랫폼으로(`KOREACONNECT_API_KEY`), 그 밖은 TAGO. 경기·울산도 키가 없거나 실패하면 TAGO로 물어요. 울산은 `routeType`이 비어 있을 수 있어요.
- 요청 출발 시각이 **지금 ±30분 안일 때만** 붙여요. 미래·과거 조회에는 붙이지 않아요.
- 1.5초 안에 못 받으면 실시간 없이 응답해요(2026-12-21 0.9초 → 1.5초: 시도의 45%가 0.9초를 넘겨 빠졌어요). 원본이 연속 5번 실패하면 60초 동안 부르지 않아요.
- 같은 정류장을 60초 안에 누가 받아 뒀으면 기다리지 않고 그 결과를 지난 시간만큼 당겨 붙여요(`realtimeAgeSec`). 15초가 지난 결과면 뒤에서 새로 받아 둬요(2026-12-22, `daero.realtime.share-ms`).
### `GET /api/gtfs/stats` · `GET /api/gtfs/timetable` — 적재/빌드 상태
`stats` 에는 `realtime`(조회·성공·버스 없음·정류장 모름·실패·늦음·차단 수, 기동 후 누적), `railFare`(열차 조회·맞춤·그날 없음), `planCache`(크기·적중),
`dayTypes`(요일별 패턴 유무)·`holidays`(아는 공휴일 수)가 들어 있어요. `timetable` 의 `patternsByDays` 는 평일만·토요일만·휴일만·모든 요일 패턴 수예요.

### 에러 응답 · 레이트리밋
오류 시 일관된 JSON `{ "error": "코드", "message": "설명" }`.

| 상태 | error | 조건 |
|---|---|---|
| 400 | `missing_parameter` / `invalid_parameter` / `invalid_input` | 파라미터 누락 / 타입 오류 / 값 검증 실패(좌표 범위·time 형식·빈 검색어) |
| 400 | `unknown stopId` / `no nearby stops` | 없는 정류장 ID / 출발·도착 1.2km 안에 정류장 없음(`srcStops`·`dstStops` 함께) |
| 400 | `bad_request` | URL 인코딩하지 않은 쿼리 등 요청 자체를 읽을 수 없음 |
| 404 / 405 | `not_found` / `method_not_allowed` | 없는 주소 / GET 외 메서드 |
| 429 | `rate_limited` | IP당 요청 한도 초과(`Retry-After` 후 재시도) |
| 503 | `server_busy` / `timetable not built` | 동시 경로탐색 혼잡(대기 초과) / 기동 직후 시간표 적재 중 |

공개 API 보호를 위해 **IP당 레이트리밋**(토큰버킷, 지속 초당 2건 + 순간 120건)과 **동시 경로탐색 상한**(CPU·메모리 보호)이 적용됩니다.
IP 는 프록시(nginx)가 넣는 `X-Real-IP` 로 셉니다. `X-Forwarded-For` 는 보지 않아요(클라이언트가 바꿀 수 있어서).

---

## 배포 메모
- **API 키 불필요(사용자 쪽).** 경로탐색은 로컬 GTFS/스냅샷만 써요. 실시간 도착·철도 열차 확인·공휴일 갱신만 무료 공공 API(TAGO `TAGO_KEY` — 버스도착·열차정보·특일 정보, 서울시 버스 `SEOUL_BUS_KEY`, 경기·울산 버스 `KOREACONNECT_API_KEY`)를 부르고, 키가 없으면 그것만 꺼져요(공휴일은 함께 넣은 2025~2027 목록). 지도 타일·Leaflet 은 클라이언트가 OpenStreetMap 공개 타일에서 로드.
- **응답**: 엔진 시간 p50 ~270ms·p95 ~560ms(2026-12-20 운영 실측). 같은 질의는 캐시로 수 ms. 인메모리 → 수평 확장 용이.
- **남용 방어 내장**: IP당 레이트리밋(토큰버킷)·동시 경로탐색 상한·입력 검증·전역 예외 처리 포함. 헬스 워치독(systemd 타이머)이 무응답 시 자동 재시작.
- **운영 가이드**: 배포·워치독·인증서 자동갱신·백업/복구 절차는 [`deploy/OPERATIONS.md`](./deploy/OPERATIONS.md).

### 운영 배포 (jar + prebuild 스냅샷)
전국 GTFS를 매번 파싱하면 기동 메모리 피크(~3GB)가 크다. 대신 **Timetable을 한 번 빌드해
바이너리 스냅샷(`data/timetable.bin`, ~206MB)** 으로 저장 → 운영 서버는 이 파일만 로드한다.
스냅샷은 **플랫폼 무관**(JVM 표준 포맷, OS·아키텍처 상관없이 동일 로드).

**빌드(여유 머신에서 1회)**
```bash
# 요일별 도시철도 GTFS 를 덧붙여 빌드(맥 16GB 약 30초)
java -Xmx10g -jar backend/target/daero-backend-*.jar --daero.gtfs.path=data/pt_gtfs_2025.zip \
     --daero.gtfs.overlay=data/subway_daytypes_2025.zip --daero.timetable.bin=data/timetable.bin
./start-backend.sh                       # (덧붙임 없이) GTFS로 빌드 → data/timetable.bin 생성
cd backend && ./mvnw clean package -DskipTests   # 실행 jar 생성(target/*.jar)
```
**배포**
- jar(`backend/target/daero-backend-*.jar`, ~21MB)와 스냅샷(`data/timetable.bin`, ~206MB)을 서버로.
- 스냅샷은 100MB 초과라 git 커밋 불가 → **GitHub Release 자산**으로 배포 권장.

**운영 실행 (jar, 저메모리)**
```bash
./run.sh              # java -jar, 기본 -Xmx700m (스냅샷 로드 → GTFS 불필요)
XMX=900m ./run.sh     # 2GB 인스턴스 권장값
```
**실측(전국 2024 스냅샷, 2026-12-20 로컬, 동시 경로탐색 4)**: 스냅샷 로드 ~2초.
- 살아 있는 힙: 적재 직후 ~330MB, 경로 1,400건·캐시 1,000개 뒤 Full GC 후 ~510MB.
- `-Xmx900m` → 부하 중 RSS ~1.1GB → **2GB 인스턴스 권장값**(`start-prod.sh`·Docker 기본).
- `-Xmx1500m` 은 G1 이 힙을 1.4GB 까지 키워 RSS ~1.6GB → 2GB 서버에서 스왑이 났어요(600MB).
- 2025 스냅샷(2026-12-20 운영 반영): 600건 부하 뒤 GC 후 힙 ~550MB, 서버 RSS ~800MB·스왑 80MB.
- `-Xmx700m` 은 여유가 1.4배뿐이라 1GB 인스턴스·저트래픽에서만.

## 데이터
- GTFS 표준(정류장·노선·운행·시각표·환승). 출처는 공개 GTFS(예: 국가교통DB 전국, 지자체).
- 연 단위 스냅샷(정적) 기반 — 실시간 지연은 미반영, "예상 경로·소요시간" 용도.
- **원본은 평일 하루.** KTDB 전국 GTFS 는 «2025년 3월 평일 1일»을 모든 요일로 적은 것이에요(설명서 6절).
- **도시철도 요일별 시각표(2026-12-21~)**: TAGO 지하철역별 시간표(평일·토·일)로 토요일·휴일 운행을 만들어 덧붙여요
  ([`tools/subway-daytypes`](./tools/subway-daytypes/README.md)). 도시철도 운행 12,489개 중 10,538개(84%)가 요일을 가려요.
  KTDB 에 빠진 7호선 하행 평일 열차(16시 전 전부)도 TAGO 평일 시간표로 채웠어요. 9호선 급행은 평일만, 2호선 지선은 서울교통공사 시간표로 해요.
  검증한 23개 역·방향에서 휴일 «다음 열차까지 기다림» 오차가 평균 2.47분 → 1.19분이에요.
- **버스 주말 감회**: 경기·대전·부산·창원·청주 노선정보의 평일·토·일 배차 비율만큼 토·휴일 운행을 고르게 빼요
  ([`tools/bus-daytypes`](./tools/bus-daytypes/README.md)). 시각은 그대로, 운행별 요일 비트로 가려요. 서울 등 원천이 없는 곳은 평일 그대로예요.
- 공휴일은 한국천문연구원 특일 정보(대체·임시 공휴일 포함)로 정하고 일요일 시각표를 써요.
- 요금은 도시 통합요금 근사 + 철도는 그날 열차의 어른 운임(TAGO). 항공 요금은 빠져요. 경로선은 정류장 직선(선형 데이터 없음).

## 스택
Java 17 · Spring Boot 3.2 (Maven) · Leaflet(정적 페이지, 빌드 없음) · Docker. 회귀 테스트 `./mvnw test`. 설계·진행: [`PLAN.md`](./PLAN.md).

## 라이선스
**듀얼 라이선스** — 오픈소스는 **AGPL-3.0**([`LICENSE`](./LICENSE)), 상용은 별도 계약.
자세한 내용: [`LICENSING.md`](./LICENSING.md). (AGPL: 네트워크 서비스로 제공 시 소스 공개 의무)

## 데이터·지도 출처 표기
- 지도 타일: © OpenStreetMap 기여자.
- 대중교통 데이터: 공개 GTFS 데이터 제공처 표기 준수.
