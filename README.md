# Kakao Bridge (클린룸)

안드로이드 공기계 전용. 카카오톡 알림을 Tailnet 내부망으로 전달하고, 승인된 답장을 알림 RemoteInput으로 전송합니다.

## 두 가지 버전 (Gradle productFlavors, 2026-12-16 분리)
| | 알림 전용 `notify` | 직접 제어 `control` |
|---|---|---|
| 앱 이름 / 패키지 | Kakao Bridge 알림 / `com.injeolmi.kakaobridge` | Kakao Bridge 직접제어 / `com.injeolmi.kakaobridge.control` |
| 카톡 알림 읽기·답장·방 이름 발송(`/send`) | ✅ | ✅ |
| AccessibilityService | **APK에 아예 없음** (서비스 선언·설정 XML·화면 읽기 코드 전부 제외, 직접 제어 API는 501) | 포함 (설정에서 켜야 동작, 화이트리스트 앱만) |
| 카톡 방 열기/선제 전송, 당근·볼보 화면 읽기 | ❌ | ✅ |

- 패키지가 달라 두 버전을 나란히 설치할 수 있지만, **서버(8765 포트)는 한 번에 하나만** 켜세요. 토큰·인증서도 앱별로 따로 저장됩니다.
- 어느 버전이 떠 있는지는 `GET /health`의 `flavor`/`accessibilityBuiltIn`으로 확인합니다.
- 소스 분리: 공통 코드는 `app/src/main`, 접근성 구현은 `app/src/control`, 알림 전용 스텁은 `app/src/notify`.

## 설계 원칙
- 100% 자체 Kotlin. AccessibilityService는 직접 제어 버전(`control`)에만 들어갑니다(기본 꺼짐, 화이트리스트 앱만)
- NotificationListenerService + RemoteInput 답장
- 패키지 화이트리스트: `com.kakao.talk`만 처리
- 서버는 Tailscale IP(100.64.0.0/10)에만 바인딩. Tailscale IP가 없으면 시작 거부(기본값, 앱에서 끌 수 있으나 비권장)
- Bearer 토큰, Android Keystore(AES-GCM) 암호화 저장, 평문 저장 금지, 상수시간 비교
- **인증 실패 3회 → 30분 Kill Switch 수준 잠금**: 큐·답장 대상 전부 삭제, 모든 요청 503 거부. 해제는 앱에서 Kill Switch를 직접 끄는 수동 복구만 가능. 실패마다 1초·2초 지연
- Kill Switch: 켜면 큐·답장 대상 삭제·서버 중지·알림 처리 중단
- 대화 본문 디스크 저장 금지: 메모리 큐(최대 200건)만 사용

## 답장 방 매핑 (오발송 방지)
- 알림마다 고유 `messageId`를 부여하고, 그 알림의 RemoteInput 액션을 그 ID에만 묶어 저장합니다.
- `POST /reply`는 `messageId` 필수. ID가 없거나, 만료(30분)됐거나, 이미 답장했거나, 알림이 사라졌으면 거부합니다(400/410).
- "가장 최근 알림"으로 대신 답장하는 fallback은 없습니다.
- `room`을 함께 보내면 알림에서 캡처한 방 이름과 다를 때 거부합니다(409).
- 답장 대상은 1회용입니다. 전송 시도 후에는 같은 ID로 다시 보낼 수 없습니다.

## API
- `GET /health` — 상태 확인
- `GET /messages` — 메모리 큐 드레인 (읽으면 비워짐). 각 항목에 `messageId`, `room`, `sender`, `text`, `replyable` 포함
- `POST /reply` — `{"messageId":123,"room":"방이름","text":"답장"}` (`room`은 선택, 보내면 검증)
- 모든 요청: `Authorization: Bearer <토큰>`

## 네트워크 주의 (LTE / Wi-Fi)
- LTE 망은 보통 CGNAT 뒤라 외부에서 공기계로 직접 들어오는 연결이 어렵습니다. 그렇다고 안전하다는 뜻은 아닙니다. 같은 통신사 망·테더링·공용 Wi-Fi에서는 다른 기기가 공기계 IP에 닿을 수 있습니다.
- 그래서 서버는 기본적으로 Tailscale IP에만 바인딩하고, 없으면 시작을 거부합니다. 접속은 항상 Tailnet 경유로 하세요. Tailnet 구간은 WireGuard로 암호화되므로 HTTP 토큰도 그 안에서 보호됩니다.
- 공용 Wi-Fi(카페·호텔 등)에서는 "Tailscale IP 없으면 시작 거부"를 끄지 마세요. 끄면 같은 Wi-Fi의 누구나 포트에 닿을 수 있고, 토큰이 평문 HTTP로 오갑니다.
- 포트포워딩·Funnel 등 Public 인터넷 노출 금지.

## HTTPS (TLS)
- 인증서를 가져오면 HTTP 8765에 더해 **HTTPS 8443** 리스너가 같은 Tailnet IP에 뜹니다. 인증서·비밀번호는 Android Keystore(AES-GCM) 암호화 저장.
- **MagicDNS 이름(`galaxy-tab-s6.<tailnet>.ts.net`)용 공개 인증서는 이 앱이 직접 발급받을 수 없습니다.** Tailscale Android 앱은 인증서 발급 기능이 비활성화돼 있고(serve/cert 미지원), `ts.net` 존은 사용자가 제어할 수 없어 ACME DNS-01도 불가능합니다. 자체 서명 인증서는 공개 신뢰가 아니라 커넥터가 거부합니다.
- 가능한 경로:
  1. **자체 도메인 인증서 가져오기 (앱 내 구현됨)**: 본인 도메인(예: `bridge.example.com`)에 대해 Let's Encrypt DNS-01로 발급 → 공인 DNS A 레코드를 공기계 Tailnet IP(100.x)로 지정(공인 DNS에 사설 IP 등록 가능, 접속은 Tailnet 안에서만 됨) → PKCS#12로 변환해 앱에서 가져오기. 90일 만료라 갱신 때마다 재가져오기 필요.
     ```sh
     certbot certonly --manual --preferred-challenges dns -d bridge.example.com
     openssl pkcs12 -export -inkey privkey.pem -in fullchain.pem -out bridge.p12
     ```
  2. **상시 켜진 PC에서 `tailscale serve` 역프록시 (앱 변경 없음, 자동 갱신)**: PC의 MagicDNS 이름으로 공개 인증서가 자동 발급·갱신되고, PC가 공기계 HTTP로 전달합니다. 단 PC가 꺼지면 끊깁니다.
     ```sh
     tailscale serve --bg --https=8443 http://100.x.x.x:8765
     ```
  3. **tsnet 내장 (DroidPod 방식)**: Go Tailscale을 앱에 내장하면 앱 자체가 Tailnet 노드가 되어 MagicDNS 인증서를 자동 발급받지만, 네트워킹 스택 교체 수준의 대규모 작업이라 현재 앱에는 넣지 않았습니다.

## 빌드
로컬에 Java/Gradle이 없어도 GitHub Actions로 빌드합니다.
1. 이 폴더를 GitHub 저장소에 push
2. Actions 탭 → Build APK → artifact에서 원하는 버전 APK 다운로드
   (`kakao-bridge-notify-debug` / `kakao-bridge-control-debug`)
로컬 빌드: JDK 17 + `gradle assembleNotifyDebug assembleControlDebug`

## 설치/권한 순서 (공기계에서만)
1. APK 설치 (메인 폰 설치 금지)
2. 앱 실행 → "알림 접근 권한 열기" → Kakao Bridge 허용
3. "토큰 새로 생성·저장" → 표시된 토큰을 안전하게 보관 (한 번만 표시)
4. Tailscale 앱 설치·로그인, 공기계를 Tailnet에 연결
5. "서버 시작" → Tailnet IP:8765 로 접속 테스트 (Tailscale IP 없으면 시작 거부됨)
6. 카카오톡 로그인 (기기 2대 제한 유의)

## 보안 원칙
- 공기계 전용, 금융/인증 앱(토스 등) 설치 금지
- 토큰·페어링 코드 공유 금지, 유출 시 토큰 재발급 + Kill Switch
- 인증 실패 3회 잠금에 걸리면 원인을 확인한 뒤 앱에서 Kill Switch를 껐다 켜서 수동 복구
- 답장은 사용자 승인 후에만 전송하는 흐름 권장

## 2026-12-16 개선: 알림 삭제 후 답장 / 방 이름으로 먼저 보내기
- 알림을 지워도 답장 대상(RemoteInput PendingIntent)을 유지합니다. TTL 30분 → 12시간, 같은 messageId로 여러 번 답장 가능. 단, 카카오가 PendingIntent를 취소했거나 재부팅하면 `send_failed`(502)가 나고 대상은 제거됩니다. 실제 카톡에서 삭제 후 발송이 되는지 기기 테스트 필요.
- `GET /rooms`: 살아 있는 답장 대상이 있는 방 목록(방 이름 + 최신 messageId).
- `POST /send {"room":"♡ 나의 그대 ♡","text":"헬로2"}`: 그 방에서 알림이 온 적 있으면 새 메시지 없이 먼저 보낼 수 있습니다. 방 이름 정확히 일치할 때만, 다른 방으로 폴백 없음. 대상 없으면 410.
- 한계: 한 번도 알림이 오지 않은 방/사람에게는 보낼 수 없습니다(접근성 자동화 없이는 불가능). 동명 방이 여럿이면 최신 알림 방으로 갑니다.

## 직접 제어 (AccessibilityService, `control` 버전 전용)
2026-12-16 추가, 같은 날 버전 분리. 알림 전용(`notify`) APK에는 접근성 코드가 들어 있지 않습니다. 직접 제어 버전에서도 사용자가 설정에서 직접 켜야만 동작합니다(기본 꺼짐). DroidPod처럼 앱을 직접 조작하되, 범위를 화이트리스트로 좁혔습니다.

- **화이트리스트 앱만**: 카카오톡(`com.kakao.talk`), 당근(`com.towneers.www`), 볼보 Cars(`se.volvo.vcc`). `accessibility_service_config.xml`의 `packageNames`와 코드 양쪽에서 강제하므로 다른 앱(금융·인증 등) 화면은 이벤트조차 전달되지 않습니다. 앱 추가는 XML+코드 동시 수정 필요.
- **화면 내용은 요청 시에만 반환**: 상시 수집·캐시·디스크 저장 없음. 이벤트에서는 포그라운드 패키지명만 기록.
- **기존 보안 그대로**: Tailnet IP 바인딩 + Bearer 토큰 + 인증 실패 3회 30분 잠금 + Kill Switch(켜면 직접 제어도 중단). 모든 직접 제어 API도 같은 인증 게이트 뒤에 있습니다.
- **카톡 오발송 방지**: 방 이름 정확 일치로 열고, 입력 전·전송 전에 화면에 그 방 이름이 있는지 재검증. 검증 실패 시 타이핑 전에 중단. 방이 채팅 목록에 안 보이면 추측하지 않고 404(`room_not_visible`).

### 직접 제어 API (전부 `Authorization: Bearer <토큰>`)
- `GET /accessibility/status` — `{enabled, foregroundPackage, whitelist}`
- `POST /screen {"package":"se.volvo.vcc","launch":true}` — (선택) 앱 실행 후 화면 텍스트 목록 반환. `launch` 생략 시 현재 포그라운드가 그 앱일 때만. 볼보 충전 상태, 당근 매물 화면 읽기에 사용.
- `POST /app/launch {"package":"com.towneers.www"}` — 화이트리스트 앱 실행
- `POST /app/click {"package":"se.volvo.vcc","text":"충전"}` — 정확히 일치하는 텍스트 요소 클릭(포그라운드가 그 앱일 때만)
- `POST /app/back` — 뒤로가기(화이트리스트 앱 포그라운드일 때만)
- `POST /kakao/open {"room":"♡ 나의 그대 ♡"}` — 카톡 방 열기(알림 이력 없어도 가능, 단 채팅 목록에 보여야 함)
- `POST /kakao/send {"room":"♡ 나의 그대 ♡","text":"헬로2"}` — 방 열고 검증 후 입력·전송. 진짜 선제 발송.

### 켜는 법 (공기계에서)
1. 직접 제어 버전 앱에서 "접근성 설정 열기" → Kakao Bridge 직접 제어 허용. 사이드로드 APK는 먼저 설정 > 앱 > Kakao Bridge 직접제어 > ⋮ > 제한된 설정 허용이 필요할 수 있음.
2. 화면 잠금이 걸리면 조작 불가 — 공기계는 잠금 없음/상시 켜짐 권장.
3. `GET /accessibility/status`로 `enabled:true` 확인.

### 한계·위험
- 접근성은 본질적으로 큰 권한입니다. 토큰이 유출되면 화이트리스트 앱 조작이 가능하므로 토큰 관리·Kill Switch가 더 중요해졌습니다. 금융/인증 앱은 공기계에 설치 금지 원칙 유지.
- 카톡 UI 변경 시 방 열기/전송 버튼 탐지가 깨질 수 있습니다(텍스트 기반 탐지). 전송 버튼 라벨은 전송/보내기/Send 순으로 찾습니다.
- 채팅 목록에서 스크롤해야 보이는 방은 열 수 없습니다(고정하거나 한 번 열어두면 됨).
- 계정 제재 가능성은 알림 방식보다 높습니다. 과도한 자동화 금지.
