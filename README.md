<div align="center">

<img src="https://capsule-render.vercel.app/api?type=waving&color=gradient&customColorList=12,20,24&height=220&section=header&text=RailTrack%20India&fontSize=58&fontColor=ffffff&animation=fadeIn&fontAlignY=36&desc=Backend%20API%20%C2%B7%20Live%20Tracker%20%2B%20RailAI&descSize=20&descAlignY=58" alt="RailTrack India Backend" width="100%"/>

<img src="https://readme-typing-svg.demolab.com?font=Fira+Code&weight=600&size=20&pause=1200&color=38BDF8&center=true&vCenter=true&width=720&lines=%F0%9F%9A%86+Live+Indian+Railway+tracking;%F0%9F%A4%96+RailAI+assistant+powered+by+Gemini;%F0%9F%94%90+Secured+with+Spring+Security+%2B+JWT;%E2%9A%A1+PostgreSQL+%2B+Redis+%2B+Docker" alt="Typing animation"/>

<br/>

![Java](https://img.shields.io/badge/Java-17-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.3.2-6DB33F?style=for-the-badge&logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?style=for-the-badge&logo=postgresql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7-DC382D?style=for-the-badge&logo=redis&logoColor=white)
![JWT](https://img.shields.io/badge/Auth-JWT-000000?style=for-the-badge&logo=jsonwebtokens&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-Compose-2496ED?style=for-the-badge&logo=docker&logoColor=white)
![Swagger](https://img.shields.io/badge/OpenAPI-Swagger_UI-85EA2D?style=for-the-badge&logo=swagger&logoColor=black)

### 🚆 Indian Railway Live Tracker + RailAI : Backend Service

[🌐 Live App](https://railway-tracking-frontend.vercel.app/) ·
[🎨 Frontend Repo](https://github.com/ashrithBalaji456/Railway_Tracking_Frontend) ·
[💻 Backend Repo](https://github.com/ashrithBalaji456/Railway_Tracking_Backend)

</div>

---

## 📑 Table of Contents

1. [Overview](#-overview)
2. [System Architecture](#-system-architecture)
3. [Tech Stack](#-tech-stack)
4. [Workflow Charts](#-workflow-charts)
5. [Data Charts](#-data-charts)
6. [Project Structure](#-project-structure)
7. [Environment Variables](#-environment-variables)
8. [Getting Started](#-getting-started)
9. [API Documentation](#-api-documentation)
10. [Deployment](#-deployment)
11. [Security Notes](#-security-notes)
12. [Roadmap & TODOs](#-roadmap--todos)

---

## 🌟 Overview

**RailTrack India Backend** (Maven artifact `railtracker`, described in `pom.xml` as *"Indian Railway Live Tracker + RailAI"*) is the REST API behind the RailTrack India web app.

It is responsible for:

| Capability | How it is provided |
|---|---|
| 🚉 Live train data | Calls the **RailRadar** API (`RAILRADAR_BASE_URL`) with an API key |
| 🤖 RailAI assistant | Calls Google's **Gemini** model through `GEMINI_API_URL` |
| 🔐 Authentication | **Spring Security** + **JWT** (jjwt 0.12.5) |
| 💾 Persistence | **PostgreSQL** via Spring Data JPA |
| ⚡ Caching / fast storage | **Redis** (optional, per `.env.example`) |
| 📖 API docs | **springdoc-openapi** Swagger UI |
| ❤️ Health & metrics | **Spring Boot Actuator** |

---

## 🏗 System Architecture

```mermaid
flowchart LR
    U([👤 User Browser]) -->|HTTPS| FE[⚛️ Frontend<br/>Vercel]
    FE -->|REST + JWT<br/>CORS: FRONTEND_URL| API

    subgraph BE [🖥 Backend : Spring Boot 3.3.2 / Java 17]
        direction TB
        API[🌐 REST Controllers<br/>spring-boot-starter-web]
        SEC[🔐 Spring Security<br/>+ JWT filter]
        VAL[✅ Bean Validation]
        JPA[🗃 Spring Data JPA]
        WC[📡 WebClient<br/>spring-boot-starter-webflux]
        ACT[❤️ Actuator]
        DOC[📖 Swagger UI]
        API --> SEC --> VAL
        VAL --> JPA
        VAL --> WC
    end

    JPA --> PG[(🐘 PostgreSQL)]
    API -.optional cache.-> RD[(⚡ Redis)]
    WC -->|API key| RR[🚉 RailRadar API]
    WC -->|API key| GM[🤖 Gemini API]

    classDef store fill:#0b3b5c,stroke:#38bdf8,color:#fff;
    classDef ext fill:#3b2a07,stroke:#f59e0b,color:#fff;
    class PG,RD store;
    class RR,GM ext;
```

> ℹ️ The boxes inside the backend map to dependencies declared in `pom.xml`. The exact controller/service class names are in `src/` (see [TODOs](#-roadmap--todos)).

---

## 🧰 Tech Stack

| Layer | Technology | Version / Source |
|---|---|---|
| Language | Java | 17 (`pom.xml`) |
| Framework | Spring Boot | 3.3.2 (`pom.xml` parent) |
| Web | `spring-boot-starter-web` | managed by Boot |
| Reactive HTTP client | `spring-boot-starter-webflux` | managed by Boot |
| Security | `spring-boot-starter-security` | managed by Boot |
| Validation | `spring-boot-starter-validation` | managed by Boot |
| ORM | `spring-boot-starter-data-jpa` | managed by Boot |
| Cache / KV | `spring-boot-starter-data-redis` | managed by Boot |
| Monitoring | `spring-boot-starter-actuator` | managed by Boot |
| JWT | `jjwt-api / impl / jackson` | 0.12.5 |
| API docs | `springdoc-openapi-starter-webmvc-ui` | 2.5.0 |
| Database | PostgreSQL driver (runtime) | Docker image `postgres:16-alpine` |
| In-memory DB | H2 | declared in `pom.xml` (no scope set) |
| Testing | `spring-boot-starter-test`, `spring-security-test` | test scope |
| Build | Maven Wrapper (`mvnw`, `mvnw.cmd`) | included |
| Containers | Dockerfile + `docker-compose.yml` | included |

---

## 🔄 Workflow Charts

> 📌 **How to read these:** Diagrams 1, 2 and 6 are taken directly from `docker-compose.yml` / `.env.example`. Diagrams 3, 4 and 5 show the *standard flow implied by the declared dependencies*. Please verify them against your actual controllers and adjust endpoint names.

### 1️⃣ Docker Compose Startup Order

```mermaid
sequenceDiagram
    autonumber
    participant D as 🐳 docker compose up
    participant PG as 🐘 postgres (16-alpine)
    participant RD as ⚡ redis (7-alpine)
    participant BE as 🖥 backend (:8080)

    D->>PG: start container
    D->>RD: start container
    loop every 5s (max 5 retries)
        D->>PG: pg_isready -U postgres -d railtrack_db
        D->>RD: redis-cli ping
    end
    PG-->>D: healthy ✅
    RD-->>D: healthy ✅
    D->>BE: start (depends_on: service_healthy)
    BE->>PG: JDBC connect (railtrack_db)
    BE->>RD: connect (redis:6379)
    BE-->>D: listening on 8080 🚀
```

### 2️⃣ Container Network Topology

```mermaid
flowchart TB
    subgraph HOST [💻 Host Machine]
        P8080[":8080"]
        P5432[":5432"]
        P6379[":6379"]
    end
    subgraph NET [🌉 Docker network: railtracker-net bridge]
        B[railtracker-backend]
        P[railtracker-postgres]
        R[railtracker-redis]
    end
    subgraph VOL [💽 Named Volumes]
        V1[(postgres_data)]
        V2[(redis_data)]
    end
    P8080 --- B
    P5432 --- P
    P6379 --- R
    B --> P
    B --> R
    P --- V1
    R --- V2
```

### 3️⃣ JWT Authentication Flow *(conceptual)*

```mermaid
sequenceDiagram
    autonumber
    actor U as 👤 User
    participant FE as ⚛️ Frontend
    participant SEC as 🔐 Security Filter
    participant API as 🌐 Controller
    participant DB as 🐘 PostgreSQL

    U->>FE: Enter credentials
    FE->>API: POST login request
    API->>DB: Load user & verify password
    DB-->>API: User record
    API-->>FE: 200 + signed JWT
    Note over FE: Token stored client-side

    U->>FE: Open protected page
    FE->>SEC: Request + Authorization: Bearer <JWT>
    alt valid token
        SEC->>API: authenticated request
        API-->>FE: 200 data
    else invalid / expired
        SEC-->>FE: 401 / 403
    end
```

### 4️⃣ Live Train Tracking Flow *(conceptual)*

```mermaid
flowchart TD
    A([📱 User searches a train]) --> B[Frontend calls Backend API]
    B --> C{JWT valid?}
    C -- No --> X[❌ 401 Unauthorized]
    C -- Yes --> D[Validate input params]
    D --> E{Cached in Redis?}
    E -- Yes --> H[Return cached response ⚡]
    E -- No --> F[WebClient → RailRadar API<br/>using RAILRADAR_API_KEY]
    F --> G{RailRadar OK?}
    G -- No --> Y[⚠️ Error response]
    G -- Yes --> I[Map to response DTO]
    I --> J[(Store in Redis<br/>if caching is enabled)]
    J --> H
    H --> K([🗺 Frontend renders live position])
```

> Redis is marked *optional* in `.env.example`, so the cache branch may not be wired for every endpoint. Confirm in code.

### 5️⃣ RailAI (Gemini) Assistant Flow *(conceptual)*

```mermaid
sequenceDiagram
    autonumber
    actor U as 👤 User
    participant FE as ⚛️ Frontend
    participant API as 🖥 Backend
    participant RR as 🚉 RailRadar
    participant GM as 🤖 Gemini (gemini-2.5-flash)

    U->>FE: Ask a railway question
    FE->>API: POST chat message (JWT)
    opt context needed
        API->>RR: fetch relevant live data
        RR-->>API: train info
    end
    API->>GM: generateContent (GEMINI_API_KEY)
    GM-->>API: AI answer
    API-->>FE: formatted reply
    FE-->>U: Show answer 💬
```

### 6️⃣ Configuration Resolution & Deployment Pipeline

```mermaid
flowchart LR
    DEV[👨‍💻 Developer] -->|git push main| GH[(GitHub)]
    GH -->|auto deploy| FEH[▲ Vercel<br/>Frontend]
    GH -->|auto deploy / Docker| BEH[☁️ Backend host<br/>Render per .env.example]
    ENV[🔑 Environment Variables<br/>PORT · DATABASE_URL · REDIS_URL<br/>JWT_SECRET · API keys] --> BEH
    BEH --> PGC[(Managed PostgreSQL)]
    BEH --> RDC[(Managed Redis)]
    FEH -->|HTTPS + CORS| BEH
```

> The `.env.example` comments mention **Render**, so Render is shown as the backend host. If you deploy elsewhere, change this node.

---

## 📊 Data Charts

All numbers below were counted directly from the repository files, not estimated.

### 📦 `pom.xml` dependencies by category (15 total)

```mermaid
pie showData title Maven dependencies by category
    "Spring Boot runtime starters" : 7
    "JWT (jjwt)" : 3
    "Databases (PostgreSQL, H2)" : 2
    "Testing" : 2
    "API docs (springdoc)" : 1
```

### 🔑 Environment variables by group (14 total)

```mermaid
pie showData title .env.example variables by group
    "Redis" : 4
    "Database" : 3
    "Server and CORS" : 2
    "RailRadar API" : 2
    "Gemini API" : 2
    "JWT" : 1
```

### 📈 Same data as a bar chart

```mermaid
xychart-beta
    title "Environment variables per group"
    x-axis ["Redis", "Database", "Server", "RailRadar", "Gemini", "JWT"]
    y-axis "Count" 0 --> 5
    bar [4, 3, 2, 2, 2, 1]
```

### 🐳 Docker Compose services

| Service | Image | Host Port | Health Check | Volume |
|---|---|---|---|---|
| `backend` | built from `Dockerfile` | `8080` | waits for DB + Redis healthy | none |
| `postgres` | `postgres:16-alpine` | `5432` | `pg_isready` every 5s, 5 retries | `postgres_data` |
| `redis` | `redis:7-alpine` | `6379` | `redis-cli ping` every 5s, 5 retries | `redis_data` |

### 🧩 Feature map

```mermaid
mindmap
  root((RailTrack<br/>Backend))
    Auth
      Spring Security
      JWT tokens
    Data
      PostgreSQL
      Spring Data JPA
      Redis
    Integrations
      RailRadar live data
      Gemini RailAI
    Ops
      Docker Compose
      Actuator health
      Swagger UI
      Maven Wrapper
```

> 📉 **Not included on purpose:** language-percentage charts, commit-activity charts and API latency charts. I could not read that data, and inventing it would be misleading. Section [Roadmap & TODOs](#-roadmap--todos) explains how to add real ones.

---

## 📁 Project Structure

Root files confirmed from the repository:

```text
Railway_Tracking_Backend/
├── .mvn/wrapper/          # Maven wrapper config
├── src/                   # Application source (main + test)
├── .dockerignore
├── .env.example           # Environment variable template
├── .gitignore
├── Dockerfile
├── docker-compose.yml     # backend + postgres + redis
├── mvnw                   # Maven wrapper (Unix)
├── mvnw.cmd               # Maven wrapper (Windows)
├── pom.xml                # Spring Boot 3.3.2, Java 17
└── system.properties      # Platform runtime config
```

<!-- TODO: expand src/ tree (controller, service, repository, model, security, config) from your actual packages -->

---

## 🔑 Environment Variables

Copy `.env.example` and fill in your own values.

| Variable | Purpose | Notes |
|---|---|---|
| `PORT` | Server port | Default `8080` locally |
| `FRONTEND_URL` | Allowed CORS origins | Comma-separated, e.g. production + `http://localhost:5173` |
| `DATABASE_URL` | PostgreSQL connection | Accepts `postgres://…` or `jdbc:postgresql://…` |
| `DATABASE_USERNAME` | DB user | |
| `DATABASE_PASSWORD` | DB password | |
| `REDIS_URL` | Redis connection URL | Optional |
| `REDIS_HOST` | Redis host | Optional, default `localhost` |
| `REDIS_PORT` | Redis port | Optional, default `6379` |
| `REDIS_PASSWORD` | Redis password | Optional |
| `JWT_SECRET` | JWT signing key | Base64, minimum 256 bits |
| `RAILRADAR_API_KEY` | RailRadar auth | Required for live data |
| `RAILRADAR_BASE_URL` | RailRadar endpoint | `https://api.railradar.in/v1` in template |
| `GEMINI_API_KEY` | Gemini auth | Required for RailAI |
| `GEMINI_API_URL` | Gemini endpoint | Template uses `gemini-2.5-flash` |

---

## 🚀 Getting Started

### Prerequisites

- JDK **17**
- Docker + Docker Compose (for the one-command setup)
- A RailRadar API key and a Gemini API key

### Option A: Docker Compose (recommended)

```bash
git clone https://github.com/ashrithBalaji456/Railway_Tracking_Backend.git
cd Railway_Tracking_Backend

# provide your keys (compose reads these from your shell or a .env file)
export RAILRADAR_API_KEY=your_key
export GEMINI_API_KEY=your_key
export JWT_SECRET=$(openssl rand -base64 32)

docker compose up --build
```

The API will be available at `http://localhost:8080`.

### Option B: Run locally with Maven

```bash
cp .env.example .env     # then edit values
# make sure PostgreSQL (and optionally Redis) are running, then:
./mvnw spring-boot:run   # Windows: mvnw.cmd spring-boot:run
```

### Run tests

```bash
./mvnw test
```

---

## 📖 API Documentation

`springdoc-openapi-starter-webmvc-ui` 2.5.0 is installed, so interactive docs should be served at:

| Resource | Typical default path |
|---|---|
| Swagger UI | `http://localhost:8080/swagger-ui.html` |
| OpenAPI JSON | `http://localhost:8080/v3/api-docs` |
| Health | `http://localhost:8080/actuator/health` |

> ⚠️ These are the springdoc / Actuator defaults. Your security config or properties may change them, so please verify against the running app.

### Endpoint reference

| Module | Method | Path | Auth | Description |
|---|---|---|---|---|
| **Auth** | `POST` | `/api/v1/auth/register` | ❌ | User registration with username, email, password |
| **Auth** | `POST` | `/api/v1/auth/login` | ❌ | User login returning JWT Bearer token |
| **Auth** | `GET` | `/api/v1/auth/me` | ✅ | Current authenticated user profile |
| **Trains** | `GET` | `/api/v1/trains` | ❌ | Search trains by name or number |
| **Trains** | `GET` | `/api/v1/trains/catalog` | ❌ | Retrieve compact synchronized train catalog string |
| **Trains** | `GET` | `/api/v1/trains/sync-status` | ❌ | Check 24-hour compressed train catalog sync status |
| **Trains** | `GET` | `/api/v1/trains/local/cities` | ❌ | List suburban rail cities & active train counts (24h cached) |
| **Trains** | `GET` | `/api/v1/trains/local` | ❌ | Search Mumbai/Kolkata/Chennai/Hyderabad suburban locals (24h cached) |
| **Trains** | `GET` | `/api/v1/trains/local/station` | ❌ | On-demand 24h-cached Local/MEMU/DEMU/Passenger trains for any Indian station |
| **Trains** | `GET` | `/api/v1/trains/local/search` | ❌ | Search MEMU/DEMU/EMU/Passenger trains across local catalog (0 API calls) |
| **Trains** | `GET` | `/api/v1/trains/{trainNumber}` | ❌ | Full train schedule & metadata |
| **Trains** | `GET` | `/api/v1/trains/{trainNumber}/live` | ❌ | Real-time GPS location, run status & delay (supports `?refresh=true` manual cache bypass) |
| **Trains** | `GET` | `/api/v1/trains/{trainNumber}/corridor` | ❌ | Quota-safe `Near / Crossings` corridor schematic (ahead/behind/crossing trains + verified/auto-expanded PF counts) |
| **Trains** | `GET` | `/api/v1/trains/{trainNumber}/route` | ❌ | Station-by-station route schedule |
| **Trains** | `GET` | `/api/v1/trains/{trainNumber}/delay` | ❌ | Historical delay analysis & punctuality grade |
| **Trains** | `GET` | `/api/v1/trains/{trainNumber}/fare` | ❌ | Class fare breakdown (1A, 2A, 3A, SL, etc.) |
| **Trains** | `GET` | `/api/v1/trains/between` | ❌ | Direct and alternative trains between station pair |
| **Stations** | `GET` | `/api/v1/stations` | ❌ | Station search & autocomplete |
| **Stations** | `GET` | `/api/v1/stations/radar` | ❌ | Quota-safe regional Live Radar focal hub & directional train pins |
| **Stations** | `GET` | `/api/v1/stations/{code}` | ❌ | Station metadata, platform & junction details |
| **Stations** | `GET` | `/api/v1/stations/{code}/trains` | ❌ | Station departure board trains |
| **Stations** | `GET` | `/api/v1/stations/{code}/live` | ❌ | Real-time station live board (2-8 hours ahead) |
| **Disruptions** | `GET` | `/api/v1/disruptions/exceptions` | ❌ | Active disruptions (cancelled, diverted, rescheduled) |
| **Disruptions** | `GET` | `/api/v1/disruptions/summary` | ❌ | Network disruption counts & category metrics |
| **Journey** | `GET` | `/api/v1/journey/plan` | ❌ | Direct & connecting multi-leg journey solver |
| **Journey** | `POST` | `/api/v1/journey/overlay` | ❌ | Historical delay overlay for journey legs |
| **RailAI** | `POST` | `/api/v1/ai/chat` | ❌ | Intelligent railway assistant powered by Gemini |
| **Bookmarks** | `GET` | `/api/v1/favorites` | ✅ | User saved favorite trains and stations |
| **Bookmarks** | `POST` | `/api/v1/favorites` | ✅ | Add new bookmark |
| **Bookmarks** | `DELETE` | `/api/v1/favorites/{id}` | ✅ | Remove bookmark |
| **Alerts** | `GET` | `/api/v1/alerts` | ✅ | User tracking alerts |
| **History** | `GET` | `/api/v1/history` | ✅ | Cloud-synced user search history |
| **System** | `GET` | `/actuator/health` | ❌ | Spring Boot Actuator health check |

---

## ☁️ Deployment

| Part | Where | Evidence |
|---|---|---|
| Frontend | Vercel | https://railway-tracking-frontend.vercel.app/ |
| Backend | Render (most likely) | wording in `.env.example` |
| Database | Managed PostgreSQL | `.env.example` |
| Cache | Managed Redis + automatic in-memory TTL fallback (`CacheConfig`) | `.env.example`, `CacheConfig.java` |

Backend quota & latency protection highlights:
- `CacheConfig` (`FallbackResilientCacheManager` / `ResilientTtlCache`): preserves `2m` `/live`, `12h` `/details`, `1h` `/route`, and `6h` `/delay` TTL caches automatically in RAM when Redis is offline (`app.cache.in-memory-fallback=true`).
- `RailRadarDataProvider.fetchRawTrainCached()` + `TrainServiceImpl` + `TrainController`: coalesces concurrent `/details` & `/route` requests with per-key locking (`rawTrainKeyLocks`), eliminates Spring `@Cacheable`/`@Transactional` proxy self-invocation misses, uses `JOIN FETCH` (`findByTrainNumberWithStationsOrderBySequenceNumberAsc`), and persists route stops via batch `findByStationCodeIn` + chunked multi-row native SQL inserts instead of N+1 remote inserts.
- `StationServiceImpl`, `TrainDisruptionServiceImpl`, `JourneyServiceImpl`, & `RailRadarClient`: batch `stationRepository.findByStationCodeIn` / `trainRepository.findByTrainNumberIn` lookups eliminate N+1 SQL waterfalls on station timetables (`enrichArrivalDays`), live boards, disruptions, and transfer route searches (`haltsByTrain` memoization), while `RailRadarClient` reuses a shared pooled `HttpClient` across all upstream calls and accurately handles short-originated, short-terminated, and partially cancelled services alongside PostgreSQL disruption persistence.
- Live accuracy & board reliability (`1c1b39d`, **141 tests verified across 28 suites** incl. `TrainCorridorServiceTest`, `CorridorTrackServiceTest`, `BoardAndJourneyDisruptionEnrichmentTest`, `DisruptionLookupHelperTest`, `AuthControllerTest`, and `QuotaAndBatchOptimizationTest`): expanded non-actual departure provenance checks and added in-station stale-departure holding in `RailRadarClient`; added parallelized Pass 2A/2B/2C probes (`liveProbeExecutor`, 4 threads, `8s` timeout — cutting busy-junction `SC` board latency from `>20s` down to `~11.1s` live) and 60-minute cancelled-board retention (`CANCELLED_BOARD_RETENTION_MINUTES = 60L`, zero extra live probes) in `StationServiceImpl`; enforced strict origin-date matching (`allowTodayFallback = false`), full-cancel field clearing (`expArr`/`expDep`/`actArr`/`actDep`/`delayMinutes`/`platform`), chronological Live Board ordering (bucket `3` for `UPCOMING`/`SCHEDULED`/`NOT_STARTED`/`STATUS_UNAVAILABLE`/`UNKNOWN`), and `StationBoardTrainDto.disruptionStartDate` via `DisruptionLookupHelper.resolveForStationTimetable(...)`; lowered disruption DB freshness to `2h` (`DB_FRESHNESS_HOURS = 2L`); raised concise disruption notice truncation to `320` chars in `DisruptionLookupHelper`; added `?refresh=true` manual live cache bypass across `TrainController` / `TrainService` / `TrainServiceImpl`; added stub/zero-distance DB route self-healing (`isCorruptedOrStubRoute`, `1h` retry cooldown, fixes `12760`) + `normalizeTrainName` (`17321` `"Vasco-da-Gama"` across `TrainServiceImpl`, `JourneyServiceImpl`, and `TrainCorridorService`); added `X-Accel-Buffering: no` SSE headers in `LiveUpdatesController`; and removed fake `55 km/h` distance synthesis in `JourneyServiceImpl` (inheriting real corridor medians instead).
- Full-stack audit hardening (Dec 26, 2026 — Batches A & C): `Dockerfile` and `RailTrackerApplication` set default JVM timezone to `Asia/Kolkata`; `JourneyServiceImpl` and `SuburbanTrainService` enforce `allowTodayFallback = false`; `TravelReminderScheduler` includes `today.plusDays(1)` early-morning (`00:00–04:59 AM`) departures, pre-filters before live API calls, passes `journeyDate`, uses token-boundary station code matching, skips cancelled/completed trains and stops polling past `expectedDeparture + 60m`, and drops outer `@Transactional` around HTTP calls; `TrainDelayAlertScheduler` skips cancelled/completed/unstarted runs and drops outer `@Transactional`; `TrainDisruptionServiceImpl` evicts `train:exceptions` and `train:exceptions:summary` after `forceRefresh=true`, merges recent (`36h`) `todayIst`/`todayIst + 1` PostgreSQL rows (`mergeWithPersistedActiveDates`, `0` extra API calls, latest batch wins) so trains dropped from RailRadar's summary feed (e.g., `17035`) stay visible, caches the 3-arg `getExceptions` `"ALL"` list (`exceptionsFastCache`, `3m` TTL, max `16` keys) + `getAvailableDisruptionDates()` (`datesFastCache`, `15m` TTL), and self-heals stale `CANCELLED` rows only on confirmed live movement (`clearStaleCancellationIfReinstated`, `getLastMutationMs()`, `TrainServiceImpl.hasConfirmedLiveMovement`, `DisruptionLookupHelper` memo invalidation); `StationServiceImpl` caches DB rake types in bounded `rakeTypeCache` (`6h` TTL, max `16,000` entries, `""` sentinel; **24/24** affected backend tests passed); `JourneyServiceImpl.getJourneyOverlay` uses a canonical sorted JSON cache key; ad-hoc maps (`rawTrainKeyLocks`, `directTrainsCache`, `journeysPlanCache`, `hubCache`, coach/route cooldowns) are bounded; and `CorridorTrackService`, `StationServiceImpl`, and daemonized `LiveUpdatesController` register `@PreDestroy` shutdown hooks. Missing-train-from-schedule fallbacks (`StationServiceImpl`, `RadarService.buildScheduledSectorFallback`, `TrainCorridorService` `SCHEDULE_EST`) remain fully intact.
- RailAI 14-tool upgrade (Dec 26, 2026 — **`144` verified tests across `29` suites** incl. `RailAiToolExecutorTest` and `departedStatusFormatsNaturalHeadlineWithoutDepartedAtBug`): expanded `RailAiToolRegistry` / `RailAiToolExecutor` from 7 to 14 tools adding `get_train_disruptions`, `get_corridor_and_crossings`, `get_coach_composition`, `get_train_delay_report`, `get_train_fare`, `get_local_and_memu_trains`, and `get_station_platform_info`, plus `journey_date`, `platform`, disruption fields, `12h AM/PM` & `Xh Ym` formatting, informal/typo/code-mixed Indian language guidance (Hinglish/Tenglish/Tanglish/Kanglish/Manglish + Indic scripts in prompt and fallback rules), and full RailTrack India app feature knowledge in `RailAiServiceImpl`. `RailRadarClient.locationInfo(...)` now emits natural `"Departed from <Station>"`, `"Passed <Station>"`, and `"At <Station>"` headlines (fixing `"departed at <Station>"`).
- Corridor crossing schematic & India-wide OSM track counts (`GET /api/v1/trains/{trainNumber}/corridor`): `TrainCorridorService` (with `trimCancelledStops`, `isOwnTrainCompletedOrCancelled`, `isOwnTrainNotStartedOrFuture`, `isFirstDepartureMoreThan15mAway`, and `isOwnTrainCurrentlyDiverted` returning empty `0`-call payloads for `COMPLETED` / short-terminated, `CANCELLED`, `FUTURE_DATE`, `NOT_STARTED` / `RESCHEDULED_WAITING` / `SHORT_ORIGIN_WAITING` rakes `> 15m` before departure, and currently off-route `DIVERTED` rakes) + `StationPlatformCatalog` (**58** Wikipedia-verified major junction/terminal/central codes + live auto-expansion from observed `PF` assignments) + `TrainStationRepository.findByStationCodesWithDetails` single batch `JOIN FETCH`, **distance-aware dual boards** (`chooseDualHubs`, `JUNCTION_SNAP_DISTANCE = 3`: immediate `±1` stops in open sections, snapping to junctions/`NSG1–NSG4` hubs within `<= 3` stops with `• branch` labels), **independent asymmetric corridor expansion** (`±5 → up to ±25` stops per side in `+4` DB/warm-cache steps, `0` extra RailRadar calls, keeping dual boards pinned to immediate `±5`) until `>= 2` AHEAD same-dir + `>= 2` BEHIND same-dir + `>= 2` OPPOSITE candidates exist, warm `"live-station"` cache reuse (`:2/:3/:4`, `0` extra calls, incl. rescued missing/delayed trains) before 5-min cached `getStationLiveBoard`, peeking warm `train:live` cache entries across `d = 0..3` (`0` extra calls), **configurable parallel live probes** (`APP_CORRIDOR_MAX_PROBES` / `app.corridor.max-probes`, clamped **`8..18`**, default `18`, `corridorProbeExecutor` `12` threads with `@PreDestroy`, `8s` timeout, `[-90m .. +90m]`, reserving `2` ahead + `2` behind + `2` opposite [`1st CROSSING` + `1st CROSSED`] + up to `min(5, max(1, maxProbes - 6))` overdue `91m..15h` stopping trains first before round-robin fill, in-transit prioritized over `AT_STATION`, optional `DisruptionLookupHelper` skipping full-`CANCELLED` rakes and widening known `RESCHEDULED` trains to `48h` via `isReschedPrior` + exact `originDate`, plus spare-slot Pass 2C `MAX_SPARE_DELAYED_PROBES = 6` and Redis-backed `30m` `corridor:cleared`), bucket-first final selection (`>= 2` per bucket before filling up to **`24`** in `LIVE_CACHE` → `HUB_LIVE` → `SCHEDULE_EST` order), dropping all unverified future `UPCOMING` hub pins (allowing only `isOnCorridor` `<= 45m` delay rows to fall through to honest `EST` on their own corridor stop) and departures `> 15m` old (`HUB_DEPARTED_MAX_MINS = 15`), dropping finished terminating trains (`scheduledDeparture` blank at final live stop & `endsAtHub && recentlyDepartedHub`, fixing `22151` at `KZJ – PQL`), fixing the `12:00 AM–1:30 AM` midnight skip (`candDate.isBefore(todayIst.minusDays(1))`), **fanned multi-branch junction spurs, structural adjacency & bypass cabins** (`TrainCorridorDto.branches` + `buildJunctionBranches` + `TrainStationRepository.findJunctionAdjacentStations` `24h` cache, `0` extra RailRadar calls, `<= 3` stops off-route, grouped per `junctionCode::neighborCode`, up to `3` spurs/side, `LEFT`/`RIGHT` via `winVec` `[dLng, dLat]` cross product, `windowIdxByCode`/`allRouteCodes`/`crossesWindowStop` fake-branch guards, interior bypass cabins like `KZJT`/`KZJE`/`KZJF`/`HSP` supported automatically, text-only `mergeEtaNote` for `INBOUND` branch trains), `chooseDualHubs` always anchoring on the current junction (`RU`) + bonus warm `live-station` peek across `initWindowCodes`, `MAX_CORRIDOR_TRAINS = 24`, `hours=4` hub boards (same `1` call), Redis-backed `6h` `corridor:delay` + bounded local `observedDelayCache` (max `4,000` entries; `0` sentinel per `originDate` overrides stale `@*` wildcards; `48h` lookback & `isReschedPrior` strictly reserved for confirmed `RESCHEDULED` disruptions; survives restarts), direction-agnostic timestamp tie-breaker `shouldReplaceHubRow(...)`, stale `DEPARTED > 15m` advance along `sharedStops` shifted by `hubDelayShift` + `LocalDateTime` midnight-safe delay-shifted `SCHEDULE_EST` fallthrough (guarded against `endsAtHub` & `departedHubIdx`), expanded major hubs in `structuralJunctions` (tier-then-distance, cap `5`, e.g. `BPQ` `NSG3`), `5` dedicated Pass 1B slots (`91m..15h`), per-train real elapsed positioning (`computeElapsedSegmentFraction(..., false)`, eliminating the fixed `0.45` `DEPARTED` midpoint flip), intermediate skipped-stop mapping in `locateLiveTrainInWindow` (e.g. `12721` at `KMPT` on `22075`), `"Past <Station>"` edge labels, `UPCOMING`/`SCHEDULED`/`isPredicted` guards, `actualArrival + halt` elapsed progress fallback, monotonic ahead `Exp` clamping, batch geographic direction vector fallback (`stationRepository.findByStationCodeIn`), and `MMTS`/`SUB` badges (worst-case cold `<= 2` boards + `<= 18` probes = **`<= 20` calls max**, **`0` warm**; verified **`165/165` Backend tests** incl. `TrainCorridorServiceTest` `23/23`). `StationServiceImpl` Pass 2A now live-probes past-original-scheduled `RESCHEDULED` trains up to `48h` (replacing origin delays like `2h 30m` with live `6h 1m`), tracks `resolvedReschedLiveKeys` so deferred origin fallbacks are never re-inserted after `/live` confirms arrival falls outside the board window, recomputes stale `expectedArrival`/`expectedDeparture` via `formatDelayedIso(...)` when live `delayMinutes` updates with a blank non-stopping station ETA (`delayUpdatedFromRaw`, fixing `12626 Kerala Express` `9:40 PM` vs `7h 17m` / `12:07 AM`), caps un-rescheduled Pass 2C `delayedStoppingProbes` at `15h` and Pass 2B `pendingProbes` at `4h` (avoiding duplicate probes on yesterday's daily trains), overlays warm `train:live` entries onto 5-min `live-station` cache hits via `overlayWarmTrainLiveCache(...)` (`0` extra API calls; upgrades per-station ETAs, delays, platforms, and departures like `67771` `12:21 PM → 12:50 PM` at `MCI`), and stops `resolvePassageDateTime(...)` from double-adding `delayMinutes` onto clock-only `expectedArrival`/`actualArrival` strings. `CorridorTrackService` resolves real `1 / 2 / 3 / 4` physical block-section track counts via OpenStreetMap Overpass (`resolveSegmentsNonBlocking`, live-verified `OSM` on `BG→YADD`!) persisted in PostgreSQL `corridor_track_segments` (`180`-day in-place refresh) plus a `LIVE_EXPANDED` real-time occupancy floor.

- **Verified rare-topology guards (`0` extra SQL or RailRadar calls):** `TrainCorridorService` handles reversal loops (`trainNumber@stationCode@seq` dedup + outgoing consecutive window-pair `inferDirectionSign`), missing/`(0.0, 0.0)` station coordinates (`hasValidCoord`, inward `computeWindowDirectionVector`, `fallbackBearingCode`, balanced `LEFT`/`RIGHT` tie-break — covering `2,573 / 10,794` = `23.8%` of `stations_data.json`), missing/placeholder `newCategory` (`isMissingCategory` for `-`/`--`/`NA`/`N/A`/`NONE`/`NULL` incl. `BRY`/`MYGL`/`EKNR`, promoting only verified/live `>= 4`-platform hubs to tier `4` while leaving categorized stops untouched), and passenger-friendly junction branch naming (`isTechnicalJunctionPoint` / `resolveReadableBranchName` turning `Howrah Cabin side` → `Liluah side` while suppressing empty technical stubs like `Vijayawada Bulb side`; **`TrainCorridorServiceTest` `26/26` green**, **`168/168`** total Backend tests).

- **Per-user PostgreSQL cloud sync & guest-safe isolation:** Strictly authenticated `/api/v1/user/**` (`UserAccountDataController`) stores `preferredLanguage` (`User`), `user_bookmarks`, `user_pnr_history`, and `railai_messages` (`RailAiController` persists turns only for signed-in users; guests stay stateless); `BlogServiceImpl` persists `blog_tips` + idempotent `blog_tip_likes` in PostgreSQL (`401` on anonymous tip creation, author locked to `principal.getName()`); and `NotificationPreferencesController` / `PnrReminderController` return `403` on cross-account reads/writes or unauthenticated lookups targeting registered account emails while keeping pure guest emails working (`170/170` Backend tests green across `30` suites).

Set every variable from the table above in your host's dashboard. Make sure `FRONTEND_URL` includes the exact Vercel URL so CORS allows the browser.

---

## 🔒 Security Notes

- `AuthController` always assigns `ROLE_USER` on self-registration (even for username `admin`). `/api/v1/trains/seed` and `/actuator/**` (except `/actuator/health`) require `ROLE_ADMIN`.
- `JwtTokenProvider` fails fast when the default dev `JWT_SECRET` is used under `prod`/`production` profiles (warns in dev). `docker-compose.yml` requires `JWT_SECRET` and binds PostgreSQL/Redis ports to `127.0.0.1`; `.env.example` contains a placeholder only. Generate a unique secret with `openssl rand -base64 32`.
- `WebClientConfig` defaults `trust-all-ssl` to `false` and no longer prints outbound URLs/headers. `GeminiClient` passes the API key via the `x-goog-api-key` header instead of `?key=`.
- `CacheConfig` restricts Redis `BasicPolymorphicTypeValidator` to `com.example.railtracker.dto.`, `com.example.railtracker.entity.`, `java.time.`, `java.util.`, `java.lang.`, and `java.math.`.
- `ApiRateLimitFilter` enforces bounded per-IP fixed-window limits on OTP (`10/min`), outbound emails (`10/min`), RailAI (`20/min`), and `?refresh=true` (`15/min`). Guest email reminder/alarm endpoints remain accessible without JWT to preserve guest web & Android background flows; `DELETE /api/v1/notifications/reminders/{id}` enforces matching `Principal` or `email` (`403` otherwise).
- `PasswordResetService` uses IST timestamps, 60s cooldown, 5/hr request limit, 5-attempt OTP lockout, constant-time `MessageDigest.isEqual`, and uniform forgot-password responses.
- `GlobalExceptionHandler` hides raw `ApiException` messages behind a Trace ID. `POST /api/v1/disruptions/alert` honestly returns `NOT_PERSISTED`.
- `CORS` uses explicit origins (`app.frontend-url`, `app.public-frontend-url`, and localhost/Capacitor origins) instead of `*.vercel.app` / `*.onrender.com` / `capacitor://*` wildcards.
- `h2` is scoped to `<scope>test</scope>` with an optional `dev-h2` Maven profile (`mvn spring-boot:run -Pdev-h2`) for local zero-config runs. `spring.jpa.open-in-view` is set to `false`.
- Keep `RAILRADAR_API_KEY`, `GEMINI_API_KEY`, and `BREVO_API_KEY` server-side only, and never commit a real `.env`.

---

## 🗺 Roadmap & TODOs

- [ ] Fill the **endpoint table** from Swagger
- [ ] Expand the **`src/` tree** with real package names
- [ ] Add an **ER diagram** once entities are confirmed
- [ ] Add a **CI badge** after setting up GitHub Actions
- [ ] Add real **language / commit charts** with a generator, for example GitHub Insights or a stats-card service (verify availability first)
- [ ] Add a `LICENSE` file and a license badge

---

<div align="center">

<img src="https://capsule-render.vercel.app/api?type=waving&color=gradient&customColorList=12,20,24&height=100&section=footer" width="100%" alt="footer"/>

Made with ☕ and 🚆 by **[ashrithBalaji456](https://github.com/ashrithBalaji456)**

⭐ Star the repo if it helped you.

</div>
