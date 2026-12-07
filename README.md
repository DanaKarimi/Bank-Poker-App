# ♠ BankPoker (BankJoker)

**Self-hosted, offline-first poker table ledger, real-time chip tracker, and automated debt-settlement platform** — live at **[bankjoker.ir](https://bankjoker.ir)**.

BankPoker eliminates spreadsheet errors and post-game settlement headaches for recurring poker clubs and home games. It provides a unified dark **Poker-Felt & Gold** experience across a **Native Android App (Jetpack Compose)** and a **Progressive Web App (React + Vite)** backed by a single self-hosted **Node.js + SQLite** server.

---

## System Architecture

```text
                       +-------------------------------------------+
                       |           Cloudflare Edge / Tunnel        |
                       |              https://bankjoker.ir         |
                       +---------------------+---------------------+
                                             | HTTP/2 (port 7844)
                                             v
+--------------------------------------------+--------------------------------------------+
|                              Ubuntu Self-Hosted Server                                  |
|                                                                                         |
|   +---------------------------------------------------------------------------------+   |
|   |  bankpoker-nginx (nginx:alpine, :80)                                            |   |
|   |  - Gzip level 6 + TCP framing (sendfile, tcp_nopush, tcp_nodelay)               |   |
|   |  - Persistent upstream keepalive (32 conns) to Node                             |   |
|   |  - Direct static /releases/*.apk & /releases/version.json serving               |   |
|   |  - WebSocket upgrade proxy for /socket.io/                                      |   |
|   +----------------------------------------+----------------------------------------+   |
|                                            | http://bankpoker:3000                      |
|                                            v                                            |
|   +---------------------------------------------------------------------------------+   |
|   |  bankpoker-app (Node.js + Express 5 + Socket.IO 4.8)                            |   |
|   |  - JWT Auth + RBAC (USER / Group ADMIN / SUPER_ADMIN)                           |   |
|   |  - X-Idempotency-Key Deduplication Middleware (processed_client_ops)            |   |
|   |  - Server-Authoritative Balance & Minimum-Transfer Settlement Engine            |   |
|   |  - Web Push (VAPID) + Optional FCM Notifications                                |   |
|   +----------------------------------------+----------------------------------------+   |
|                                            |                                            |
|                                            v                                            |
|   +---------------------------------------------------------------------------------+   |
|   |  SQLite 3 (/app/data/bankpoker.db)                                              |   |
|   |  - WAL Mode + PRAGMA busy_timeout=5000 + Composite Performance Indexes          |   |
|   +---------------------------------------------------------------------------------+   |
+-----------------------------------------------------------------------------------------+
                ^                                                     ^
                | REST + Socket.IO + X-Idempotency-Key                | REST + Socket.IO + SW Cache
                |                                                     |
+---------------+-----------------------+             +---------------+-----------------------+
|   Android App (v1.9 / code 10)        |             |   Web PWA (React 19 + Vite 8)         |
|   - Kotlin + Jetpack Compose + M3     |             |   - Tailwind CSS 3 + Lucide Icons     |
|   - Room SQLite (v9, Migrations 1->9) |             |   - Service Worker (bankpoker-v4)     |
|   - OkHttp IPv4-First DNS             |             |   - Inline Dark Boot Splash Screen    |
|   - FIFO Outbox + sync_id_map         |             |   - Mobile-First Bottom Sheets        |
|   - Mandatory In-App APK Updater      |             |   - SVG Rank Progression Bump Charts  |
+---------------------------------------+             +---------------------------------------+
```

### Technology Stack

| Layer | Technologies & Versions |
|---|---|
| **Android Client** | Kotlin, Jetpack Compose, Material 3, Room SQLite (Schema v9 with migrations `1→9`), Retrofit + OkHttp (`IPv4-first DNS`), Socket.IO client, `ConnectivityManager` NetworkCallback, FileProvider In-App APK Updater (`v1.9`, `compileSdk 35`, `minSdk 24`) |
| **Web Client (PWA)** | React `19.2`, Vite `8.2`, Tailwind CSS `3.4`, React Router `7`, Axios `1.20` (with auto-retry), Socket.IO Client `4.8`, Service Worker (`bankpoker-v4` immutable `/assets/*` cache) |
| **Backend & DB** | Node.js, Express `5.2`, Socket.IO `4.8`, SQLite3 `6.0` (`WAL`, `busy_timeout=5000`), `bcryptjs`, `jsonwebtoken`, `web-push` (`5s` timeout) |
| **Deployment & Edge** | Docker Compose (`bankpoker-app` + `bankpoker-nginx`), Nginx Alpine reverse proxy, Cloudflare Tunnel, PowerShell APK publisher (`publish-apk.ps1`) |

---

## Core Features

- **Live Poker Table Management:** Record `Buy-In` and `Exit` transactions with quick-add chip buttons (`+50`, `+100`, `+200`, `+500`, `+1000`), unified mobile bottom sheets for adding and editing transactions, real-time remaining chip validation, and instant Socket.IO synchronization across all seated devices.
- **Server-Authoritative Balances & Debt Settlement Engine:** Computes net club balances using `(totalExits - totalBuyIns) + (paymentsSent - paymentsReceived)` with strict sign formatting (`+$3,000` / `-$1,700` / `$0`) and generates minimum-transfer settlement plans.
- **True Offline-First Android Mode (`v1.9`):**
  - Cold-starts immediately into cached groups, tables, balances, and group members (`cached_group_members`) without forcing logout offline.
  - Create tables, seat players, record Buy-Ins/Exits, close tables (with immediate local balance recalculation), and record payments 100% offline.
  - Edits or deletions to still-pending offline Buy-Ins/Exits mutate or remove the pending Outbox payload in-place.
  - Strict FIFO `SyncOutboxManager` resolves local-to-server IDs via `sync_id_map`, attaches `X-Idempotency-Key` headers for zero-duplicate server replay, enforces a Room refresh barrier until `0` ops remain, and auto-flushes on network reconnect with a live `OfflineSyncBanner`.
- **All-Time Group Leaderboard & Historical Rank Progression:** Interactive SVG Bump Chart tracking player rank trajectories across closed sessions, paired with win-rate and net-profit standings.
- **Group Admin & Super Admin Controls:**
  - Group-scoped Admin Panel for promoting/demoting group admins, `$0`-balance-guarded soft member removal, and post-close table transaction corrections.
  - Super Admin dashboard with exclusive password-reset request management and full platform oversight.
- **Versioned APK Release Pipeline & In-App Auto-Updater:** Automated `scripts/publish-apk.ps1` uploads `BankPoker-v{version}.apk` and `version.json` to Nginx `/releases/`; the Android app checks `/releases/version.json` on launch and downloads/installs updates directly via `FileProvider`.

---

## Repository Structure

```text
BankPoker/
├── app/                     # Native Android app (Kotlin, Jetpack Compose, Room v9, Sync Engine)
│   ├── build.gradle.kts     # Android SDK config, versionCode & versionName
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── res/xml/file_paths.xml
│       └── java/com/bankpoker/app/
│           ├── data/        # Room entities/DAOs/migrations, Retrofit ApiClient, SyncOutboxManager, NetworkMonitor
│           ├── ui/          # Compose screens, bottom sheets, theme tokens, OfflineSyncBanner, AppUpdateDialog
│           ├── update/      # In-app APK updater (AppUpdateManager)
│           └── viewmodel/   # Debounced, refresh-barrier-protected ViewModels
├── server/                  # Node.js + Express + Socket.IO + SQLite backend
│   ├── package.json
│   └── src/
│       ├── server.js        # Express + Socket.IO entrypoint
│       ├── database/        # db.js (WAL, busy_timeout, pruning) & schema.sql
│       ├── middleware/      # auth.js (JWT + RBAC) & idempotency.js (X-Idempotency-Key)
│       ├── routes/          # auth, groups, tables, requests, sync, lookup, notifications, admin
│       └── services/        # Web Push & FCM notification dispatcher
├── web/                     # React + Vite + Tailwind Progressive Web App
│   ├── index.html           # Zero-dependency inline dark Poker-Felt boot splash screen
│   ├── public/sw.js         # bankpoker-v4 immutable asset cache Service Worker
│   └── src/                 # Pages, mobile bottom sheets, Bump Chart, Axios retry client
├── nginx/
│   └── default.conf         # Gzip, upstream keepalive, WebSocket proxy, /releases/ APK serving
├── scripts/
│   └── publish-apk.ps1      # Versioned APK + version.json publisher over SSH/SCP
├── Dockerfile               # Multi-stage production container build
└── docker-compose.yml       # bankpoker-app + bankpoker-nginx orchestration
```

---

## Setup, Build & Deployment

### 1. Run Backend & Web Locally

```powershell
# Backend (port 3000)
cd server
npm install
npm run dev

# Web PWA (Vite dev server)
cd ..\web
npm install
npm run dev
```

Build production Web bundle (`web/dist`):
```powershell
cd web
npm run build
```

### 2. Build & Publish Android APK (Windows PowerShell)

```powershell
# Compile Kotlin & assemble debug APK
.\gradlew.bat compileDebugKotlin assembleDebug --no-daemon

# Publish versioned BankPoker-vX.Y.apk + version.json to production /releases/
powershell -ExecutionPolicy Bypass -File .\scripts\publish-apk.ps1
```

### 3. Production Docker Compose Deployment (Ubuntu Server)

```bash
cd ~/BankPoker
docker compose up -d --force-recreate bankpoker nginx

# Health & Release Verification
docker compose ps
curl -i -s http://localhost/api/health
curl -s http://localhost/releases/version.json
```

---

## Release History (`v1.0` – `v1.9`)

| Version | Highlights |
|---|---|
| **v1.0** | Core stabilization: persistent Buy-In/Exit edits, player-grouped entry-fee history accordion, SQLite WAL + composite indexes, Room `MIGRATION_7_8`, self-service forgot password & admin-assisted reset, direct Web APK download. |
| **v1.1** | All-time Group Leaderboard & historical rank progression SVG Bump Chart across Server, Web, and Android. |
| **v1.2** | Canonical avatars/display names, table Member Picker, `$0`-balance-guarded soft member removal, and Group Admin Panel. |
| **v1.3** | Mobile-first bottom sheets, `+50` quick chip, unified Poker-Felt & Gold Android theme, versioned APK filenames, and mandatory in-app Android updater. |
| **v1.4** | Eliminated Android request storm & infinite `4xx` outbox retry loop, added `450–500ms` Socket.IO refresh debouncing, Nginx upstream keepalive, WebPush `5s` timeout, and SQLite `PRAGMA busy_timeout = 5000`. |
| **v1.5** | Unified Edit Buy-In & Edit Exit bottom sheets, removed cluttering Pending Requests from Group header, restricted Password Reset management strictly to `SUPER_ADMIN`, and fixed mobile Web notification dropdown alignment. |
| **v1.6** | Zero-flash inline dark boot splash screen, Nginx Gzip level 6 + route splitting, and Android OkHttp `IPv4-first DNS` with fast timeouts. |
| **v1.7** | Immutable Cache-First Service Worker (`bankpoker-v4`) for instant `0ms` refreshes, two-wave staggered Group API loading with automatic GET retries, and Nginx low-MTU TCP framing. |
| **v1.8** | Added installed app version footer badge in Android Profile screen. |
| **v1.9** | Server `X-Idempotency-Key` deduplication middleware (`processed_client_ops`) and full Android Offline-First architecture (Room `MIGRATION_8_9`, `sync_id_map`, offline members cache, in-place pending edits, strict FIFO sync, refresh barrier, and live `OfflineSyncBanner`). |
