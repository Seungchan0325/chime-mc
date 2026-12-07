# ChimeMC (`chime-mc`)

> **An ambient, context-aware AI companion plugin for Paper 26.3+ (Java 25)** — chimes into player conversations naturally, sees what you're looking at, proactively searches Minecraft Wiki & the web with zero API keys, and keeps a lightweight detective log.

**Paper 26.3 (Java 25)** 마인크래프트 서버용 오픈AI 호환 LLM AI 친구 플러그인입니다.  
단순 명령어(`/ai`) Q&A 봇이 아니라, **유저끼리 떠드는 채팅에 눈치껏 끼어들고(Ambient Chat), 시선·장비·인벤토리·통계를 실시간으로 읽으며, 무료 마크 위키/웹검색과 미니 탐정 로그까지 통합된** 단일 경량 JAR 플러그인(외부 런타임 의존성 0개)입니다.

---

## 주요 기능

### 1. 대화 · 눈치껏 자율 끼어들기 · 에이전트 하트비트 (Ambient Chat & Heartbeat)
- **자율 관찰 하트비트 (OpenClaw + Generative Agents 패턴)**: 아무도 부르지 않아도 `20초`마다 접속자들의 상태 변화(델타)를 관찰하고, **용암/체력 위기·차원 이동·희귀 바이옴 진입·다이아/고대잔해 획득·제자리 AFK·두 플레이어 조우·5분 이상 채팅 정적** 같은 의미 있는 신호가 감지될 때만 스스로 먼저 말을 겁니다. 별일 없으면 `HEARTBEAT_OK`로 완전 침묵(GPU 낭비·도배 방지).
- **자율 편집 장기 기억 (Letta/MemGPT 패턴, `agent-memory.json`)**: 하트비트 중 AI가 `[[NOTE:플레이어|한줄인상]]`으로 각 유저의 습관·장비·플레이스타일을 조용히 축적하고 `/ai memory`로 열람할 수 있습니다.
- **직접 호출 & 묶어 읽기**: `/ai <질문>` (전체 공개), `/aip <질문>` (나만 보기), 일반 채팅 접두사 (`@ai`, `!ai`, 봇 이름), `1.8초` 채팅 디바운스 + 30초 티키타카 연속 대화, `/ai quiet [분]` 음소거.

### 2. 실시간 인게임 컨텍스트 인식
- **시선 인식 (Gaze)**: 현재 쳐다보는 블록(8m, 좌표 포함) 및 몹/플레이어(10m, 체력 포함)
- **플레이어 상태**: 차원, `X/Y/Z` + 네더↔오버월드 포탈 자동 환산, 바이옴, 시간/날씨, HP/배고픔, 레벨, 포션 버프, 상태(불탐·용암·물속·활공·탑승)
- **장비 & 인벤토리**: 갑옷(알몸/풀셋/인챈트), 양손 아이템, 식량·횃불·광물·엔더진주·토템 개수, 방패·물양동이·겉날개·활 유무
- **누적 통계 & 다른 접속자**: 총/오늘 사망 횟수, 몹 킬, 다이아 채굴 수, 플탐, 다른 접속자들의 정확한 `X/Y/Z`·바이옴·거리·장비·사망 횟수, 서버 TPS

### 3. 실시간 게임 이벤트 리액션
- **사망 드립**: 사망 원인·위치·갑옷·날린 레벨·인벤·누적/오늘 사망 횟수 반영
- **불사의 토템 발동 리액션** (`EntityResurrectEvent`)
- **도전과제(진척도) 리액션** (레시피 해금 제외)
- **접속 브리핑 & 첫 접속 안내 카드** (클릭 가능한 명령어 버튼 제공)

### 4. 완전 무료 선제적 마크 위키 · 웹검색 · 링크 요약 (API 키 불필요)
- **선제적 자동 검색 라우터**: 사실 질문(신규 몹·무기·조합법·26.x 업데이트·외부 정보 등) 감지 시 답변 전에 `WIKI:` / `SEARCH:`를 먼저 판단해 검색 후 답변
- **검색 소스**: 한국어/영어 Minecraft Wiki (`ko.minecraft.wiki`, `minecraft.wiki`), 한국어 위키백과, 구글 뉴스 한국어 RSS
- **채팅 링크 자동 요약**: 유튜브(oEmbed) 및 공개 웹 URL 제목/설명을 안전하게(내부/사설/CGNAT IP 차단) 긁어와 1줄 요약

### 5. 영구 기억 · 지식 학습 · 미니 탐정 로그
- **공용 좌표/메모 (`memos.json`)**: `/ai memo [list|save|del]` 또는 자연어 저장
- **서버 지식·밈·규칙 학습 (`knowledge.json`)**: `/ai teach <주제> <내용>`, `/ai forget <주제>`
- **미니 탐정 로그 (`detective.json`)**: 상자/배럴/셜커/화로 열기, 크리퍼·TNT 폭발(+근처 플레이어), 중요 블록 파괴 최근 80건 자동 기록 (`/ai log`)
- **채팅/사건 영구 기억 (`history.json`)**: 재시작 후에도 최근 대화·사건·오늘 사망 카운트 유지

### 6. 인게임 말투 프리셋 6종 (`/ai style`)
채팅창에서 클릭만으로 즉시 전환 가능하며, `config.yml`에 원하는 프리셋을 자유롭게 추가할 수 있습니다:
- `dc` (디씨 음슴체), `spicy` (매운맛 찐친), `bro` (쿨한 반말 친구), `wiki` (마크 백과사전), `tsundere` (츤데레), `joseon` (사극 양반)

---

## 명령어

| 명령어 | 설명 |
|---|---|
| `/ai <질문>` | 전체 채팅으로 질문 (좌표·시선·인벤 자동 인식) |
| `/aip <질문>` | 질문자 본인만 보이게 비밀 질문 |
| `/ai help` | 클릭 가능한 전체 사용법 카드 표시 |
| `/ai style [프리셋]` | 말투 프리셋 목록 보기 및 즉시 전환 |
| `/ai wiki <검색어>` | 한국어/영어 Minecraft Wiki 실시간 검색 |
| `/ai search <키워드>` | 마크 위키 + 위키백과 + 구글 뉴스 통합 검색 |
| `/ai memo [list\|save\|del]` | 서버 공용 좌표/메모 관리 |
| `/ai teach <주제> <내용>` | 서버 고유 지식·별명·규칙 학습 (`/ai forget <주제>`) |
| `/ai log [개수]` | 최근 미니 탐정 로그 열람 |
| `/ai heartbeat [now\|on\|off\|status]` | 자율 관찰 하트비트 제어 및 즉시 관찰 실행 |
| `/ai memory [clear]` | AI가 스스로 기록한 플레이어 관찰 기억 열람/초기화 |
| `/ai info` | AI가 지금 보고 있는 내 상태 확인 |
| `/ai quiet [분]` | 자율 채팅/리액션 토글 또는 N분 음소거 |
| `/ai status` | LLM 서버 연결·모델·메모·탐정로그 상태 확인 |
| `/ai clear` | 최근 채팅 기억 초기화 |
| `/ai reload` *(OP)* | `config.yml` 및 데이터 무중단 리로드 |

---

## 설치 및 빌드

### 요구 사항
- **Paper 26.3+** (Java 25)
- **OpenAI 호환 LLM 서버**: `llama-server` (`llama.cpp`), Ollama, vLLM, LM Studio, OpenAI 등

### 설치
1. [Releases](https://github.com/Seungchan0325/chime-mc/releases)에서 `ChimeMC-2.1.0.jar`를 다운로드하거나 직접 빌드합니다:
   ```bash
   gradle clean build
   ```
2. `build/libs/ChimeMC-2.1.0.jar`를 서버의 `plugins/` 폴더에 넣고 서버를 시작합니다.
3. 생성된 `plugins/ChimeMC/config.yml`에서 LLM 엔드포인트와 API 키를 입력한 뒤 인게임에서 `/ai reload`를 실행합니다:
   ```yaml
   llm:
     base-url: "http://127.0.0.1:8090/v1"
     api-key: "YOUR_API_KEY"
     model: "auto" # /v1/models에서 현재 로드된 모델 자동 감지
   ```

## License

[MIT](LICENSE)
