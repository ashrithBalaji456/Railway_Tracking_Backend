# 🚆 RailTrack India — Detailed Feature Updates & Product History

> **Complete End-to-End Update Journal (Oct 05, 2026 – Dec 26, 2026)**  
> This document explains **every new feature, enhancement, and fix** built in **RailTrack India**, written strictly in **plain everyday English** with **detailed Before vs. After explanations** and **real-world passenger examples**.  
> All dates and times use **12-hour (`AM`/`PM`) IST** clocks.

---

## 📋 Release Eras at a Glance

| Milestone Range | What Changed for Passengers |
| :--- | :--- |
| **Dec 13 – Dec 26, 2026** | Full-Stack Audit Hardening (Batches A, B, C & P3: Security, Rate Limits, Android 14–16 Alarm Reliability, IST Midnight Fixes, Zero-Guessing Cleanup, `76.7%` Smaller Initial Web Bundle), `Near / Crossings` Live Corridor Schematic & Verified/Auto-Expanding Platforms, Stale-Departure & Cancelled-Board Accuracy, Deeply Delayed Stopping Probes, Smooth Mainline/Metro GPS Hysteresis, Direct In-Service Locked-Screen Alarms, Full Partial-Cancel Text, `91 / 99` Verified Metro Interchange Platforms, Redesigned Stopping/Passing Live Board Cards, `MEMU`/`EMU`/`DEMU` `TRAINSET` Classification & Multi-Day Origin Date Tracking, Rescheduled `(HH:MM hrs. late)` Live Board Recovery, Multi-User Clock-Aligned Sync & Live Cache Cross-Warming, Zero-Duplicate Scheduler/Alert Caching & DB N+1 Batching, Diverted Skipped Stops & Off-Route Cabin Snapping, Smart Diversion Train-Icon Pin & Timeline Progression, Full-Screen Mobile Modals & Edge-to-Edge UI, Unified Back Gesture & Live Board Back-Return (0 Extra APIs), Strict `Xh Ym` Delay/Duration Formatting & Non-Green Delay Colors, Permission-free Metro Sim & Android 15/16 service hardening, Cross-board Cancel/Reschedule badges, Auto-shifting Rescheduled slots, Lock-screen Metro Wake Alarm & `0.5x` Sim, 3D LHB/ICF Coach Viewer & Seat Finder |
| **Dec 03 – Dec 11, 2026** | 18-City 854-Stop Metro Guide, Live Metro Companion, Regional Live Radar Map, Offline Satellite GPS Tracking, Partial-Cancellation Detection & 0-API Doze Alarms |
| **Nov 17 – Nov 18, 2026** | 20 Himachal Heritage Rail Stories in 4K Photography, Seamless Email Deep Links & Story-Aware RailAI |
| **Nov 10 – Nov 12, 2026** | Physical Station Milestone & Non-Stop Waypoint Alarms, Telemetry Dashboard, 10,768 Trains & 10,794 Stations Directory, 55 km Nearby Bypass Clusters |
| **Nov 04 – Nov 08, 2026** | Unkillable Android Lock-Screen Alarms, Adaptive Delay Sync, Custom MP3 Ringtones, Dual Snooze, Smart Overnight Back-Off & Multi-City Journey Planner |
| **Oct 26 – Nov 03, 2026** | Brevo Email Notifications & Gazette, 1-Tap WhatsApp Sharing, Smart PNR & 10-Hr Charting Countdown, Authentic IRCTC Fares & Live Station Board |
| **Oct 05 – Oct 25, 2026** | App Foundation, Instant Local Search, Recent Search History, RailAI Assistant & Android App Bridge |

---

## 🗓️ Detailed Chronological Updates (Newest First)

---

### 0g. Full-Stack Audit & Hardening — Batches A, B, C & P3
**Date & Time:** Dec 26, 2026 • 01:15 AM IST

- **Batch A — Accuracy, IST Midnight Rollover, Runtime Bugs & Zero Guessing:**
  - Fixed silent `TypeError` in `TrainDetails.tsx` alarm ETA parsing (`clean.length`), connected `MapTracker.tsx` SSE listener (`live-update`), aligned mobile `Near / Crossings` SVG width `1:1` with `viewBox` + overflow pill spreading + request sequence guard, lifted `LockScreenTestAlarmModal` toast above `BottomNavDock`, added stale-request/reset guards in `TrainFullDelay`, `TrainsBetweenStations`, `JourneyPlanner`, and `RailAiWidget` (compact mobile bubble + `h-24` clearance), and turned `intermediateCities` into 1-tap `Leg 1 / Leg 2` stopover buttons.
  - Enforced strict `allowTodayFallback = false` in `JourneyServiceImpl` and `SuburbanTrainService`, aligned partial-cancel exclusions (`RailRadarClient` / `TrainServiceImpl`), fixed overnight halt (`Math.floorMod(..., 1440)`), offset-aware IST parsing, and default JVM timezone `Asia/Kolkata` (`Dockerfile`, `RailTrackerApplication`), fixed `TrainCorridorService` midnight wraparound (`±1 day` boarding date & delayed overnight first-departure guard), URL-encoded legacy RailRadar params, and removed fabricated `hashCode()` punctuality stats, `350 km` fares, and `num % 55` / `|| 35` fake delays.
  - Centralized IST helpers (`getIstDateYmd`, `shiftIstDateYmd`, `getIstClockParts`, `getWeekdayCodeForIstYmd`) in `liveStatusUtils.ts` so `12:00 AM–05:29 AM IST` never shifts to yesterday.
- **Batch B — Android 14–16 Alarm Hardening:**
  - Added `onTimeout(int, int)` to `AdaptiveTrackingService` and `MetroTrackingService` (prevents Android 15+ 6-hour `dataSync` crash), fixed `±12h` wrap in `parseClockTimeToMillis()`, added ISO-offset-preserving `parseIsoInstantMillis()` + `IST_TZ`, exposed `USE_FULL_SCREEN_INTENT` runtime checks, preserved `isMetroSnooze` + `fixedSnoozeTargetMillis` + `platform`, namespaced `lastKnownDistanceKm_<trainNumber>` under `SYNC_COORD_LOCK`, removed `USE_EXACT_ALARM`, `SYSTEM_ALERT_WINDOW`, `SCREEN_BRIGHT_WAKE_LOCK`, and invalid `PARTIAL_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP`, added `backup_rules.xml`/`data_extraction_rules.xml`, reduced sync HTTP timeouts to `15s`/`15s` with `try/finally` + `goAsync()` + shared `postDirectRingingFallback` / `dispatchBackupEmailAsync`, hardened `AlarmSoundPlayer` watchdog/phone-call focus/`VibratorManager`, removed duplicate 3× plugin registration, capped custom audio at `10 MB` on a background executor, fixed `firedKeys` exact token matching, kept Landmark alarms across `BOOT_COMPLETED`, and cleaned up GPS/WakeLocks on destroy.
- **Batch C — Backend Security, Scheduler Quota & 76.7% Smaller Frontend Bundle:**
  - Removed self-signup `ROLE_ADMIN` grant (`AuthController`), defaulted `trust-all-ssl: false` (`application.yml`), removed `System.out` URL/header dumps (`WebClientConfig`), moved Gemini key to `x-goog-api-key` header (`GeminiClient`), locked `/api/v1/trains/seed` and `/actuator/**` (except `/actuator/health`) to `ROLE_ADMIN`, removed wildcard CORS patterns (`SecurityConfig`), added bounded per-IP `ApiRateLimitFilter`, enforced `Principal`/email ownership on `DELETE /notifications/reminders/{id}`, added 5-attempt OTP lockout + 60s cooldown + `MessageDigest.isEqual` + uniform forgot-password response (`PasswordResetService`), restricted Redis `BasicPolymorphicTypeValidator` (`CacheConfig`), hid raw `ApiException` messages (`GlobalExceptionHandler`), honestly returned `NOT_PERSISTED` on `POST /disruptions/alert`, required `JWT_SECRET` in `prod` (`JwtTokenProvider`) & loopback compose ports, moved `h2` to `<scope>test</scope>` with `-Pdev-h2` profile, and enabled `spring.jpa.open-in-view: false`.
  - Pre-filtered `TravelReminderScheduler` (including `today.plusDays(1)` early-morning trains, passing `journeyDate`, token-boundary station match, skipping cancelled/completed & `> expectedDeparture + 60m`) and `TrainDelayAlertScheduler` (skipping cancelled/completed/unstarted runs, removing outer `@Transactional` around HTTP calls, IST everywhere); evicted disruption caches on `forceRefresh=true`; fixed `JourneyServiceImpl` overlay `hashCode()` key; bounded all ad-hoc `ConcurrentHashMap` caches; and added `@PreDestroy` hooks (`CorridorTrackService`, `StationServiceImpl`, `LiveUpdatesController`).
  - Split initial Frontend JS bundle via `staticDataLoader.ts`, lazy `RailAiWidget` + `stationGastronomy`, and scoped `leaflet.css`: main entry dropped **`2,121.93 kB → 493.53 kB`** (`583 kB → 145.02 kB` gzip, **76.7% smaller**).
- **P3 — Formatting, Rake-Date Labels & Minor UI Polish:**
  - Added affected `Rake: <dd MMM>` badges/prefixes on `TrainsBetweenStations` (direct & connecting legs) and `LocalAndMetroPage`; formatted `LocalAndMetroPage` `lineTag` arrivals and `DisruptionsPage` alt-train times in `12h AM/PM` (`Xh Ym` durations); delegated `formatTimeToAMPM` to `formatClock12hWithDelay`; fixed `RailAiWidget` `"18:30 PM"`/`"23:30 PM"`/`"15:50 PM"`/`"21:15 PM"` text; switched `Favorites` and `TrainFullDelay` off green for neutral/on-time states; updated `formatDelayVerbose` to show `"Xh Ym early"` for negative delays; and fixed nested `<button>` inside `<div role="button">` on nearest metro cards.
- **Schedule Fallback Preserved:** Live Station Board reconciliation (`StationServiceImpl`), Regional Live Radar (`RadarService.buildScheduledSectorFallback`), and `Near / Crossings` (`SCHEDULE_EST`) remain fully intact.
- **RailAI 14-Tool Expansion (`01:43 AM IST`):** Expanded RailAI from **7 → 14 backend tools** (`get_train_disruptions`, `get_corridor_and_crossings`, `get_coach_composition`, `get_train_delay_report`, `get_train_fare`, `get_local_and_memu_trains`, `get_station_platform_info`), added `journey_date` + `platform` + disruption fields + `12h AM/PM` & `Xh Ym` formatting across tool outputs, system prompt, and fallback rules, and updated `RailAiWidget.tsx` to forward `journeyDate` from the URL. Added explicit informal/"butler" English, typo, Hinglish/Tenglish/Tanglish/Kanglish/Manglish, and Indic-script handling (both Gemini prompt spelling-normalization guidance and fallback keyword tolerances). Honest scope notes: never guesses fares/platforms/PNR berth status, and guides riders to `/local-metro` and **Food / Facilities** for client-only datasets.
- **Departed Headline, Zero-Speed Hold & Blinking-Dot Fixes (`02:13 AM IST`):** Fixed `RailRadarClient.locationInfo(...)` (`"departed at Kazipet Jn"` → **`"Departed from Kazipet Jn"`**, `"Passed <Station>"`, `"At <Station>"`). Fixed `TrainDetails.tsx` so `"departed at ..."` no longer falsely triggers `isAtCurrentBubbleStation` (via `.includes('at ')`), normalizes legacy strings immediately, releases the `0 km/h` hold **5 min after `actualArrival + halt` (or `expectedDeparture`)** when `actualDeparture` is missing, derives elapsed section progress from `actualArrival + halt` (delay-adjusting scheduled arrival), and stops `animate-ping` on previous stopping and passed non-stopping station dots once departed. Applies generically to all trains.
- **`Near / Crossings` Dual-Side + Top-8 Live-Probed Redesign (`11:24 AM IST`):** Replaced single distant hub lookups (which dumped unverified `Exp 3:06–3:57 AM • KAZIPET JN` rows and missed ahead trains) with **2 distance-aware boards** (`chooseDualHubs`, `JUNCTION_SNAP_DISTANCE = 3`: immediate `current - 1`/`current + 1` in open sections; snaps to junctions/`NSG1–NSG4` hubs within `<= 3` stops with `• branch` labels for converging lines). Reuses warm `"live-station"` cache (`:2/:3/:4`, `0` extra calls, incl. rescued missing/delayed trains like `17405`) before 5-min cached `getStationLiveBoard`; probes up to **8** uncached active trains in parallel (`corridorProbeExecutor`, `6s` timeout, `[-90m .. +90m]`, balanced **4 ahead + 4 behind** reserving 1st ahead `CROSSING` + 1st behind `CROSSED` slot, in-transit before `AT_STATION`). Drops all unverified future `UPCOMING` board rows and departures `> 15m` old; maps skipped intermediate stops (e.g., `12721` at `KMPT` on `22075`) cleanly onto their segment (`KOMATI PALLI (KAZIPET JN – HASANPARTI ROAD)`); guards `locateLiveTrainInWindow`/`hasAnyConfirmedStopOutsideWindow` against `UPCOMING`/`SCHEDULED`/`isPredicted`; and adds `actualArrival + halt` fallback in `computeElapsedSegmentFraction`. Verified: `CorridorTrackServiceTest` **6/6** + `TrainCorridorServiceTest` **9/9** (**15/15 passed**). Worst-case cold: `<= 2` boards + `<= 8` probes = `10` calls max (`0` warm).
- **Active-Date Disruption Carry-Forward & Reinstatement Self-Heal (`11:42 AM IST`):** Caught `17035 Balharshah Express` (`2026-12-26`, `isCancelled: true` on `/live`) disappearing from `MCI` Timetable / Disruptions because RailRadar's rotating `/exceptions` summary batch dropped ~185 trains (`477` vs `662` stored in PostgreSQL). `TrainDisruptionServiceImpl.mergeWithPersistedActiveDates(...)` now merges `todayIst` + `todayIst + 1` PostgreSQL rows (`fetchedAt` within `36h`, **0 extra API calls**) into both `loadFreshLatestSyncBatch()` and the fresh-sync return path (latest batch always wins on matching `trainNumber::effectiveDate`). Added `clearStaleCancellationIfReinstated(...)` + `getLastMutationMs()` (`TrainDisruptionService`), mutation-aware `activeTodayMemo` invalidation (`DisruptionLookupHelper`), and `hasConfirmedLiveMovement(...)` (`TrainServiceImpl`) so stale `CANCELLED` rows self-heal **only** when live telemetry confirms active movement (never un-cancelling on `"not-started"`). Verified: **19/19 passed** (`BoardAndJourneyDisruptionEnrichmentTest` `7/7`, `DisruptionLookupHelperTest` `4/4`, `TrainDisruptionServiceDbPersistenceTest` `8/8`).
- **Backend Latency Fast-Paths (`12:08 PM IST`):** Live benchmark found `disruptions/exceptions` (`2.11s` warm — 3-arg overload bypassed `@Cacheable`), `disruptions/dates` (`1.46s` uncached), and `stations/MCI/trains` (`2.41s` warm — repeated `findByTrainNumberIn` for rake types). Added bounded `exceptionsFastCache` (`3m` TTL, max `16` keys, caching `"ALL"` and filtering in RAM) + `datesFastCache` (`15m` TTL, cleared by `evictDisruptionCaches()`) in `TrainDisruptionServiceImpl`, and bounded `rakeTypeCache` (`6h` TTL, max `16,000` entries with `""` sentinel for null) in `StationServiceImpl.enrichStationBoardWithDbRakeTypes(...)`. Verified: **24/24 passed** (`BoardAndJourneyDisruptionEnrichmentTest` `7/7`, `DisruptionLookupHelperTest` `4/4`, `QuotaAndBatchOptimizationTest` `5/5`, `TrainDisruptionServiceDbPersistenceTest` `8/8`).
- **24h–48h+ Delay/Reschedule, Double-Delay Fix, Quiet Auto-Expand & Pass 2C Corridor Fallback (`07:45 PM IST`):** Fixed `22151` (`2h 30m` origin reschedule vs `6h 1m` live delay) in `StationServiceImpl`: Pass 2A now always live-probes `RESCHEDULED` trains whose *original* scheduled passage is past (up to `48h`, keeping origin fallback only if unprobed/failed), widened lookback and Pass 2C delayed probes to `48h`, and fixed `resolvePassageDateTime(...)` double-adding `delayMinutes` onto clock-only `expectedArrival`/`actualArrival` strings (which pushed `23:14 + 361m` past midnight and dropped trains!). In `TrainCorridorService`: added quiet-corridor auto-expansion (`±5 → ±7/±8` reusing the same 2 cached boards), injected optional `DisruptionLookupHelper` to skip full-`CANCELLED` probes (`0` waste) and shift known `RESCHEDULED` trains up to **`48h`** (including `15h resched + 10h extra = 25h` on daily trains via `isReschedPrior` + exact `originDate`), extended `peekLiveCache` to `d = 0..3`, added spare-slot Pass 2C (`MAX_SPARE_DELAYED_PROBES = 2`, `91m..12h` un-rescheduled stopping corridor trains when active slots remain) + bounded `30m` `clearedCorridorProbeCache`, and renamed `"last@"` → `"Past "`. Frontend: `LAST PASSED` / `APPROACHING` labels & `pfMatchesStation` platform guard (`TrainCorridorNearView.tsx`) and `(origin • check live)` reschedule label (`StationExplorer.tsx`). Verified: **31/31 Backend tests passed** (`TrainCorridorServiceTest` `13/13`, `BoardAndJourneyDisruptionEnrichmentTest` `8/8`, `CorridorTrackServiceTest` `6/6`, `DisruptionLookupHelperTest` `4/4`) + Frontend `tsc -b && vite build` (`index-c8mHiuLi.js` `493.70 kB` / `145.07 kB` gzip).
- **Stale Pass-Through ETA Recompute & Out-of-Window Pass 2A Fallback Fix (`08:06 PM IST`):** Caught `12626 Kerala Express` showing `7h 17m` (`437m`) live delay while `MCI` `4h` Live Board kept the stale origin-reschedule `EXP PASS 9:40 PM` (`4:50 PM + 4h 50m`, instead of `12:07 AM` outside the window). Fixed both root causes in `StationServiceImpl`: (1) reconciliation now detects `delayUpdatedFromRaw` and recomputes `expectedArrival`/`expectedDeparture` via `formatDelayedIso(...)` when live `delayMinutes` changes with a blank non-stopping station ETA; (2) `executePastCandidateProbes(...)` tracks `resolvedReschedLiveKeys` so Pass 2A never re-inserts a stale origin fallback after `/live` confirms arrival falls outside `windowEnd`. Frontend `StationExplorer.tsx` also appends `• origin, check live` inside `(Sch ...)` on `PASSES THROUGH` rows that are `RESCHEDULED` and still `SCHEDULED`. Verified: **26/26 Backend tests passed** (`BoardAndJourneyDisruptionEnrichmentTest` `9/9`, `DisruptionLookupHelperTest` `4/4`, `TrainCorridorServiceTest` `13/13`) + Frontend `tsc -b && vite build` (`index-Dre_j9zC.js`, `StationExplorer-BHbKkgTK.js`).
- **Independent Asymmetric Corridor Expansion (`11:09 PM IST`):** Caught `07732` showing `0` ahead, `0` behind, and `2` `CROSSED` opposite trains because old expansion checked total `resultTrains.size() < 3` and stopped at `±8`. Replaced post-hoc expansion in `TrainCorridorService` with pre-probe independent `startIdx` / `endIdx` DB + warm-cache expansion (`±5 → up to ±25` stops per side in `+4` steps, **`0` extra RailRadar calls**) until **`>= 2` AHEAD same-dir + `>= 2` BEHIND same-dir + `>= 2` OPPOSITE** candidates exist (keeping dual-hub boards pinned to immediate `±5`, `<= 2` calls). Upgraded `selectProbeCandidates(...)` (`<= 8` probes) and final `chosen` assembly (`<= 12` cards) to reserve `2` ahead + `2` behind + `2` opposite first (`1st CROSSING` + `1st CROSSED`, `LIVE_CACHE` → `HUB_LIVE` → `SCHEDULE_EST`) before round-robin fill. Verified: **33/33 Backend tests passed** (`TrainCorridorServiceTest` `14/14` incl. `expandsIndependentlyBehindAndAheadEvenWhenTwoCrossedTrainsAlreadyPresent`, `CorridorTrackServiceTest` `6/6`, `BoardAndJourneyDisruptionEnrichmentTest` `9/9`, `DisruptionLookupHelperTest` `4/4`).
- **Finished-Train Projection, Midnight Skip & `UPCOMING` `EST` Fallthrough (`12:35 AM IST`, Dec 27, 2026):** Caught on `12745` (`SC → MUGR`): (1) `22151` terminating at `KZJ` with RailRadar `DEPARTED` status was drawn backward onto `KAZIPET JN – PINDLAI` — now dropped in `locateLiveTrainInWindow(...)` when the final live stop has blank `scheduledDeparture` and in `HUB_LIVE` on `endsAtHub && recentlyDepartedHub`; (2) `candDate.isBefore(todayIst)` skipped all un-rescheduled `10:30 PM – 11:59 PM` trains between `12:00 AM` and `1:30 AM` — fixed to `todayIst.minusDays(1)` in both `countActiveBucketCandidates` and `selectProbeCandidates`; (3) unprobed `isOnCorridor` `UPCOMING` trains (`<= 45m` delay) now fall through cleanly to honest **`EST`** on their real corridor stop instead of vanishing (never creating fake `At <Hub>` pins). Also fixed `arrivalDay = 2` midnight edge in `BoardAndJourneyDisruptionEnrichmentTest`. Verified: **34/34 Backend tests passed** (`TrainCorridorServiceTest` `15/15`, `BoardAndJourneyDisruptionEnrichmentTest` `9/9`, `CorridorTrackServiceTest` `6/6`, `DisruptionLookupHelperTest` `4/4`).
- **Angled Multi-Branch Junction Spurs, Bypass Cabins & Merge-ETA Hint (`01:04 AM IST`, Dec 27, 2026):** Added backward-compatible `branches` (`CorridorBranchDto` / `CorridorBranchTrainDto` with `mergeEtaNote`) in `TrainCorridorDto` and `buildJunctionBranches(...)` in `TrainCorridorService` (**`0` extra RailRadar calls**): detects real off-route branch trains already in warm cache / existing `<= 8` probes within `<= 3` stops of any interior merge/bypass cabin (e.g., `KZJT` for `WL → MCI` vs `KZJ → MCI`) or edge `NSG1–4` junction, groups per `junctionCode::neighborCode` (`<= 3` fanned spurs per side, `<= 12` total, `<= 4` trains/spur), computes real geographic `LEFT`/`RIGHT` side via `winVec` `[dLng, dLat]` cross product, and attaches text-only `mergeEtaNote` (`"Arr KZJ 5m after you"`) for `INBOUND` branch trains without moving any pin. Frontend `TrainCorridorNearView.tsx` draws fanned curved amber spurs with dynamic wings, clickable **Junction Branches** chip bar, and pinch-to-zoom + `−`/`100%`/`+` buttons (`75%–200%`). Verified: **36/36 Backend tests passed** (`TrainCorridorServiceTest` `17/17`, `BoardAndJourneyDisruptionEnrichmentTest` `9/9`, `CorridorTrackServiceTest` `6/6`, `DisruptionLookupHelperTest` `4/4`) + Frontend `tsc -b && vite build` (`index-jJkSm8lS.js`, `TrainDetails-BHcRaIs7.js`).
- **Real Junction Tracks, `RU` Hub Fix, Structural Adjacency, `20`-Train Cap & `6h` Delay Memory (`11:06 AM IST`, Dec 27, 2026):** Caught via live `12656`/`12745`/`17249` screenshots: (1) blocked fake edge branches (`12656` at `Tadali` `Bhandak side`) via `windowIdxByCode` + `allRouteCodes` + `crossesWindowStop` guards; (2) anchored `chooseDualHubs(...)` directly on `currentLocalIdx` when parked at a junction (`RU` instead of skipping for `TPTY`) and bonus-peeked warm `"live-station"` caches across `initWindowCodes` (`0` extra calls); (3) raised `MAX_CORRIDOR_TRAINS` `12 → 20` (`0` extra calls); (4) added indexed JPQL `TrainStationRepository.findJunctionAdjacentStations(...)` (`24h`-cached `junctionTopologyCache`) so major junctions (`RU`, `KZJ`, `SC`, `BZA`) render real converging steel double-rail turnouts with sleepers, branch station dots, and clickable branch cards in `TrainCorridorNearView.tsx`; (5) added bounded `6h` `observedDelayCache` (max `4,000` entries), switched hub board fetches to `hours=4` (same `1` API call, better cache reuse), and reserved `1` dedicated Pass 1B probe slot for the closest `91m..12h` overdue stopping corridor train (still `<= 2` boards + `<= 8` probes max). Verified: **38/38 Backend tests passed** (`TrainCorridorServiceTest` `19/19`, `BoardAndJourneyDisruptionEnrichmentTest` `9/9`, `CorridorTrackServiceTest` `6/6`, `DisruptionLookupHelperTest` `4/4`) + Frontend `tsc -b && vite build` (`index-ChN0D8nk.js`, `TrainDetails-LuMNGqeV.js`).
- **Direction-Agnostic Hub Ties, Stale `DEPARTED` Advance, `observedDelay` Prior-Day Fix & Expanded Junction Spurs (`12:04 PM IST`, Dec 27, 2026):** Caught via live `17033` screenshot at `RGPM` (`0 Ahead`, `4 Crossing`, `4 Behind`, no branch lines on `BPQ`): (1) added `shouldReplaceHubRow(...)` + `computeHubBoardSignedDiffMin(...)` so dual-board ties pick the most recent `DEPARTED` timestamp (fixing `PDPL` `-22m` overwriting `RDM` `-8m` for northbound `12213`, while keeping `PDPL` `-10m` over `RDM` `-26m` for southbound `OPPOSITE` `12724`); (2) in both `countActiveBucketCandidates` and `selectProbeCandidates`, stale `DEPARTED > 15m` hub rows on corridor trains now scan `sharedStops` forward along `dirSign` (shifted by `hubDelayShift`) instead of locking to the old behind hub; (3) unprobed non-terminating `DEPARTED > 15m` on-corridor trains (`|delay| <= 45m`) now fall through to delay-shifted `SCHEDULE_EST` (`!(endsAtHub && "DEPARTED")`); (4) fixed a latent bug where `30m–53m` wildcard delays in `observedDelayCache` widened lookback to `48h` and set `isReschedPrior = true` — hijacking yesterday's finished daily rake instead of today's active train (now `48h` lookback & `isReschedPrior` apply only to confirmed `RESCHEDULED` disruptions); (5) `structuralJunctions` now includes expanded major hubs (e.g., `BPQ` `NSG3`) ranked by NSG tier then distance (`cap 5`, `0` API calls). Verified: **40/40 targeted Backend tests passed** (`TrainCorridorServiceTest` `21/21`, `BoardAndJourneyDisruptionEnrichmentTest` `9/9`, `CorridorTrackServiceTest` `6/6`, `DisruptionLookupHelperTest` `4/4`).
- **Deep Logic Audit Fixes — `15h` Pass 2C Cap, `0` Sentinel, Midnight `EST` & SVG Branch Clamps (`12:14 PM IST`, Dec 27, 2026):** (1) `StationServiceImpl`: kept Pass 2A `RESCHEDULED` lookback at **`48h`**, capped Pass 2C un-rescheduled `delayedStoppingProbes` at **`15h`** (`240m < minsInPast <= 15h`) and normal Pass 2B `pendingProbes` at `<= 4h`, stopping yesterday's/2-days-ago's daily trains from burning live probe quota; (2) `TrainCorridorService`: stores a **`0` sentinel** on `trainNum@<originDate>` when live `delayMinutes < 30` so stale wildcard `@*` entries never keep shifting an on-time rake for `6h`, and computes `Priority 3` `SCHEDULE_EST` with `LocalDateTime` across `today - 1 .. today + 1` (so Saturday `23:40 + 30m → 00:10 Sun` checks **`SAT`**, not `SUN`) plus `departedHubIdx` filtering; (3) `TrainCorridorNearView.tsx`: clamped branch card `cardY` and aligned `LEFT` branch labels (`labelX = -leftWing + 6`) so top-station cards never clip and labels never cross rails. Verified: **full Backend suite `163/163` green** (`162/162` other tests + `TrainCorridorServiceTest` `22/22` incl. `observedDelaySentinelOverridesWildcardAndEstHandlesMidnightWeeklyRollover` & `StationServiceRegressionAndQuotaTest` `21/21`) + Frontend `tsc -b && vite build` (`index-CU_x5sHf.js`, `TrainDetails-DeLnNX-E.js`).
- **Zero-Quota Warm `train:live` Re-Overlay on Cached Live Boards (`12:31 PM IST`, Dec 27, 2026):** Caught via `67771` at `MCI` (`12:24 PM`): RailRadar's `/stations/MCI/live` board showed `12:21 PM` (`+0h 17m`, `PF 3`) from the last confirmed stop (`RLW`), while `67771`'s live tracking page showed `12:50 PM` (`+0h 47m`, `PF 2`). Added `overlayWarmTrainLiveCache(...)` inside `StationServiceImpl.getLiveStationBoardDetails(...)` cache-hit path (`0` extra API calls), re-merging fresher 2-min `train:live` per-station ETAs, delays, platforms, and departures, recomputing stale `expArr`/`expDep`, filtering/re-sorting the board, and skipping cancelled/already-departed rows. Verified: **`67/67` Backend tests passed** (`BoardAndJourneyDisruptionEnrichmentTest` `10/10` incl. `overlaysWarmTrainLiveCacheOntoCachedLiveStationBoardWithZeroExtraCalls`, `StationServiceLiveBoardReconciliationTest` `14/14`, `StationServiceRegressionAndQuotaTest` `21/21`, `TrainCorridorServiceTest` `22/22`).
- **Real Elapsed Positioning, Redis-Backed Delay Memory & `20`-Call Accuracy Budget (`12:52 PM IST`, Dec 27, 2026):** Caught via `67771` vs `12724` & `22647` at `12:42 PM`: (1) replaced hardcoded `0.45` in `locateLiveTrainInWindow(...)` with per-train `computeElapsedSegmentFraction(..., false)` using strictly each nearby train's own live timestamps (`Math.abs` distance guard for `dirSign = -1`), so fast `12724` (`0.90`) stays `AHEAD` of slower `67771` (`0.71`) instead of flipping `BEHIND`; (2) registered Redis-backed `corridor:delay` (`6h` TTL) and `corridor:cleared` (`30m` TTL) in `CacheConfig.java` with write-through/fallback inside `TrainCorridorService` so delay memory survives Render restarts/redeploys; (3) raised `MAX_LIVE_TRAIN_PROBES` **`8 → 18`** (`12`-thread pool, `8s` timeout; `<= 2` boards + `<= 18` probes = **`<= 20` calls worst-case cold, `0` warm**), configurable anytime via **`APP_CORRIDOR_MAX_PROBES`** (`app.corridor.max-probes`, clamped **`8..18`**, e.g. `8`, `10`, `12`, `18`), with `dedicatedDelayedCap = min(5, max(1, maxProbes - 6))`, `MAX_SPARE_DELAYED_PROBES` **`2 → 6`**, `DELAYED_FALLBACK_MAX_MINS` **`12h → 15h`**, and `MAX_CORRIDOR_TRAINS` **`20 → 24`**. Verified: **full Backend suite `166/166` green** (`TrainCorridorServiceTest` `24/24` incl. `honorsConfigurableMaxProbesBetween8And18AndClampsOutOfRange`).
- **Rare-Topology Corridor Hardening — Reversal Loops, Missing Coords & Placeholder Categories (`02:20 PM IST`, Dec 27, 2026):** Hardened `TrainCorridorService` (**`0` extra RailRadar or SQL calls**, zero impact on normal routes/categorized stations): (1) **reversal loops / repeated station codes** — `loadCorridorRowsForCodes` deduplicates by `trainNumber@stationCode@seq` (preserving return visits) and `inferDirectionSign` checks the outgoing consecutive window pair around a train's latest active live stop (reporting `-1` on a `B → C → B` return leg) plus duplicate-code guards in `sharedStops`; (2) **missing / `(0.0, 0.0)` coords** (affecting **`2,573 / 10,794` = `23.8%`** of `stations_data.json`) — added `hasValidCoord(lat, lng)`, inward scan in `computeWindowDirectionVector`, zero-coord filtering in `buildJunctionBranches`, `fallbackBearingCode` lookup along the branch when the immediate neighbor lacks coords, and balanced `LEFT`/`RIGHT` fallback instead of `hashCode() % 2`; (3) **missing / placeholder `newCategory`** (caught `32` rows with `"-"`/`"--"` in `stations_data.json`, incl. `BRY`, `MYGL`, `EKNR`) — added `isMissingCategory(...)` (`null`, blank, `-`, `--`, `NA`, `N/A`, `NONE`, `NULL`), `isJunctionOrMajorHubWithMeta`, and `effectiveHubTierRank` promoting only verified/live `>= 4`-platform hubs to tier `4` while keeping explicit categories (`NSG1..6`, `SG1..3`, `HG1..3`) untouched. Verified: **`167/167` Backend tests** (`mvn clean test` `166/166` existing + `TrainCorridorServiceTest` `25/25` incl. `handlesReversalLoopsMissingEdgeCoordsAndMissingCategoryMetadataSafely`).
- **Passenger-Friendly Junction Branch Naming (`03:35 PM IST`, Dec 27, 2026):** Caught `Howrah Cabin side` at `HWH` and `Vijayawada Bulb side` at `BZA` confusing passengers. Added `isTechnicalJunctionPoint(...)`, `resolveReadableBranchName(...)`, and `formatReadableBranchLabel(...)` in `TrainCorridorService` (**`0` extra SQL or RailRadar calls**): live branch trains passing through technical points (`CABIN`, `BULB`, `BYPASS`, `YARD`, `OUTER`, `SIDING`, `GOODS`, `PANEL`, `BLOCK HUT`, `CHORD`, `DEPOT`, `WORKSHOP`, `LOCO`, `SHED`, `TRIANGLE`, `REVERSAL`) stay grouped on the same single steel spur while voting the most frequent real passenger station beyond them (up to `8` hops out, e.g., `Howrah Cabin side` → **`Liluah side`**); normal stations (`Warangal side`, `Dornakal side`, `Kazipet side`) are untouched; and empty technical structural stubs with `0` live trains are skipped. Verified: **`TrainCorridorServiceTest` `26/26` green** (incl. `replacesTechnicalCabinBranchNamesWithReadablePassengerStationAndSkipsEmptyBulbStubs`).
- **Full Per-User Cloud Sync & Guest-Safe Data Isolation (`04:32 PM IST`, Dec 27, 2026):** Signed-in accounts now keep **all** account data isolated in PostgreSQL across logouts, Render restarts, and reinstalls while **guest accounts stay fully functional on device**: (1) added `User.preferredLanguage` plus 5 new JPA entities & repositories (`blog_tips`, `blog_tip_likes`, `railai_messages`, `user_bookmarks`, `user_pnr_history`) with `ddl-auto: update`; (2) added strictly authenticated `UserAccountDataController` (`/api/v1/user/**`: `settings`, `bookmarks`, `pnr-history`, `railai/history`); (3) persisted `RailAiController` turns **only** for signed-in users (`guest` stays stateless) and migrated `BlogServiceImpl` tips/likes from RAM `ConcurrentHashMap` to PostgreSQL (idempotent likes per user, `401` for anonymous tip posting, author locked to `principal.getName()`); (4) enforced strict ownership (`403`) on `NotificationPreferencesController` (`GET`/`PUT /preferences`, `GET /active-reminders`) and `PnrReminderController` (`GET /reminders`) blocking cross-account access AND blocking unauthenticated access to registered account emails while keeping pure guest emails working. Verified: **full Backend suite `170/170` green** (`30` suites, incl. `UserDataIsolationAndPersistenceTest`).

---

### 0f. `Near / Crossings` Live Corridor Schematic & Auto-Expanding Junction Platforms
**Date & Time:** Dec 25, 2026 • 05:15 PM IST

- **Before the Update:**
  Opening a train's live status showed only that single train's timetable and map—there was no quick track-schematic view showing which trains were running **ahead**, **behind**, or **crossing** in the opposite direction along the same corridor, or visually depicting multi-platform junctions and terminals.
- **After the Update:**
  - **Top `Running` | `Near / Crossings` Switcher (`TrainDetails.tsx`, `TrainCorridorNearView.tsx`):** Added a clean segmented tab right in the Train Details header (`Running` remains the default, keeping the timeline mounted for instant **0-extra-API** switching back).
  - **Quota-Safe Corridor Crossing Engine (`GET /api/v1/trains/{trainNumber}/corridor`, `TrainCorridorService`):**
    - Loads the **`±4` station window** and overlapping trains from PostgreSQL in **1 batch `JOIN FETCH`** (`TrainStationRepository.findByStationCodesWithDetails`, zero N+1), determines exact direction (`AHEAD`, `BEHIND`, `CROSSING`, `CROSSED`) from shared sequence order, peeks warm 2-minute `train:live` cache entries (**0 extra calls**), and fetches at most **1 cached 5-minute live board** for the corridor's focal hub (`<= 1` RailRadar call).
    - Skips cancelled cached trains and trains that already exited the corridor window, prefers stop-specific delays, computes real elapsed departure progress for your `CURRENT` train (with midnight rollover & `> 130 km/h` speed guard), and caps output cleanly at **12 nearby trains + your train (`13` cards)**.
  - **Verified & Auto-Expanding Station Platforms (`StationPlatformCatalog.java`):**
    - Ships **58** Wikipedia-verified major junction/terminal/central platform counts (`HWH` 24, `SDAH` 21, `CSMT` 18, `MAS` 17, `NDLS`/`DLI` 16, `SC`/`BZA`/`SBC` 10, `CHZ` 9, `WL` 4, `KZJ` 3, `KMT` 2).
    - Unlisted stations never guess a fixed count: they default to `AUTO` double-track rails and **auto-expand** dynamically whenever a real assigned `PF > 2` appears on the focal hub board, your train's live status, or warm nearby `train:live` cache entries.
  - **India-Wide Real Track Counts (`CorridorTrackService.java`, `CorridorTrackSegment`):**
    - Resolves real **`1 / 2 / 3 / 4` physical block-section tracks** anywhere in India via OpenStreetMap Overpass (`usage=main|branch`, 3-cut perpendicular bisector at `35% / 50% / 65%`, `1.8 m` split-way dedup, mirror fallback `overpass-api.de` → `overpass.kumi.systems`, `6s` timeout, `5m` error cooldown, **zero RailRadar quota**).
    - Handles wide / long non-stop corridors (`> 1.25°` / `> ~138 km`) via compact **union sample-box queries** (up to 18 boxes / 6 segments per call, max 2 calls, `1 / cos(lat)` longitude scaling) and uses a **distance-scaled curve-snap radius** (`2.5 km` on short city hops up to `6.0 km` on long curved/ghat lines).
    - Caches each canonical `min|max` pair in PostgreSQL (`corridor_track_segments`) with a **180-day in-place refresh** (preserving stale counts if Overpass fails), plus a real-time **`LIVE_EXPANDED` floor** in `TrainCorridorService` so the schematic never draws fewer tracks than live trains actively occupying a section.
  - **Smooth Continuous S-Curve Vertical SVG Schematic (`TrainCorridorNearView.tsx`):**
    - Renders real `1 / 2 / 3 / 4` corridor rails expanding cleanly into `2–6` station loops via continuous cubic **S-curve turnouts** (`buildTurnoutPairs`, zero dangling stubs or floating center loops), distance-proportional station gaps (`sqrt`-scaled with clean **`km`-only** labels — no `1L/2L/3L/4L` clutter along the rails), rail-snapped directional arrow pins (`▲` same direction, `▼` crossing), collision-free pill staggering, top-clamped 3-pass card de-overlapping for **10–12+ clustered trains**, clickable cards navigating straight to `/trains/{num}`, honest **`LIVE`** vs **`EST`** badges, 12-hour `AM`/`PM` clocks, `Xh Ym` delays, and non-green delay colors.
  - **Verified Test Coverage:** Full Backend suite passes **`140 / 140` tests across `28` suites** (including `CorridorTrackServiceTest`, `TrainCorridorServiceTest`, `BoardAndJourneyDisruptionEnrichmentTest`, and `DisruptionLookupHelperTest`).
  - **Overnight Rake-Date Accuracy & Chronological Live Board (`StationServiceImpl`, `DisruptionLookupHelper`, `StationBoardTrainDto`, `StationExplorer` — Dec 26, 2026 • 12:15 AM IST):**
    - Fixed overnight disruption bleed (e.g. `17035 Balharshah Express` `KZJ 10:50 PM → MCI 12:39 AM`): Live Board now uses strict origin-date matching (`allowTodayFallback = false`) so **26 Dec's** cancellation never marks the running **25 Dec** rake as `CANCELLED`.
    - Added `disruptionStartDate` to `StationBoardTrainDto` and `DisruptionLookupHelper.resolveForStationTimetable(...)` so Timetable shows an explicit affected station date badge + note (`Starts 26 Dec • arrives MCI 27 Dec (12:39 AM)`) on `All Days`, stays clean on `Today`/`Tomorrow`, and flags only the affected rake on its actual station date (also fixed the `arrivalDay - 1` day-filter offset).
    - Cleared stale `actArr`, `actDep`, `expArr`, `expDep`, `delayMinutes`, and `platform` on full cancellations in both fresh and cached Live Board paths (and guarded Row 4 in `StationExplorer.tsx`) so `CANCELLED` cards never show `Delayed by ...` or `PF`.
    - Merged `UPCOMING`, `SCHEDULED`, `NOT_STARTED`, `STATUS_UNAVAILABLE`, and `UNKNOWN` into priority bucket `3` so cancelled and diverted trains render at their true chronological clock slot instead of sinking to the bottom.
    - Fixed the `00:00 IST` midnight date mock flake in `StationServiceRegressionAndQuotaTest.test9_DelayedTrainEnteringWindow_IsIncluded`.
  - **Lifecycle, Disruption & Pre-Departure Guards (`Near / Crossings` — Dec 25, 2026 • Night):**
    - Both Frontend (`TrainDetails.tsx`, `TrainCorridorNearView.tsx`) and Backend (`TrainCorridorService`: `trimCancelledStops`, `isOwnTrainCompletedOrCancelled`, `isOwnTrainNotStartedOrFuture`, `isFirstDepartureMoreThan15mAway`, `isOwnTrainCurrentlyDiverted`) skip `/corridor` and focal-hub live-board fetches (**`0` RailRadar calls**) and display tailored notices whenever the selected rake is:
      - **`CANCELLED`** (full cancellations only; partial cancellations stay supported),
      - **`COMPLETED`** or reached its effective destination (including **short-terminated** rakes after trimming `skippedStations`, while ignoring `UPCOMING`/`SCHEDULED`/`isPredicted` final stops),
      - **`FUTURE_DATE`** (rakes starting tomorrow or later in IST),
      - **`NOT_STARTED` / `RESCHEDULED_WAITING` / `SHORT_ORIGIN_WAITING`** (no confirmed departure/arrival yet and first active departure — reflecting reschedules — is `> 15m` away; switches live automatically within `15m` of departure), or
      - **`DIVERTED`** (currently off-route outside active corridor stops, avoiding misleading original-route hub traffic).
  - **Strict Near-Now `HUB_LIVE` Window & Mobile Polish (Dec 25, 2026 • Late Evening):**
    - Filtered `HUB_LIVE` trains inside `TrainCorridorService` to **`[-35m .. +75m]`** around current IST time (always keeping `AT_STATION` / `ARRIVED`), so trains hours away from the hub (e.g., `Raipur SF Express` at `10:40 PM`, `17434` delayed to `3:50 AM`, or `8:40 AM` arrivals returned by RailRadar's uncapped `/stations/{code}/live`) are excluded until they are genuinely nearby; also normalized `17321` (`"Vasco-da-Gama"`) inside `/corridor`.
    - Live production confirmed real **`OSM` track lines** (`BG → YADD: 2, OSM`) and `SC` Live Board latency down to **`~11.1s`**.
    - Fitted mobile `Near / Crossings` cleanly inside **`390px`** (`min-w-[358px]`, responsive SVG `viewBox`, full `Exp 7:43 PM` without horizontal swipe), cleaned mobile `DURATION`/`HALTS`/`AVG`/`MAX` cards & dangling `•` in `TrainDetails`, compacted mobile `RailAI` FAB (`p-2.5 right-2`), and allowed long `StationExplorer` origin/destination names to wrap cleanly without clipping `(SKZR)`.
  - **Corridor-First Balance & Final Live Polish (Dec 25, 2026 • Night):**
    - Fixed mega-hubs like `SC` crowding out corridor trains (e.g., `12760` on `22692`) by prioritizing trains sharing `>= 2` corridor stops (`LIVE_CACHE` → `HUB_LIVE` → alternating ahead/behind `SCHEDULE_EST`), reserving at most `3` slots for perpendicular hub-only MMTS locals when corridor trains exist.
    - Extended `peekLiveCache(...)` across `today`, `yesterday`, and `2 days ago` (`0` extra RailRadar calls) so multi-day rakes like `22692` and `12760` match seamlessly; shifted `HUB_LIVE` `tRef` by `delayMinutes` when no actual timestamp exists (preventing delayed waiting trains from flipping to `DEPARTED`); and clamped ahead `Exp` times monotonically `>= prevStation + 1m`.
    - Updated `FoodOnTrackModal` (`Safe 0h 10m+ Halts`, `12h AM/PM` arrivals, `Escape` key close), resolved `SIPT` full names on `/local-metro` Local/MEMU (`getStationDisplayName`), cleaned Metro origin phrasing (`Board at <Station> · Towards <Terminal> (check station board)`), and kept 2D SVG corridor pills clear of right-shoulder `km`/station labels.
  - **Live Audit Fixes (Dec 25, 2026 • Evening):**
    - **`Near / Crossings` Direction, Spread & Badges (`TrainCorridorService`, `TrainCorridorNearView`):** Added geographic vector direction fallback (`dot(dst−src, windowEnd−windowStart)`) via 1 batch `stationRepository.findByStationCodeIn` lookup for hub-only `HUB_LIVE` trains, pinned hub-originating/terminating services honestly at the hub (`Starting at` / `Terminating at` instead of fabricating `"PREV – HUB"` labels), spread approaching/departed trains by real ETA/elapsed offsets, added `MMTS`/`SUB` category badges (fixing Suburban trains labeled `MEX`), switched ahead corridor stations to `Exp <12h>` when live omits non-stops, and replaced 1D pill clamping with **2D horizontal + vertical pill de-collision** so all 13 train-number pills remain visible.
    - **Non-Blocking OSM Overpass Warm-Up (`CorridorTrackService`):** Reads PostgreSQL `corridor_track_segments` synchronously (`< 5 ms`), returns `AUTO` immediately when Overpass mirrors are congested, and warms unseen pairs on a single deduplicated background thread (adding `overpass.private.coffee` mirror, `10s` async timeout, `10m` cooldown, and `INFO` logging).
    - **Corrupted Route Self-Healing & Faster Live Boards (`TrainServiceImpl`, `StationServiceImpl`, `LiveUpdatesController`, `JourneyServiceImpl`, `trains_data.json`):** Auto-detects and replaces stub/zero-distance DB routes (e.g., `12760` 11-stop `0 km` `MS` row) with a 1-hour retry cooldown; parallelized Pass 2A/2B/2C live probes via a 4-thread pool (`8s` wait) to cut busy-junction `SC` Live Board latency from `>20s` to `~3–5s`; added `X-Accel-Buffering: no` SSE headers + `8s` client REST fallback (eliminating stuck `Locating...`/`Syncing...`); fixed `17321` `"Vasco-da-Gama"` name; and removed synthetic `55 km/h` / hardcoded `108 km` distance guesses in favor of real corridor medians.
    - **UI & Formatting Polish (`LocalAndMetroPage`, `StationExplorer`, `TrainDetails`, `Home`, `BottomNavDock`, `stationUtils`, `stationGastronomy`):** Switched all Local & MEMU times to **12h `AM`/`PM`** and Metro/Food durations to **`Xh Ym`**; aligned `TrainDetails` bottom sheet delay colors (`amber` `< 2h`, `rose` `>= 2h`, `sky` early, `slate` on time); removed dangling origin `Exp:`; fixed `"Board at ... — Towards ..."` phrasing; resolved `SIPT`/`WADI` station names via `allStationsMeta.json`; standardized uppercase `AM`/`PM` and removed nested `<button>` warnings on `StationExplorer`; auto-closed opposite `Home` station dropdowns; and hid `BottomNavDock` on `lg+` desktop viewports (renaming `Alerts` → `Disruptions` with no misleading `"LIVE"` fallback badge).
- **Real-World Example:**
  On **Train `12760` (Charminar Express)** at **Ghatkesar (`GT`)**, tap **`Near / Crossings`** to see **Charlapalli (`CHZ`, `9 PF` verified)**, **`GT` (`4+ PF` auto-expanded when PF 4 is assigned)**, **`12764` Padmavathi SF (`AHEAD`, `LIVE`)**, and opposite-direction **`17012` (`CROSSING`, `▼`)** with zero quota spikes.

---

### 0e. Stale-Departure Accuracy, Cancelled Board Retention, Smooth GPS, Locked-Screen Alarms & Verified Metro Interchange Platforms
**Date & Time:** Dec 25, 2026 • 04:30 PM IST

- **Before the Update:**
  1. When a train was still sitting at a station (e.g. Kazipet), estimated/predicted upstream departure times could flip the card to **`DEPARTED`** early, deeply delayed stopping trains (like Krishna Express running `4h 45m` late) could still be missing from live boards, and recently-past fully **Cancelled** trains dropped off the Tirupati/station live board immediately. Partial-cancellation notices could truncate right after the arrow (e.g., showing only `K` instead of the full station name), and messages over 160 characters were cut short.
  2. In onboard GPS tracking (`MCI → PPZ → RDM`), icons could jump abruptly to the next station kilometers early, show `0 km/h` during slow starts (`4–9 km/h`), stay stuck on a station after departure, or keep showing `YOU ARE HERE` on a Metro stop already crossed.
  3. On locked Android 14–16 phones, closing the app and locking the screen could show only a notification while blocking background alarm ringing (because foreground-to-foreground service chaining is restricted by Android).
  4. Interchange cards such as Hyderabad **Ameerpet** displayed wrong platform numbers, and unverified lines guessed `Platform 1 / Platform 2`.
- **After the Update:**
  - **Accurate Live Board & Stale-Departure Protection (Backend `1c1b39d`):**
    - Expanded upstream non-actual provenance filtering (`predicted`, `estimated`, `calculated`, `inferred`, `projected`, `interpolated`, `scheduled`, `timetable`, `forecast`) and held trains at **`AT STATION`** whenever `currentLocation` reports `at-station`/`arrived` with no confirmed downstream stop (moving premature departures to `expectedDeparture`).
    - Added **Pass 2C** capped delayed stopping probes (`MAX_DELAYED_LIVE_PROBES_PER_REFRESH = 2`, `241..720` min past schedule, skipping full cancels and cleared departures) to surface deeply delayed stopping trains without burning quota on pass-throughs.
    - Retained fully **Cancelled** trains on Live Station Boards for **60 minutes past schedule** (`CANCELLED_BOARD_RETENTION_MINUTES = 60L`) as `STATUS_UNAVAILABLE` with **0 extra live API calls** (active trains always sort ahead of cancelled).
    - Lowered disruption DB freshness from `6h` to **`2h`** (`DB_FRESHNESS_HOURS = 2L`), raised concise disruption message cap from `160` to **`320` chars** with clean word-boundary truncation, and added **`?refresh=true`** on `/api/v1/trains/{trainNumber}/live` for manual refreshes only (background polls stay cached).
  - **Smooth GPS, Full Partial Cancels & Metro Crossing (Frontend `26d6790`):**
    - Added `GpsMotionState` hysteresis (`pendingArrMs` / `pendingDepMs`) and smoothed haversine delta-speed fallback in `offlineGpsTrainTracker.ts` so slow starts (`4–9 km/h`) show real speed, approaching stops stay `UPCOMING`, stopped trains show `At <Station>`, and departures flip consistently once moving — removing fabricated/future `Act:` timestamps.
    - Fixed the partial-cancellation endpoint regex in `liveStatusUtils.ts` so full station names appear instead of single letters.
    - Updated `MetroTrackingPage.tsx` (`isDepartedFromCurrent`) to flip crossed stops from `YOU ARE HERE` to `Crossed` promptly, removed duplicate `"towards <terminal>"` text on interchange cards, and synced fired alarm/stop state from `getNativeMetroState()` on resume.
  - **Locked-Screen Direct In-Service Alarm Ringing (Android `26d6790`):**
    - Replaced background FGS-to-FGS alarm chaining with direct in-service `CATEGORY_ALARM` full-screen notifications + `AlarmSoundPlayer.getInstance().startAlarm(this)` inside both `MetroTrackingService` (`ALARM_NOTIFICATION_ID = 8905`, `CHANNEL_ALARM_RING_ID = "railtrack_metro_alarm_ring_v1"`) and `AdaptiveTrackingService` (plus `AdaptiveSyncReceiver.triggerAlarmNow()` fallback), ensuring `firedKeys` only marks fired after audio starts.
    - Preferred fresh `GPS_PROVIDER` fixes over `NETWORK_PROVIDER` in `NativeAlarmPlugin` and `AdaptiveAlarmManager`, kept `AdaptiveTrackingService` alive while ringing, and prevented stopping a `METRO` alarm from killing active mainline alarms in `StopAlarmReceiver` / `NativeAlarmPlugin`.
  - **Verified Metro Interchange Platforms (`91 / 99` Mapped, Zero Guessing):**
    - Audited and corrected **91 of 99** interchange station-line platform mappings across Delhi NCR, Hyderabad (**Ameerpet** Red P1/P2 & Blue P3/P4, **MGBS**, **JBS Parade Ground**), Bengaluru (including **Jayadeva Hospital** Yellow/Pink), Mumbai (Lines 1/2A/3/7), Kolkata (`Esplanade`, `Noapara`, `Kavi Subhash`), Chennai, Pune, Ahmedabad, Nagpur, Kochi, and NCR Namo Bharat RRTS.
    - Replaced guessed `Platform 1 / Platform 2` fallbacks in `metroRouter.ts` with **`"Towards <Terminal> — check station board"`** for the **8** entries where online sources conflicted or didn't publish unambiguous numbers (`del-blue|Dwarka`, `del-pink|Netaji Subhash Place`, `del-pink|Durgabai Deshmukh South Campus`, `del-pink|Dilli Haat - INA`, `bom-line2a|Dahisar East`, `bom-line7|Dahisar East`, `adi-red|GNLU`, `adi-gift|GNLU`).
- **Real-World Example:**
  Boarding **Hyderabad Metro** at **Rasoolpura** toward **Miyapur** now shows **`Ameerpet: Platform 3 (Towards Raidurg) → Platform 2 (Towards Miyapur)`**. On mainline **MCI → PPZ → RDM**, a train accelerating slowly at `5:26 AM` reports `4 → 9 km/h` and transitions cleanly to **`DEPARTED`** instead of locking at `0 km/h`, while manually refreshing pulls fresh data (`?refresh=true`) and still preserves 12-hour `AM`/`PM` clocks and `Xh Ym` durations everywhere.

---

### 0d. Redesigned Live Board Cards, MEMU/EMU/DEMU `TRAINSET` Tagging & Exact Multi-Day Origin Tracking
**Date & Time:** Dec 18, 2026 • 12:45 AM IST

- **Before the Update:**
  1. Live Station Board cards stacked duplicate passage/departure lines (`Expected Passage` + `Actual Dep` showing the exact same time), used distracting bright green/blue circle dots next to `STOPS HERE` / `PASSES THROUGH`, included a redundant `Track Live` button on every card, and displayed `MEMU`/`DEMU`/`EMU` rakes ambiguously rather than standardized `TRAINSET` + structured category pills (`SUPERFAST`, `MAIL/EXPRESS`, `VANDE BHARAT`, `ORDINARY`, etc.).
  2. Searching **Trains Between Stations** or **Trip Planner** could check `runningDays` only against today's weekday—missing multi-day trains that started yesterday or two days earlier and still board today—and tapping through to Live Tracking from Live Board, Between-Stations, or Trip Planner didn't carry each rake's exact origin start date (`firstTrainJourneyDate` / `secondTrainJourneyDate`), while `planJourney` ran per-train and per-hub SQL queries during enrichment.
- **After the Update:**
  - **Calm, High-Signal Live Board Cards (`StationExplorer.tsx`, `RakeTypeBadge.tsx`):**
    - Distinct visual hierarchy for Stopping vs. Passing trains without green/blue emojis (`Halts Here`, `Passes Through`, `Halted (Non-Stop)`), `12-hour AM/PM` timings, single primary Actual-or-Expected time per field (zero duplicate `Expected Passage` + `Actual Dep` text), structured `LHB`/`ICF`/`TRAINSET` badges (`MEMU`, `DEMU`, `EMU` all render as orange `TRAINSET`) alongside formatted train classes and disruption badges/notes (`CANCELLED`, `DIVERTED`, `RESCHEDULED`, `PARTIALLY CANCELLED`).
    - Removed per-card `Track Live` button; tapping anywhere on the card tracks that exact live run (with a subtle chevron affordance), while the inline `Check Live` refresh button preserves `e.stopPropagation()`.
  - **Smart Diverted Junction & Pass-Through Grouping (`TrainDetails.tsx`):**
    - Off-route stations along a diverted corridor stay expanded in the main timeline **only** when RailRadar marks an explicit halt (`isHalt === true`, badged `Diverted Stop`) or the station is a major terminal/junction (`NSG1`–`NSG3` in `allStationsMeta.json` or `Jn`/`Junction`/`Terminal`/`Central`/`Cantt`, badged `Diverted Junction` + `Passes Through`). Smaller intermediate pass-through stations collapse cleanly into a unified `Show N non-stopping stations` (`Diverted Corridor`) block instead of fragmenting or posing as stops.
  - **Faster Data Retrieval, Compressed Transfer & Smoother Rendering:**
    - Enabled backend HTTP Gzip compression (`server.compression.enabled: true`), upstream `Accept-Encoding: gzip, deflate` decoding in `RailRadarClient`, trimmed giant raw JSON `INFO` log dumps to `DEBUG`/`INFO` levels, split the 4.14 MB monolithic bundle into lazy-loaded routes + dedicated Vite vendor chunks (`App.tsx`, `vite.config.ts`), parallelized `favorites` + `alerts` checks, and moved `TrainDetails` station lookups + timeline assembly to O(1) `useMemo` `Map`/`Set` structures.
    - Separated every train on Live Board, Station Timetable, and Trains Between Stations into distinct spaced rounded cards (`space-y-3` / `gap-4 sm:gap-5`, clear card borders & gutters), replaced bulky `PF` boxes with compact inline `PF X` pills (hidden when unassigned), converted Timetable slots to 12-hour `AM/PM`, and highlighted only `Passes Through` / `PASSED` pass-through trains instead of noisy stopping labels.
    - Eliminated green `On Time` / early delay boxes (`liveStatusUtils.ts`, `StationExplorer.tsx`, `TrainDetails.tsx`, `StationServiceImpl.java`): early / before-time arrivals now compute signed offsets (`computeClockDiffMins` or `AT STATION` ahead of schedule), show exact `Act` time + `Before Time (Xh Ym early)` in calm sky, render `On Time` in neutral slate, and color positive delays strictly yellow/amber (`< 2h`) or red (`>= 2h`).
    - Added universal `New Destination` / `New Source` (`(Non-Route Station)`) injection and structured plain-English disruption formatting (`parsePartialRouteOverride`, `formatCleanDisruptionMessage` across `TrainDetails`, Live Board, Timetable, Trains Between Stations, Local/Metro, and Disruptions) so short-terminated alternate terminals like `Asarva Jn (ASV)` appear clearly on both the banner and timeline while raw NTES notices read cleanly in Title Case + 12-hour `AM/PM`.
  - **Monotonic Downstream Bubble Lock & Distance-Proportional Timeline Spacing (`TrainDetails.tsx`):**
    - Fixed upstream `lastLocationInfo` substring collisions (e.g. `"Peddapalli"` swallowing `"Peddapalli Bypass Cabin"` when `PDPL` already `DEPARTED` and `PDLB` is `AT STATION`) using longest-name matching and a monotonic confirmed-stop floor across `liveStatus.stations`.
    - Scaled vertical track connectors proportionally to real track distance (`km`) across stopping halts (`0–340 px` up to `1,000+ km`), collapsed non-stopping blocks (`38–360 px` with `Show N non-stopping stations (XX.X km)`), and inner passing stations, with multi-day (`>24h`) speed-guarded travel progress and automatic icon handoff into collapsed non-stopping spans (placing the icon cleanly at exact `e.g. 75%` distance even when collapsed).
  - **Multi-Day Origin Date Propagation (`JourneyServiceImpl`, `JourneyOptionDto`, `TrainsBetweenStations.tsx`, `JourneyPlanner.tsx`):**
    - `planJourney(...)` validates each candidate against its shifted origin weekday (`boardingDate - (departureDay - 1)`) via `resolveOriginDateForBoarding(...)` and attaches exact `firstTrainJourneyDate` / `secondTrainJourneyDate` (with connecting arrival-day arithmetic via `computeTransferDepartureDate(...)`).
    - Between-Stations, Trip Planner (Leg 1 & Leg 2), and Live Board (`handleOpenLiveTrainFromBoard`) pass `?journeyDate=<originDate>&station=<code>` so trains that started yesterday or earlier still show up and track their true running instance (`Started <date>` chip displayed when origin precedes boarding date).
  - **Zero-N+1 Fast Lookup Structures (`JourneyServiceImpl`):**
    - Eliminated N+1 DB calls using batch `saveTrainsIfMissingBatch(...)` (`findByTrainNumberIn` + `saveAll`), `preloadStationsByCode(...)` (`findByStationCodeIn`), and a 30-minute cached `getCommercialHubStationsCached()` store (`HUB_STATIONS_TTL_MS = 30m`).
- **Real-World Example:**
  On **Manchiryal (`MCI`) Live Board** or when planning a trip today on a multi-day express that started yesterday, **Train `17033` (Singareni MEMU)** clearly shows an orange **`TRAINSET`** badge beside its `12h AM/PM` timing with zero duplicated lines, `CANCELLED`/`DIVERTED`/`RESCHEDULED` notices appear cleanly inline when active, and tapping the card opens the exact yesterday-started rake immediately with no extra DB latency.

---

### 0c. Live Board Recovery for Heavily Rescheduled `(HH:MM hrs. late)` & Deeply Delayed Trains
**Date & Time:** Dec 16, 2026 • 11:45 AM IST

- **Before the Update:**
  1. Official Indian Railways notices worded like `CHARLAPALLI(CHZ) at 04:35 (07:00 hrs. late)` did not match earlier `"rescheduled by ..."` regex rules, so the reschedule delay was not extracted on Live Board scans.
  2. When RailRadar's live station endpoint omitted `04xxx` special trains or `6–12+ hour` delayed trains, the past-train fallback (`PendingLiveProbe`) sorted strictly by original scheduled time (burying a train originally due at `01:00 AM` that was rescheduled `+7h` to `08:00 AM`), let non-stopping pass-through trains and already-cancelled trains compete for the `4` probe slots, and kept re-probing normal trains that had already departed hours earlier — starving both rescheduled and deeply delayed non-rescheduled trains.
- **After the Update:**
  - **Extended Reschedule Notice Parsing (`DisruptionLookupHelper`):** Now extracts `(HH:MM hrs. late)` and `(X hrs. Y mins. late)` advisories in addition to `"rescheduled by ..."` formats.
  - **Dedicated Isolated Rescheduled Probes (`StationServiceImpl` Pass 2A):** Past `RESCHEDULED` trains (`reschedDelay > 0`) measure their `12h` recovery window from their effective rescheduled passage time (`candPassage + reschedDelay`, working across morning, afternoon, and evening) in a dedicated `rescheduledProbes` queue (`MAX_RESCHEDULED_LIVE_PROBES_PER_REFRESH = 2`), leaving the **`4` slots** for normal and ordinary delayed trains completely untouched.
  - **Stopping Priority & Cleared-Departure Memory (`StationServiceImpl` Pass 2B):** Stopping trains (`priority = 1`) rank ahead of non-stopping pass-through trains (`priority = 2`), full `CANCELLED` trains skip probing, and once any probe confirms a train already departed beyond retention (`DEPARTED > 20m` or passed downstream stations), `clearedPastTrainsMs` prevents re-burning probe slots on subsequent refreshes — automatically freeing probes for deeply delayed (`5–12h` late) non-rescheduled trains behind them.
- **Real-World Example:**
  At **Manchiryal (`MCI`)** at **11:25 AM IST**, **Train `04122` (Charlapalli – Prayagraj Amrit Bharat Express)** — originally due at `01:00 AM`, officially rescheduled `+7h 00m` (`08:00 AM`), and delayed further to arrive at `11:20 AM` (`10h 20m` late) — plus deeply delayed stopping trains like **Train `12521`** (`09:15 AM` → `11:38 AM`) are now recovered cleanly on the Live Board without crowding out normal trains.

---

### 0b. Multi-User Shared RailRadar Quota Savings, Zero-Duplicate Schedulers & Faster Searches (Batch SQL)
**Date & Time:** Dec 16, 2026 • 12:45 AM IST

- **Before the Update:**
  1. Two phones tracking the same train (with different cities or different lead times like 45 min vs 60 min before arrival) woke up on independent timers, frequently missing each other's 2-minute backend cache and triggering extra RailRadar requests.
  2. Server-side PNR dynamic reminders fetched live status **twice** in a row when triggered, and Delay Alerts, Active Alerts list, and Reminders bypassed the shared 2-minute `train:live` cache (`_current` vs `_<date>` keys were isolated too).
  3. Diverted-train disruption lists, train searches, and station search fallbacks queried/saved rows one by one in loops (`N+1` database queries), slowing down responses.
- **After the Update:**
  - **Clock-Aligned Shared Polling (`AdaptiveAlarmManager`, `AdaptiveSyncReceiver`, `AdaptiveTrackingService`):** Phones align background sync wake-ups for **both Landmark (`0m`) and Dynamic (`15m/30m/45m/60m` before) alarms** onto common wall-clock grid slots (`15m`, `10m`, `5m`, `2m`) with a `+5s..+25s` per-device spread (`+20s` backup offset in `AdaptiveTrackingService`), so multiple users on the same train naturally share the backend's 2-minute `train:live` cache without changing alarm trigger precision, `AlarmClock` ringing, or offline GPS safety.
  - **Cache Cross-Warming & Zero-Duplicate Schedulers (`TrainServiceImpl`, `AlertServiceImpl`, `TrainDelayAlertScheduler`, `TravelReminderScheduler`):** All alert/reminder jobs route through `TrainService.getTrainLiveStatus`, deduplicate same-train rows per sweep, pass live status directly instead of double-fetching on trigger, and cross-warm `_current` and today's `_<startDate>` via `putIfAbsent`.
  - **Single-Query PostgreSQL Batching (`TrainDisruptionServiceImpl`, `TrainStationRepository`, `TrainServiceImpl`, `StationServiceImpl`):** Diverted skipped stops, train station-name lookups, and external search fallbacks now run single `IN` batch queries and `saveAll` calls.
- **Real-World Example:**
  If two passengers on Train **16094** set mobile alarms 1 hour and 45 minutes before arrival (even for different cities), overlapping checks inside the aligned 2-minute cache trigger **0 extra RailRadar calls**, while any PNR reminders or delay alerts for that train share one fetch per sweep.

---

### 0a. Diverted-Route Skipped Stops, Generic Cabin Snapping & Smart Live Diversion Tracking
**Date & Time:** Dec 15, 2026 • 11:50 PM IST

- **Before the Update:**
  1. On **Disruptions & Alerts**, diverted cards parsed `between A to/- B` (missing railway notices worded with **`and`**, like *"Between Melpakkam (MLPM) and Gudur Jn (GDR)"*) and did not display a **`Skipped:`** station list below diverted advisories.
  2. In **Train Details**, diverted routes did not automatically strike through scheduled main halts and non-stopping intermediate stations strictly inside the diverted span unless RailRadar `/live` explicitly flagged every single stop. Worse, if Indian Railways named an off-route operating cabin (e.g., `Melpakkam Cabin (MLPM)`) absent from that train's regular timetable, the diverted boundary matcher failed to match and left bypassed stops looking normal.
  3. On live diverted runs (e.g., after the train had already crossed the diversion and rejoined the mainline near Samalkot), earlier live-status logic could trap the train icon on the first departed diverted station (`Arakkonam Jn`) or diversion entry (`Katpadi`), leave intermediate diverted stops (`Korukkupet`, `Gummidipundi`, `Sullurupeta`) marked `UPCOMING`, repeat the entry station's `km` on diverted stops, and trigger food-stall pills on diverted pass-through stations.
- **After the Update:**
  - **Zero-API Skipped Stops & Off-Route Cabin Snapping (`RailRadarClient`, `TrainDisruptionServiceImpl`, `StationServiceImpl`, `DisruptionsPage`, `TrainDetails`):** Extracts upstream `skippedStations` (and `multipleExceptions`) on `/trains/exceptions` and resolves intermediate halts from PostgreSQL `train_stations` with `0` extra RailRadar calls. Whenever one diversion boundary is an off-route railway cabin/bypass anywhere in India (using the 126+ seeded cabins in `stations` or a 24h negative-cached one-time coordinate lookup), both Backend and Frontend generically snap it to the nearest on-route main junction within `≤ 100 km` on the valid side of the known boundary.
  - **Main & Intermediate Stop Strike-Through + Clean Diverted Route View:** Both regular halts and non-stopping intermediate pass-through stations inside `(fromIdx, toIdx)` are struck through and badged **`Skipped (Diverted)`**; `Show Diverted Route` adds a concise **`Bypassed Route`** summary bar, collapses minor diverted pass-through stops cleanly, removes fake copied distances and food badges on diverted stops, and fixes duplicate `Skipped` pills.
  - **Accurate Live Icon Pin & Post-Diversion Release:** While the train is actively inside a diverted corridor without live diverted-stop progress, the train icon pins cleanly at the entry junction until the rejoin station (`toIdx`) is reached; if live diverted stops are reported, it advances to the **latest** active diverted station; and once the rejoin station or downstream stops (`reachedToOrBeyond`) are reached, the pin releases immediately to the train's live location (`bottomSheetTelemetry` skips bypassed stops too) while marking all earlier rendered stops (`itemIdx < bubbleTimelineIdx`) as **`DEPARTED`**.
- **Real-World Example:**
  On Train **22503 (Dibrugarh Vivek SF Express)** diverted between **Melpakkam (`MLPM`)** and **Gudur Jn (`GDR`)**, `MLPM` resolves generically to the nearest upstream junction (**Katpadi `KPD`**), all bypassed halts and intermediate stops through **Pakala / Tirupati / Renigunta** strike through as `Skipped (Diverted)`, the live diverted view tracks cleanly via **Arakkonam → Perambur → Vyasarpadi → Tiruvottiyur**, and once past Gudur near **Samalkot (`9 km to Samalkot Jn`)**, the icon sits accurately at **Dwarapudi** while passed diverted stops show `DEPARTED`.

---

### 0. Full-Screen Mobile Modals, Edge-to-Edge Pages, Back-Gesture Navigation & Strict Hours Formatting
**Date & Time:** Dec 15, 2026 • 04:30 PM IST

- **Before the Update:**
  1. Large delays and durations in live status, delayed starts, map radar pins, notifications, and WhatsApp shares showed raw minutes like **`+1086m Delayed Start`** or **`1086 mins late`** instead of hours, and **Delayed Start** or small delays (`1–10m`) incorrectly rendered in **green** text.
  2. Opening **Alarms & Custom MP3 Ringtones** or **Alerts & Preferences** from the mobile menu rendered inside the sticky `backdrop-blur` navbar, clipping the modals to half the screen height instead of showing the full page.
  3. Tapping **Track Live** on a train from the **Live Station Board** and pressing Back reset `StationExplorer` back to the **Scheduled Timetable** tab and re-fired extra network calls; pressing Back on mobile also didn't consistently close stacked modals/drawers without triggering page reloads or extra API calls.
  4. Nested `px-*` and `max-w-*` containers left empty dark margins on both sides of mobile pages.
- **After the Update:**
  - **Strict `Xh Ym` Formatting & Semantic Delay Colors Everywhere:** Standardized delays, delayed starts, halts, trip durations, layovers, and ETAs to `Xh Ym` (e.g., `+18h 6m Delayed Start`, `0h 45m late`) across `TrainDetails`, `StationExplorer`, `MapTracker`, `JourneyPlanner`, `TrainsBetweenStations`, `DisruptionsPage`, `LocalAndMetroPage`, `MetroTrackingPage`, `RingingAlarmOverlay`, `webNotificationService`, and `whatsappShareService`. Any positive delay (including Delayed Start and `1–10m` delays) now always renders in amber/rose warning colors — never green.
  - **Full-Screen Portal Modals & Edge-to-Edge Mobile Layout:** Moved all modals (`AlarmCockpitModal`, `NotificationPreferencesModal`, `CustomSoundManagerModal`, `LockScreenTestAlarmModal`, `StationWakeUpAlarmModal`, `DisruptionAlertModal`, `FoodOnTrackModal`, `WelcomeGuideModal`) into `document.body` React Portals with `100dvh` full-screen mobile presentation and safe-area insets, and removed redundant outer horizontal gutters across all pages so content stretches cleanly edge-to-edge.
  - **Smart Back-Gesture Handling & Zero-Extra-API Return:** Added a LIFO `useModalBackGesture` stack for both Capacitor Android hardware/edge-swipe back and mobile browser `popstate` back gestures; synced `StationExplorer` `mode` (`LIVE`/`SCHEDULED`/`FOOD`/`FACILITIES`) and `hours` into URL query params alongside client TTL caches for station timetable, live board, weather, favorites, `TrainsBetweenStations`, and `JourneyPlanner` so returning from **Track Live** stays directly on **Live Station Board** with **0 extra API calls**.
  - **Single-Flight Telemetry/Disruption Deduplication & Restart-Safe Catalog Sync:** Added key-striped synchronization inside `CacheConfig.ResilientTtlCache` + `@Cacheable(sync = true)` across `train:live`, `train:exceptions`, and `train:exceptions:summary` (plus cross-component `tryReserveSyncSlot` coordination between `AdaptiveSyncReceiver` and `AdaptiveTrackingService`) so concurrent alarm/client wakeups never fire duplicate RailRadar calls, and persisted catalog sync state in PostgreSQL (`app_sync_state`) so `TrainCatalogSyncService` skips redundant `/v1/lookup/trains/compressed` calls on restarts/redeploys within 24 hours.
  - **Zero-API Guaranteed Rake Badges Across All Boards:** Updated `TrainCategoryHelper`, `StationServiceImpl`, `JourneyServiceImpl`, and `TrainServiceImpl` so guaranteed rolling-stock classes (Vande Bharat / Namo Bharat → `TRAINSET`; Rajdhani, Shatabdi, Duronto, Tejas, Humsafar, Gatimaan, Amrit Bharat, Antyodaya → `LHB`) display badges immediately on Live Station Boards, Scheduled Boards, and Trains-Between-Stations searches with zero extra API calls, even before their Coach Position tab has been opened once.
- **Real-World Example:**
  You open **Vijayawada (`BZA`) → Live Station Board (`4h`)**, tap **Track Live** on a train showing **`+18h 6m Delayed Start`** in amber text, check its route, and swipe Back. You land right back on the **Live Station Board (`4h`)** at your exact scroll position with **0 extra API calls**; opening **Alarms** or **Alerts & Preferences** fills the entire mobile screen cleanly and closes smoothly on back swipe.

---

### 1. Permission-Free Metro Demo Simulation & Android 15/16 Foreground Service Hardening
**Date & Time:** Dec 15, 2026 • 03:24 PM IST

- **Before the Update:**  
  Tapping **Simulate** inside the Live Metro Tracker unexpectedly popped up a Location permission prompt even though Demo Simulation doesn't use real GPS. Worse, on newer Android 15/16 phones, if Location permission wasn't granted yet when starting Simulation, Android immediately blocked the background Metro tracker and closed the app cleanly off the screen. Additionally, the backup recovery blocks inside the mainline train tracking and ringing services lacked modern Android type guards if the operating system ever restricted a background start.
- **After the Update:**  
  - **Zero-Location Demo Mode:** Metro Demo Simulation now runs entirely as a timer/data background service without asking for GPS or Location access — tapping **Simulate** starts immediately whether Location is allowed or denied, while still keeping full lock-screen `0.5x` / `1x` / `2x` alarms working seamlessly. Real-life **Metro Live GPS** and **"I am in train"** onboard tracking still request Location only when actually needed.
  - **Safe Foreground Recovery Across All Alarms:** Both mainline train tracking and alarm ringing services now recover safely without crashing on Android 15/16 devices if a strict battery/OS rule blocks a fallback foreground start, while leaving normal Adaptive Alarms and Landmark Alarms completely untouched.
- **Real-World Example:**  
  You open a **Hyderabad Metro** route on an Android 15/16 phone, deny Location access, and tap **Simulate (`0.5x`)**. Instead of prompting again or crashing back to the home screen, the simulated train glides smoothly from station to station cleanly, and still rings loudly over the locked screen before your interchange and final destination.

---

### 2. Rescheduled Trains Auto-Shift to New Arrival Time on Live Station Board
**Date & Time:** Dec 15, 2026 • 02:20 PM IST

- **Before the Update:**  
  Suppose a train was scheduled to pass Mancherial at **1:00 PM**, and Indian Railways announced that the train was **Rescheduled by 2 hours** (so it would actually pass at **3:00 PM**). Because the train had not even started from its origin yet, the live feed often showed `0` minutes delay. As a result, the Live Station Board treated it as a **1:00 PM** train: if you opened the board at **12:30 PM**, it appeared at **1:00 PM** instead of **3:00 PM**, and if you checked the board at **2:00 PM**, the train had already disappeared because the app thought 1:00 PM was in the past.
- **After the Update:**  
  Even before live delay telemetry begins updating on the tracks, the board automatically reads the reschedule timing from the disruption notice (whether written as *"Rescheduled by 2 hrs"*, *"Rescheduled by 2 hrs 15 mins"*, *"Rescheduled by 45 mins"*, or *"Rescheduled to 3:00 PM"*). It adds that shift to the scheduled arrival and passage times so the train stays inside the live board window, sorts chronologically at its true new time, and swaps `"Delayed by"` wording for clear **`Rescheduled`** labels.
- **Real-World Example:**  
  Train **12791** is scheduled at **1:00 PM** and gets rescheduled by **2 hours** to **3:00 PM**. You open the Live Station Board at **2:00 PM** (`8h` window). Instead of missing the train, you see it sitting right in the **3:00 PM** slot showing **`3:00 PM Rescheduled`**, original `1:00 PM` Scheduled below, a **`Rescheduled by 2 hrs 0 mins`** pill, and a yellow **`RESCHEDULED`** tag.

---

### 3. Cancelled, Partially Cancelled, Diverted & Rescheduled Warnings Across All Train Search Boards
**Date & Time:** Dec 15, 2026 • 01:55 PM IST

- **Before the Update:**  
  Detailed cancellation and diversion badges only appeared inside the dedicated Disruptions page or after opening an individual train's tracking screen. If you searched a **Station Live Board**, **Station Scheduled Board**, **Trains Between Stations**, or **Local / MEMU Trains**, a cancelled or diverted train still looked completely normal — labeled `UPCOMING`, `SCHEDULED`, or `NEXT` — putting passengers at risk of turning up at the platform for a train that wasn't running.
- **After the Update:**  
  Every train search board now cross-checks the cached daily Indian Railways disruption ledger in one instant batch without making a single extra external API call:
  - **Station Live & Scheduled Boards:** Replaces misleading `UPCOMING`/`SCHEDULED` pills on cancelled trains with a bright red **`CANCELLED`** badge, adds **`PARTIAL CANCEL`**, **`DIVERTED`**, and **`RESCHEDULED`** pills with short reason text right on the card, and shows a **`Disrupted`** count chip in the board header.
  - **Trains Between Stations (Direct & 1-Transfer Connecting Routes):** Evaluates both the direct train and **each individual leg** of a connecting route using the travel date you picked (including multi-day trains that left their starting station a day earlier).
  - **Local / MEMU / DEMU / Passenger Tab:** Displays disruption tags and skips cancelled trains when choosing the highlighted green `NEXT` upcoming train.
- **Real-World Example:**  
  You search **Mancherial to Secunderabad** with a transfer at **Kazipet** for today. If the Kazipet MEMU (Leg 1) is cancelled due to track maintenance while Charminar Express (Leg 2) is diverted, Leg 1 shows a red **`CANCELLED`** badge (*"Cancelled for track maintenance"*) and Leg 2 shows a purple **`DIVERTED`** badge right inside the journey card before you even open either train.

---

### 4. Continuous Metro Wake-Up Alarm (Interchanges & Final Stop), `0.5x` Speed & Lock-Screen Demo Mode
**Date & Time:** Dec 15, 2026 • 01:44 PM IST

- **Before the Update:**  
  Metro ride tracking only popped subtle banner and status-bar notifications 1 stop before a line change or final station — useful when wide awake, but easy to sleep through on a noisy train. In addition, Demo Simulation only ran at 1 fixed speed, and locking your phone screen paused the demo simulation because screen sleep froze in-app timers.
- **After the Update:**  
  - Added a dedicated, full-screen continuous **Wake-Up Alarm** for Metro journeys that wakes the screen, rings loudly on the phone's alarm audio channel, and vibrates at **every line-change interchange** and **your final stop** — completely separate from mainline Express train alarms.
  - Gives passengers two trigger choices below the header: **`Leave Prev Stop`** (begins ringing as soon as the Metro departs the station prior to your stop — after moving roughly `250 m` away, getting within `650 m` of your stop, or after a `75`-second underground tunnel backup timer if GPS disappears) or **`1 Stop Early`** (rings right when you pull into the previous station).
  - Added **`0.5x` | `1x` | `2x`** simulation speed toggles and moved Android Demo Simulation into the native background service so even if you **lock your phone screen**, the simulated Metro keeps moving station-to-station and triggers the full-screen alarm over the lock screen.
- **Real-World Example:**  
  You board **Hyderabad Metro** at **Miyapur** heading to **Parade Ground** (transferring at **Ameerpet** from Red Line to Blue Line), select **`Leave Prev Stop`** and **`0.5x`** demo speed from home, and lock your phone. Shortly after the simulated train leaves **SR Nagar**, your locked phone wakes up and rings loudly for **Ameerpet Interchange**; you tap **Turn Off Alarm**, lock the phone again, and it rings a second time after leaving **Begumpet** before **Parade Ground Final Stop**.

---

### 5. Permanent 30-Day Per-Station Coach Position, Engine Reversal & Platform Cache
**Date & Time:** Dec 15, 2026 • 11:55 AM IST

- **Before the Update:**  
  Base coach order for a train (like Engine → SL1 → SL2 → B1) was cached for 30 days, but when checking coach position specifically at a selected station (to know if the engine reversed direction and which platform the train uses there), the station lookup only lasted 24 hours in temporary cache and re-queried the upstream API on future days.
- **After the Update:**  
  Alongside the 30-day base coach formation, the platform number and engine-reversal orientation for each boarding station are also saved permanently in the database for 30 days.
- **Real-World Example:**  
  On Monday you open Train **12723** at **Secunderabad** and check Coach Position (`Platform 1`, `Reversed: Yes`). When another user — or you again next week — checks Train **12723** at **Secunderabad**, the app returns the exact platform and coach direction straight from the database with **0 external API calls**.

---

### 6. Real-Time 3D LHB/ICF Coach Viewer, Rake Badges, Seat Finder & Crisp HD Labels
**Date & Time:** Dec 15, 2026 • 12:53 AM IST – 01:59 AM IST

- **Before the Update:**  
  Checking a train's coaches showed a basic list or simple flat block diagram with no real sense of whether the coach was red LHB or blue ICF, no interactive cabin walkthrough, no standalone tool to locate your berth without tracking a specific train, and small crowded PC navigation links.
- **After the Update:**  
  - **LHB / ICF Badges Everywhere:** Displays **`LHB`** (red pill), **`ICF`** (blue pill), or **`TRAINSET`** (orange pill) right beside train names on Train Details, Station Boards, Trains Between Stations, and Journey Planner whenever known (completely hidden when unknown so cards never show messy `N/A` text).
  - **Authentic 3D Coach Cabin & Exterior:** Built an interactive 3D night-scene coach supporting real Indian Railways layouts across **`1A`** (24/18 berths, lockable cabins & coupes), **`2A`** (52/46 berths), **`3A`** (72/64 berths), **`3E`** (80/83 berths), **`SL`** (80/72 berths), **`HA`** (hybrid 1A+2A), **`2S`** (108 seats), **`CC` / `EC`** (LHB, ICF & Garib Rath), **Vande Bharat `CC` / `EC`**, and glass-roof **Vistadome `EV`**. Features realistic curved coach roofs, LHB horizontal white stripes, open vestibule doors with handle bars, side-berth partition walls, an **Open Top View** roof button, whole-seat glowing gold highlight frames, and crisp HD seat-number labels that stay hidden when behind cabin walls.
  - **Standalone Where Is My Seat (`/seat-finder`) & Shortest-Door Walk:** Enter any coach type + LHB/ICF + seat number (even offline), and the 3D camera smoothly glides inside from whichever door (Front Door or Back Door) is closer to your berth and lights up your exact berth/seat.
  - **Cleaner PC Header & Curved Dropdowns:** Grouped secondary PC header tabs into a **More** dropdown, widened desktop page containers, and added rounded custom dropdown selectors aligned safely for mobile screens.
- **Real-World Example:**  
  You hold **Coach `B3`, Seat `15` (Side Lower)** in an LHB **3A** coach. Open **Seat Layout**, select `3A` + `LHB`, enter **`15`**, and click **3D Walk**: the camera smoothly enters through the **Front Door** (closer than the back door), follows a glowing green floor path along the corridor, and highlights the entire **15 SL** mattress inside the bay with clear surrounding **LB / MB / UB / SL / SU** partitions.

---

### 7. Race-Safe Station Search, Multi-Day Active Disruptions & Rake Start-Date Labels
**Date & Time:** Dec 14, 2026 • 01:50 PM IST

- **Before the Update:**  
  1. When typing **`MCI`** fast in station search, an older slower network response for **`MC`** could arrive half a second later and overwrite the dropdown, making stations like `MC` jump above **`MCI`** after a brief flicker.  
  2. When choosing **"Today"** in the Disruptions hub, the count jumped lower or higher compared to specific calendar dates because multi-day trains that departed yesterday/day before and were still disrupted today weren't aligned clearly, confusing users into thinking today's morning departure was cancelled when it was yesterday's rake.
- **After the Update:**  
  Slower outdated autocomplete responses are discarded so exact station code matches always stay locked at position #1. The **"Today (All Active Now)"** view now fetches the full active multi-day sync batch consistently, matches summary KPI counts accurately, and adds an explicit **`Started <date>`** badge on every disruption card so users immediately see which physical rake start date is affected.
- **Real-World Example:**  
  On Dec 14, selecting **Today** displays a **`Started Dec 13`** pill on a long-distance express that started in New Delhi on Dec 13 and passes Mancherial on Dec 14 — instantly clarifying that the Dec 14 origin departure is not the cancelled rake.

---

### 8. Weekly Newsletter Email Rendering Fixes & Instant Story Loading
**Date & Time:** Dec 14, 2026 • 11:49 AM IST

- **Before the Update:**  
  Weekly **Rail Gazette** digest emails looked broken in Gmail/Outlook mobile (malformed cards, mismatched pro tips, missing story images, and redirect URLs pointing to fallback links), and tapping a story link from the email briefly showed a loading error or blank page while waiting for the backend to wake up.
- **After the Update:**  
  Emails now use universally compatible inline HTML `<table>` layouts with clean cards, verified travel pro tips, balanced multi-category stories, and live configured Vercel/Render URLs. On the app side, opening any story link immediately renders bundled/cached story chapters and photography before refreshing quietly in the background.
- **Real-World Example:**  
  Opening Sunday morning's weekly newsletter in Gmail on Android displays crisp formatted story previews and Pro Tips cards cleanly; tapping **"Read Full Story →"** on *Shimla: The Timeless Queen of the Hills* opens the full illustrated article instantly with zero cold-start wait.

---

### 9. Live Station Board Snapshot Recovery, 20-Minute Departed Window & Non-Stop Halts
**Date & Time:** Dec 13, 2026 • 05:54 PM IST – 07:13 PM IST

- **Before the Update:**  
  Live station boards suffered from trains abruptly vanishing the second they arrived or departed, non-stopping trains stopped unusually at a station due to crossing traffic looking confusing, `AT STATION` pills being tiny and hard to spot, and station endpoint names showing duplicated codes like `Kazipet Jn (KZJ) (KZJ)`.
- **After the Update:**  
  - Added a rolling **Station Snapshot Ledger** (`150`-minute memory) that remembers trains seen earlier and reconciles disappeared trains cleanly using live telemetry.
  - Stopping trains holding at a platform stay visible up to **2 hours** (`STOPPING`) or **30 minutes** (`Terminating`) with a bold **`AT STATION • Xm`** elapsed timer right beside **`🟢 STOPS HERE`**.
  - Unscheduled crossing/signal halts on non-stop trains appear as **`HALTED (NON-STOP)`** (up to 20 minutes).
  - Trains that actually left stay visible for **20 minutes** with a **`DEPARTED • Xm ago`** red/slate indicator controlled by a toggleable **`Show Departed`** pill, heavily delayed trains are looked back up to **36 hours**, duplicate station code brackets are cleaned up, and cards expand edge-to-edge on mobile.
- **Real-World Example:**  
  User 1 opens **MCI Live Station Board** at **1:50 PM** while Dakshin Express arrives at **1:52 PM** and departs at **1:54 PM**. When User 2 opens MCI at **2:05 PM**, Dakshin Express doesn't vanish — it remains visible under **`Show Departed`** labeled **`DEPARTED • 11m ago`** with its **1:52 PM** Actual Arrival and **1:54 PM** Actual Departure times.

---

### 10. One-Tap Station Google Maps Redirects, Updated Hub Categories & Clean Local Layout
**Date & Time:** Dec 11, 2026 • 11:11 PM IST

- **Before the Update:**  
  When nearby hub stations (e.g. a train leaving from Ramagundam instead of Ravindrakhani) appeared in search results, users had to switch apps manually and type the station name into Google Maps to check driving time. Local tab controls were also bulky on small phones.
- **After the Update:**  
  Added compact **`Maps`** buttons directly beside nearby stations and inside the nearby panel that launch Google Maps directions to that railway station's exact GPS pin, synced updated official Indian Railways `NSG` hub categories on server boot so major junctions always rank ahead of small halts, and streamlined the Local/MEMU tab into a tidy 3-bar interface.
- **Real-World Example:**  
  Searching **Secunderabad to Lingampalli** when a direct train leaves from **Kacheguda (`KCG`)** lets you tap the blue **`Nearby • Maps`** chip on the card to immediately open turn-by-turn Google Maps directions to Kacheguda Railway Station.

---

### 11. Dedicated Live Metro Tracking View (`/metro/track`) & Closed-App Android Service
**Date & Time:** Dec 08, 2026 • 11:20 AM IST

- **Before the Update:**  
  Checking Metro routes only offered an inline tracker widget inside the Metro Guide tab; if you turned off your phone screen or switched to another app while riding, no background alerts fired.
- **After the Update:**  
  Added a full-screen dedicated **Live Metro Tracker** page featuring:
  - Compact top **`Current Station ➔ Next Station`** cards with get-down/transfer cues.
  - A smooth-gliding directional arrow on the compact top mini-map and vertical colored Metro line timeline.
  - Nearby **Indian Railway stations** (clickable straight to their railway board) and **Bus Stops** listed beside every Metro stop.
  - A background Android Metro service that keeps watching your route via phone GPS and posts clear plain-English status-bar alerts when the screen is off or the app is swiped closed.
- **Real-World Example:**  
  Boarding **Delhi Metro Yellow Line** from **New Delhi** towards **Hauz Khas** displays nearby **New Delhi (`NDLS`) IR Station** and city bus stops beside stops, and even after locking your phone, pops a heads-up notification 1 stop before Hauz Khas telling you which platform/corridor to walk to next.

---

### 12. Zero-API Background GPS Alarms, Phantom Alarm Elimination, "You're Awake" Notification & Lock-Screen Dismissal
**Date & Time:** Dec 08, 2026 • 12:14 PM IST – 12:42 PM IST

- **Before the Update:**  
  Inside-train GPS mode saved battery only while the screen remained on; background wakeups still checked online APIs. In rare cases, rebooting a phone or stopping a leftover alarm could briefly flash a blank ringing alert, and dismissing an alarm while the phone was locked left the app open over your home screen instead of returning to the lock screen.
- **After the Update:**  
  - **0-API Background Satellite GPS Alarms:** When onboard GPS mode is enabled on a train, Android background wakeups compute train progression and ETA straight from satellite GPS distance markers with **0 internet or RailRadar API calls**.
  - **True Halt Duration & Clean 12h Times:** Keeps original station arrival times while trains sit stopped (so a 5-minute unscheduled halt doesn't reset to 1 minute) and ensures clean `AM`/`PM` formatting without duplicate suffixes.
  - **Phantom Blank-Alarm Prevention & Awake Confirmation:** Drops any unidentifiable background triggers cleanly, clears all alarm state on stop, posts an instant **`✅ You're Awake • Alarm Stopped`** confirmation notification, and calls lock-screen dismissal so Android returns straight back to your lock screen once you tap Stop or Snooze while locked.
- **Real-World Example:**  
  Your phone rings at **2:40 AM** on your locked screen 10 minutes before **Kazipet**. Without unlocking your phone with a PIN/fingerprint, you tap **`I AM AWAKE • STOP ALARM`**: the siren stops immediately, a `"You're Awake • Alarm Stopped for Kazipet"` notification confirms it, and the phone goes right back to the locked screen cleanly.

---

### 13. Partial Cancellation Splits, Past-Date Disruption History & True Operational Telemetry
**Date & Time:** Dec 04, 2026 • 11:24 AM IST – Dec 05, 2026 • 01:56 AM IST

- **Before the Update:**  
  Short-terminated and short-originated trains were lumped into generic cancellation counts without clearly separating which stations remained running vs. cancelled. On Delay Analysis cards, missing upstream data sometimes showed generic `85% / Grade A` placeholders, and unstarted trains occasionally leaked static route speed numbers.
- **After the Update:**  
  - Dedicated **`PARTIALLY CANCELLED`** KPI tiles, filter chips, and clear station-range boundaries showing exactly where a train starts/terminates on partial runs, archived in PostgreSQL by calendar date for fast historical lookups without extra API calls.
  - Removed synthetic fallback delay scores (displaying **`N/A`** honestly when data isn't reported), capped erratic GPS speed spikes cleanly, prevented unstarted trains from showing cruising speed, and added a dedicated full station-by-station delay breakdown page.
- **Real-World Example:**  
  If Train **17034** normally runs **Balharshah to Bhadrachalam** but is short-terminated at **Kazipet**, the Disruptions Hub files it under **`Partially Cancelled`**, highlights the active running stations cleanly, and clearly marks stations past Kazipet as cancelled.

---

### 14. Doze-Exempt Overnight Alarm Cadence, Battery Exemption Onboarding & N+1 Performance Boost
**Date & Time:** Dec 04, 2026 • 01:39 AM IST – Dec 04, 2026 • 04:18 PM IST

- **Before the Update:**  
  Modern Android Doze power-saving could silently defer background train-delay sync checks overnight by 9+ minutes, 15-second network timeouts could fail while free cloud servers woke up from sleep, and loading train routes & station boards triggered dozens of sequential per-station database queries (slowing page loads).
- **After the Update:**  
  - Switched background delay checks onto high-priority **AlarmClock** scheduling (Doze-exempt) with a realistic multi-tier distance/time ladder (`60m` far out → `20m` → `10m` → `5m` → `3m` → `2m` → `1m` → `45s` → `30s` final approach) aligned with backend cache windows so a full 12-hour trip uses minimal API quota while still catching every delay shift.
  - Extended server wakeup timeout tolerance to **45 seconds**, added **Battery Optimization Exemption** onboarding checks in the Alarm modal, added Day 1 / Day 2 / Day 3 timeline dividers + a smooth draggable **Live Telemetry Bottom Sheet**, and eliminated N+1 database query waterfalls using single-batch station and route lookups.
- **Real-World Example:**  
  You arm a **4:30 AM** alarm before going to sleep at **10:00 PM**. Every adaptive check wakes reliably despite Doze mode, survives a 35-second cloud backend cold start cleanly, catches a **1-hour** overnight delay at **1:00 AM**, and pushes your alarm smoothly to **5:30 AM**.

---

### 15. Daily Catalog Sync, Regional Live Radar Map, Route Mini-Map, Local Trains & 854-Stop Metro Guide
**Date & Time:** Dec 03, 2026 • 02:02 PM IST – 07:57 PM IST

- **Before the Update:**  
  Brand-new `0xxxx` holiday special trains missing from the original database couldn't be found via local search, the map screen could only follow a single searched train, train details lacked an embedded mini-map and offline GPS mode, and users had no dedicated Local/MEMU or Metro route planner.
- **After the Update:**  
  - Added an automatic **24-hour catalog sync** updating all **10,768+ trains** daily and saving newly discovered special trains on the fly.
  - Launched the **Zoom-Aware Regional Live Radar** (plotting active hubs and directional moving train arrows across whichever region you pan over, capped at 1 API call per hub every 5 minutes), the **Animated Bottom Navigation Dock**, the **Explore Hub**, and an in-page **Route Mini-Map** with the **"Are you inside the train?"** offline GPS toggle and non-running day warnings.
  - Added **All-India Local / MEMU / DEMU / Passenger** boards across **10,794 stations** with auto-scroll to the next upcoming departure, plus an **18-city, 854-stop Metro & RRTS Guide & Route Planner** showing **`Fewest Exchanges & Fastest`**, **`Fastest Route`**, and **`Alternate Route`** options with platform transfer tips.
- **Real-World Example:**  
  Pan the Live Radar map over **Kazipet / Secunderabad / Vijayawada** and tap **"Find My Area"** — the radar locks onto the nearest major junction hub and plots moving green/cyan/amber train arrows heading along every corridor around you in real time.

---

### 16. 20 Himachal & Indian Railways 4K Heritage Stories + Story-Aware RailAI
**Date & Time:** Nov 17, 2026 • 11:57 AM IST – Nov 18, 2026 • 12:31 PM IST

- **Before the Update:**  
  The Stories hub had basic articles without dedicated 4K photography, and RailAI couldn't tell which story or heritage train you were reading about when opened from a story page.
- **After the Update:**  
  Expanded to **20 encyclopedic Indian Railways & Himachal stories** powered by **120+ progressive 4K photos**, uncropped edge-to-edge full-bleed cards, fast thumbnails, smooth 3D card transitions, and story-aware **RailAI** prompts pre-loaded with the story's primary route and booking tips.
- **Real-World Example:**  
  Reading the **Kalka–Shimla Toy Train** story and tapping **"Ask RailAI"** automatically asks with Himalayan Queen (`52455`) and Vistadome coach context attached, replying immediately with Kalka transfer timings and booking rules.

---

### 17. Physical Station Milestone Alarms, Operational Telemetry Card & 55 km Nearby Cluster Routing
**Date & Time:** Nov 10, 2026 • 02:54 PM IST – Nov 12, 2026 • 11:50 PM IST

- **Before the Update:**  
  Wake-up alarms only used arrival time countdowns (which wouldn't work on intermediate non-stopping stations where you simply want a heads-up), and **Trains Between Stations** only searched exact station codes — returning empty results if fast expresses skipped a suburb station (`RVKH` or `LPI`) and stopped 10 km away at `MCI` or `SC`.
- **After the Update:**  
  - Built **Physical Station Milestone Alarms** triggering by real kilometer progress & station sequence for **2-stations-before stops** and **non-stopping passing waypoints**, plus an **Operational Telemetry Card** (`Runs On`, average/max speeds, halt count, and 1-tap return train toggle).
  - Upgraded the catalog to **10,768 trains & 10,794 stations** with full alphabetical & number search, nationwide **55 km Nearby Bypass & Satellite Terminal Clusters** (including Hyderabad's 4th terminal Charlapalli `CHZ`, Mumbai Dadar `DR`, and state-wide bypass hubs), and smart filters that remove silly backtracking transfers while keeping genuine connecting hubs.
- **Real-World Example:**  
  Searching **Ravindrakhani (`RVKH`) → Secunderabad (`SC`)** with **Search Nearby** automatically discovers expresses departing nearby **Mancherial (`MCI`)** and **Ramagundam (`RDM`)**, clearly marked with a purple **`Nearby`** badge so you don't miss fast trains just 15 km away.

---

### 18. Unkillable Android Lock-Screen Alarms, Adaptive Delay Sync, Custom Ringtones & Multi-City Planner
**Date & Time:** Nov 04, 2026 • 12:18 AM IST – Nov 08, 2026 • 02:06 AM IST

- **Before the Update:**  
  Alarms depended on web audio inside the open app (which Android killed quickly once the phone locked), had no delay-aware rescheduling after arming, had no snooze or custom MP3 ringtone support, and lacked a dedicated Multi-City / Connecting Itinerary planner.
- **After the Update:**  
  - Engineered an unkillable native Android **Alarm Foreground Service + Adaptive Background Sync** using exact `AlarmClock` triggers, dual wake-locks, chunked custom MP3 audio looping, **Multi-Alarm support** across multiple stations/trains, **Smart Origin Sleep Back-Off**, **Dual Snooze** (`5-min clock` vs `5-min arrival buffer`), **`Awake`/`Snooze` confirmation emails**, **`1h`/`1.5h`/`2h` lead-time presets**, a **2-minute Lock-Screen Test Timer**, and an **Animated Welcome Guide**.
  - Launched **Dedicated Trains Between Stations** (with **12h AM/PM** clock formatting and Popular Corridors), **1-Transfer Junction Corridor Solver** (e.g. connecting `MCI → BZA → CGL`), and **Multi-City Journey Planner**.
- **Real-World Example:**  
  You arm a **30-minute** alarm with your custom MP3 ringtone before a **12:40 AM** arrival at Kazipet and lock your phone. When the train gets delayed by 45 minutes overnight, the adaptive background engine shifts your alarm to **1:25 AM** automatically, wakes the dark locked screen loudly, and plays your uploaded ringtone continuously until you tap **Stop** or **Snooze**.

---

### 19. Automated Brevo Emails, 1-Tap WhatsApp Sharing, Smart PNR & Exact IRCTC/UTS Fares
**Date & Time:** Oct 26, 2026 • 12:57 PM IST – Nov 03, 2026 • 11:56 PM IST

- **Before the Update:**  
  There were no live badges on station boards, no multi-rake isolation (yesterday's vs today's trains mixed on daily expresses), rough non-IRCTC fare guesses, no PNR confirmation predictor or charting countdown, no email or WhatsApp sharing tools, and no Indian Railways heritage stories.
- **After the Update:**  
  - **Multi-Rake Tracking & Live Station Boards:** Added live `AT STATION` / `DEPARTED` / `UPCOMING` indicators, separated yesterday's vs today's physical rakes cleanly by origin start date, and accelerated station boards with multi-layer caching.
  - **Official IRCTC & UTS Fare Engine:** Calibrated exact telescopic distance slabs and minimum chargeable rules across `1A`, `2A`, `3A`, `3E`, `SL`, `CC`, `EC`, `2S`, `EV`, General Unreserved (`GN`), Amrit Bharat, Toy Trains, and `1.3x` Special Fares.
  - **Smart PNR, 10-Hour Charting Clock & Food Guide:** Added PNR confirmation prediction, official 10-hour Indian Railways charting readiness countdowns, and a 8,500+ station delicacies & amenities directory.
  - **Full Notification Suite:** Added **1-Tap WhatsApp Sharing**, an **Alerts & Preferences Center**, **Password OTP Reset**, **Sign-Up Welcome Emails**, **Travel Day Morning Reminders**, **Email Station Board Snapshots**, **Email Itineraries (with Google Calendar button)**, **Wake-Up Backup Emails**, **Disruption Safety Alerts**, **Food-on-Track Emails**, and the weekly **Rail Gazette Newsletter**.
- **Real-World Example:**  
  Checking fare for **710 km Sleeper (`SL`)** now computes the exact IRCTC **₹435** tariff breakdown cleanly instead of rough estimates, and tapping **WhatsApp** on any station live board generates a clean readable train status message ready to send to family in one tap.

---

### 20. Initial Platform Launch, Local Search, Search History & RailAI Assistant
**Date & Time:** Oct 05, 2026 • 10:03 PM IST – Oct 25, 2026 • 07:11 PM IST

- **Before the Update:**  
  Initial project setup with raw empty search inputs and no saved search memory, no AI chat assistant, and no mobile Android wrapper.
- **After the Update:**  
  Launched the core **RailTrack India** web & Android Capacitor platform — pre-populated **8,184+ Indian Railway trains** for instant offline-capable autocomplete and smart 5-digit number suggestions, added **Recent Search Chips & History Filter Page**, integrated **RailAI** conversational intelligence (using live backend train/station/fare tools rather than guessing), configured Render cloud & Vercel deployments, and aligned mobile touch layouts.
- **Real-World Example:**  
  Typing `"127"` on Home instantly suggests matching trains (`12723`, `12724`, `12759`, `12760`) without waiting on slow upstream calls, remembers your recent searches as quick 1-tap chips below the bar, and lets you ask **RailAI** *"Is 12724 running late today and what is the 3A fare?"* for a real-data reply.

---

> **Last Updated:** Dec 15, 2026 • 03:24 PM IST
