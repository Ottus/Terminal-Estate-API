# Terminal Estate API

Synthetic, air-gap-ready on-premises **POS Estate Monitoring & Electronic Journal Archive** backend built with **Java 25 LTS**, **Spring Boot 4.1.4**, **Spring Modulith 2.1.3**, **Flyway**, and **PostgreSQL 16** (zero H2).

- **Companion UI:** [`Terminal-Estate-Client`](https://github.com/Ottus/Terminal-Estate-Client) (React 19 + Vite 6 + TypeScript 5)

> **Disclaimer:** 100% synthetic terminals, merchants, and journals. Not connected to live bank feeds, OEM hardware, PTSPs, NIBSS NCS, UPSL, or NRS TMS. Not certified or legally "CBN-compliant."

---

## Core Architecture & Security Invariants
- **6 isolated PostgreSQL schemas** (`auth`, `estate`, `telemetry`, `journal`, `remote`, `audit`) + least-privilege `app_runtime_role` (zero DDL, zero `UPDATE`/`DELETE`/`TRUNCATE` on `journals_archive`, `archive_manifests`, `audit_logs`, and `telemetry_events`).
- **Dual HikariCP bulkheads & transaction managers:** `@Primary JpaTransactionManager` (`pos-live-pool`, `max 16`) serves `auth` (JPA), UI, telemetry, and alerts; dedicated `batchTransactionManager` (`DataSourceTransactionManager`, `pos-batch-pool`, `max 4`) keeps chunked journal batch writes atomic and isolated from live traffic.
- **3-phase batch journal ingest:** *(1)* validates inputs + runs one PostgreSQL `= ANY(?)` bulk assignment lookup (half-open `[valid_from, valid_to)` matching, preserving closed/swapped assignments) + pre-persistence `PiiRedactor` off-connection; *(2)* locks `expected_terminal_days` rows (`FOR UPDATE`), inserts hot chunks / late addenda, and updates day counts atomically on `pos-batch-pool`; *(3)* publishes `LATE_ARCHIVE_ADDENDUM` audit rows post-commit.
- **Geofencing & orthogonal PTSA health:** models CBN circular `PSS/DIR/PUB/CIR/001/003` (`70 m` limit, 2-ping hysteresis, `55 m` clear band, `> 50 m` low-accuracy suppression, `> 250 m` instant breach) plus decoupled `NIBSS` / `UPSL` health and `TID` hardware-swap history enforced via PostgreSQL `btree_gist` exclusion constraints.
- **Auth & anti-enumeration:** `RS256` JWT (`kid`, `iss`, `aud`, `exp`, `nbf`, `jti`, `sid`), refresh-token family rotation + reuse revocation, `BRANCH_OPS`-pinned self-registration (no hardcoded default `ADMIN`), header-authenticated SSE (`/api/v1/telemetry/stream`, zero JWT in URLs), and uniform `403` across cross-branch and missing IDs.
- **Honest boundaries:** `RemoteAgentPort` is bound to `MockedOemAgentAdapter` returning **`501 PENDING_OEM_SDK`** + immutable audit row. Compliance exports (`/api/v1/compliance/export`) emit `nosniff` + formula-neutralized CSV/JSON.

---

## Replicate Locally with Docker Compose (`prod` Profile)

The Compose stack runs `SPRING_PROFILES_ACTIVE=prod`, so it **fails fast** unless you supply an external `.env` with `RS256` PKCS#8/X.509 keys, `TX_HMAC_SECRET`, and `TELEMETRY_INGEST_KEY` (never commit `.env` or `*.pem`).

### Prerequisites
- Docker Desktop / Docker Engine + Compose v2
- `openssl` (on Windows, Git for Windows includes `C:\Program Files\Git\usr\bin\openssl.exe`)

### 1. Clone and Generate Ephemeral `.env`

**macOS / Linux (bash):**
```bash
git clone https://github.com/Ottus/Terminal-Estate-API.git
cd Terminal-Estate-API

TMP=$(mktemp -d)
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$TMP/priv.pem" 2>/dev/null
openssl pkey -in "$TMP/priv.pem" -pubout -out "$TMP/pub.pem" 2>/dev/null
PRIV=$(awk '{printf "%s\\n",$0}' "$TMP/priv.pem")
PUB=$(awk '{printf "%s\\n",$0}' "$TMP/pub.pem")

cat > .env <<EOF
POSTGRES_DB=pos_estate
POSTGRES_USER=flyway_migrator
POSTGRES_PASSWORD=$(openssl rand -base64 24)
APP_RUNTIME_PASSWORD=$(openssl rand -base64 24)
JWT_KEY_ID=pos-demo-k1
JWT_PRIVATE_KEY_PEM=$PRIV
JWT_PUBLIC_KEY_PEM=$PUB
TX_HMAC_SECRET=$(openssl rand -base64 32)
TELEMETRY_INGEST_KEY=$(openssl rand -base64 32)
EOF
rm -rf "$TMP"
```

**Windows (PowerShell 5.1 & 7+):**
```powershell
git clone https://github.com/Ottus/Terminal-Estate-API.git
cd Terminal-Estate-API

$Ossl = "C:\Program Files\Git\usr\bin\openssl.exe"
$Tmp = Join-Path $env:TEMP "pos-api-keys"
New-Item -ItemType Directory -Force -Path $Tmp | Out-Null
cmd /c "`"$Ossl`" genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out `"$Tmp\priv.pem`" 2>nul && `"$Ossl`" pkey -in `"$Tmp\priv.pem`" -pubout -out `"$Tmp\pub.pem`" 2>nul"
$Priv = ((Get-Content "$Tmp\priv.pem") -join '\n')
$Pub  = ((Get-Content "$Tmp\pub.pem")  -join '\n')
function New-RandomB64([int]$Bytes) {
  $Buf = New-Object byte[] $Bytes
  $Rng = [Security.Cryptography.RandomNumberGenerator]::Create()
  $Rng.GetBytes($Buf)
  $Rng.Dispose()
  return [Convert]::ToBase64String($Buf)
}

@"
POSTGRES_DB=pos_estate
POSTGRES_USER=flyway_migrator
POSTGRES_PASSWORD=$(New-RandomB64 24)
APP_RUNTIME_PASSWORD=$(New-RandomB64 24)
JWT_KEY_ID=pos-demo-k1
JWT_PRIVATE_KEY_PEM=$Priv
JWT_PUBLIC_KEY_PEM=$Pub
TX_HMAC_SECRET=$(New-RandomB64 32)
TELEMETRY_INGEST_KEY=$(New-RandomB64 32)
"@ | Set-Content -Path ".\.env" -Encoding ascii
Remove-Item -Recurse -Force $Tmp
```

### 2. Start the Hardened Stack
```bash
docker compose up -d --build --wait
```
All ports bind to `127.0.0.1` only:
- API: `http://127.0.0.1:8080` (Swagger disabled in `prod`)
- Management / Health: `http://127.0.0.1:8081/actuator/health` → `{"groups":["liveness","readiness"],"status":"UP"}`
- PostgreSQL 16: `127.0.0.1:5433`

### 3. Create Synthetic Users (Two Distinct Roles)
Self-registration (`POST /api/v1/auth/register`) is pinned to `BRANCH_OPS`:
- Register `ikeja@synth-bank.local` on `LAG-IKEJA-01` (`SW`) for branch-scoped access (3 active terminals, `SN-VER-0002` in `GEO_BREACH`, `SN-PAX-0003-NEW` with `₦75,000` vs `₦72,000` journal day on `2026-12-27`).
- Register a second email (e.g. `admin@synth-bank.local`) with its own password, then promote it via SQL for `Archive Day` and `Compliance Export`:
  ```bash
  docker compose exec -T postgres psql -U flyway_migrator -d pos_estate \
    -c "UPDATE auth.app_users SET role = 'ADMIN', branch_code = NULL, region_code = NULL WHERE email = 'admin@synth-bank.local';"
  ```
  Sign in again as `admin@synth-bank.local` so the new JWT carries `role = ADMIN`.

### 4. Tear Down
```bash
docker compose down -v
rm -f .env   # PowerShell: Remove-Item .\.env -Force
```
*(Removing `.env` requires `down -v` so the next startup does not hit a password mismatch with the old Postgres volume.)*

---

## Run Tests & Build from Source
Requires **Java 25 LTS** and **Docker** (Testcontainers PostgreSQL 16):
```bash
./mvnw -B clean verify         # Windows: .\mvnw.cmd -B clean verify
docker compose --env-file .env.example config
```

Latest verified result: **`BUILD SUCCESS`**, **18/18 tests passed** (`M1`–`M3` + `ModularityArchitectureTest`), CycloneDX SBOM (`128` components), JaCoCo (`80` classes), SpotBugs + FindSecBugs (**0 bugs / 0 errors**).

Backup/restore procedures live in [`docs/runbooks/backup-restore.md`](docs/runbooks/backup-restore.md).

---

## Key API Routes
| Area | Endpoints |
| :--- | :--- |
| Auth | `POST /api/v1/auth/register`, `/login`, `/refresh`, `/logout-all`, `GET /me` |
| Estate | `GET /api/v1/estate/overview`, `/terminals`, `/terminals/{assignmentId}`, `POST /swaps` (`ADMIN`) |
| Telemetry | `POST /api/v1/telemetry` (`X-Terminal-Key`), `GET /api/v1/telemetry/stream` (Bearer SSE) |
| Journals | `POST /api/v1/journals/batch` (`ADMIN`/`COMPLIANCE_AUDITOR`), `GET /terminals/{id}?date=`, `POST .../archive?date=`, `GET .../verify?date=`, `GET /missing` |
| Remote | `POST /api/v1/remote/terminals/{assignmentId}/actions` → `501 PENDING_OEM_SDK` |
| Compliance | `GET /api/v1/compliance/export?type=GEO_BREACH\|PTSA_DEGRADED\|MISSING_JOURNALS\|ARCHIVE_MANIFESTS&format=csv\|json` |

---

## Honest Scope Notes & Residual Risks
- Same-DB SHA-256 detects corruption and app-role mistakes, **not** a rogue DBA with host root — production requires external WORM/HSM digest anchoring (hourly checkpoints close the up-to-24h pre-anchor window).
- Batch ingest smoke test runs **1,000** rows in CI; `2M`/10-min sizing is analytical pending real PTSP sample files.
- `LATE_ARCHIVE_ADDENDUM` audit events emit right after `batchTransactionManager` commits (a JVM crash in that narrow window could miss the notification row while the archive manifest stays intact and hash-chained).
- SSO/OIDC + MFA, mTLS device attestation, RKI keys, and rate limiting/WAF are deferred to bank integration.
