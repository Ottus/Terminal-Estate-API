# On-Premises Backup, Restore & Integrity Drill Runbook

> **Scope:** Applies to the synthetic PostgreSQL 16 Compose stack (`pos-estate`). Production deployment requires Nigeria-localized synchronous standby replication, WAL archiving, encrypted off-host backups, and periodic quarterly restore drills owned by the bank's DBA team.

## 1. Roles & Pre-Conditions
- Backups and restores run as the migrator/admin role (`flyway_migrator` in Compose), **never** as `app_runtime_role` (which intentionally lacks DDL and archive-mutation rights).
- Do **not** print or commit `.env`, `JWT_PRIVATE_KEY_PEM`, `TX_HMAC_SECRET`, or unencrypted database dumps containing operational data.

## 2. Logical Backup (`pg_dump -Fc`)
From the repository root while the `postgres` container is healthy:

```powershell
$Stamp = Get-Date -Format "yyyyMMdd-HHmmss"
New-Item -ItemType Directory -Force -Path ".\backups" | Out-Null
docker compose exec -T postgres pg_dump `
  -U flyway_migrator `
  -d pos_estate `
  -Fc `
  --no-owner `
  --no-privileges > ".\backups\pos_estate-$Stamp.dump"
Get-FileHash ".\backups\pos_estate-$Stamp.dump" -Algorithm SHA256
```

*(Store the `.dump` file and its SHA-256 checksum on separate access-controlled storage in production.)*

## 3. Clean-Slate Restore Drill (Isolated Verification DB)
Verify backups against a **separate** verification database (`pos_estate_restore_check`) before ever overwriting live data:

```powershell
docker compose exec -T postgres psql -U flyway_migrator -d postgres `
  -c "DROP DATABASE IF EXISTS pos_estate_restore_check;" `
  -c "CREATE DATABASE pos_estate_restore_check;"

# Restore schema + data into the scratch DB
Get-Content -AsByteStream ".\backups\pos_estate-$Stamp.dump" | `
  docker compose exec -T postgres pg_restore `
  -U flyway_migrator `
  -d pos_estate_restore_check `
  --single-transaction `
  --exit-on-error
```

*(On Windows PowerShell 5.1, omit `-AsByteStream` and use `cmd /c "docker compose exec -T postgres pg_restore -U flyway_migrator -d pos_estate_restore_check --single-transaction --exit-on-error < .\backups\pos_estate-$Stamp.dump"` so binary bytes are never text-transcoded.)*

## 4. Post-Restore Integrity Checks
1. **Row-count reconciliation across core schemas:**
   ```sql
   SELECT 'estate.terminals' AS tbl, COUNT(*) FROM estate.terminals
   UNION ALL SELECT 'estate.terminal_assignments', COUNT(*) FROM estate.terminal_assignments
   UNION ALL SELECT 'journal.journals_hot', COUNT(*) FROM journal.journals_hot
   UNION ALL SELECT 'journal.journals_archive', COUNT(*) FROM journal.journals_archive
   UNION ALL SELECT 'journal.archive_manifests', COUNT(*) FROM journal.archive_manifests
   UNION ALL SELECT 'audit.audit_logs', COUNT(*) FROM audit.audit_logs;
   ```
2. **Verify append-only triggers survived restore:**
   ```sql
   SELECT tgname, tgrelid::regclass
     FROM pg_trigger
    WHERE NOT tgisinternal
      AND tgname IN ('trg_journals_archive_immutable', 'trg_audit_logs_immutable', 'trg_telemetry_events_immutable');
   ```
3. **Verify archived SHA-256 manifest chain via API:**
   Call `GET /api/v1/journals/terminals/{assignmentId}/verify?date=YYYY-MM-DD` (with a valid `RS256` Bearer token) for at least one archived day and confirm `"verified": true, "tampered": false`.
4. **Verify least-privilege role enforcement:**
   Re-apply role grants if restoring to a brand-new PostgreSQL cluster (`CREATE ROLE app_runtime_role ...` via Flyway `V1`), then confirm `app_runtime_role` cannot `UPDATE` or `DELETE` `journal.journals_archive` or `audit.audit_logs`.
5. **Drop scratch DB when finished:**
   ```powershell
   docker compose exec -T postgres psql -U flyway_migrator -d postgres `
     -c "DROP DATABASE pos_estate_restore_check;"
   ```

## 5. Honest Residual Risk (Same-DB SHA-256)
- A green `/verify` after restore proves **no accidental corruption or silent row loss** relative to the manifest **inside the same backup**.
- It does **not** prove absence of tampering by a rogue DBA or host root who altered both rows and `archive_manifests` before the backup ran.
- **Production mitigation:** anchor hourly/per-batch signed Merkle root digests externally to WORM/object-lock storage (separate admin domain + HSM/KMS) to close the up-to-24-hour pre-anchor poisoning window.

## 6. RPO / RTO Targets (`DESIGN.md` §6.2)
| Environment | Backup Mode | Target RPO | Target RTO |
| :--- | :--- | :--- | :--- |
| Local Compose PoC | Manual `pg_dump -Fc` | Demo only | Best effort |
| Production (`20k` POS) | Sync standby + continuous WAL archive + quarterly restore drill | `0` (sync standby) | `≤ 30 s` failover / tested PITR SLA |
