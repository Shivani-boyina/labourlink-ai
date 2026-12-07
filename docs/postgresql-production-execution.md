# LabourLinkAI PostgreSQL production cutover

Status **NO-GO** until the production maintenance and cutover are separately approved. Current production uses AWS RDS MySQL at Render revision 349d3d9fdd9ee4c7096a4c180089ec2d27aa8b42. The isolated Singapore Render diagnostic verified direct Neon DNS, TCP, pgJDBC 42.7.15 with verify-full, authentication in 5,675 ms, and read-only SELECT 1. It ran on a separate Free instance. Record the approved candidate SHA and operator sign-offs in the private change record.

## Before the window

1. Recheck the production revision, branch, Auto-Deploy mode, Dockerfile, Docker command and health settings. Record the current MySQL and JWT secret references privately. Record backend, frontend and ML baseline HTTP health and the live database identity. Check Render and Neon usage and the projected storage footprint against the live Free dashboards. Stop if the shared quotas cannot cover the workload or any charge-generating action would be required.
2. Reconcile the DBA inventory against the reviewed baseline. The historical inventory had 13 tables, a security-invoker engagement view and no application triggers, routines or events. A fresh inventory that differs requires object-specific review. Confirm the AWS CA and MySQL VERIFY_IDENTITY path, disk encryption for the backup, and private operator access to the source and target. Record which clients can write to RDS, including automation, developer access and database events.
3. Prepare and test rollback access. Current MySQL revision starts Hibernate with ddl-auto=update and may mark the latest RUNNING analytics row FAILED. For a rollback to this revision, prepare a separately verified startup configuration with Hibernate validation or schema generation disabled, SQL initialization disabled, and no RUNNING analytics record. Rehearse with the same MySQL schema and an account without DDL privileges. Merely restoring the old Render settings is insufficient. Hold the cutover if this path has not been demonstrated.
4. Prepare fresh credentials in approved secret storage. Separate the owner/import role, Neon application role, MySQL rollback role and JWT key. Audit app role memberships, object ownership and PUBLIC grants. Privilege changes and rotation occur only in the approved window. A JWT key replacement requires users to sign in again.

## Freeze, snapshot and reconcile

1. After approval, turn production Render Auto-Deploy off, announce maintenance, stop application ingress and quiesce the current MySQL backend and all other writers. The current deployed revision does not implement APP_WRITE_FREEZE. Stopping ingress alone leaves direct requests and background processing possible. Drain all in-flight writes and analytics jobs, then suspend the current service or use an operator-verified equivalent that stops every writer. If suspension is the chosen mechanism, rehearse how the replacement starts with the frozen configuration before public traffic resumes.
2. The RDS DBA verifies that only authorized read-only snapshot operators can connect, no application writers or transactions remain, and no analytics run is RUNNING. Prevent new writes through the DBA-controlled access boundary until approval to reopen. Record the final accepted write and snapshot marker in the private change record. If another writer cannot be excluded, abort.
3. Take a complete logical backup to an approved encrypted path while the freeze holds. Use the authorized native hidden password prompt.

   ~~~powershell
   & $mysqldump --no-defaults "--host=$SourceHost" --port=3306 "--user=$DbaUser" --password --ssl-mode=VERIFY_IDENTITY "--ssl-ca=$AwsCa" --single-transaction --quick --no-tablespaces --set-gtid-purged=OFF --triggers --routines --events "--result-file=$EncryptedDump" labourlinkai
   if ($LASTEXITCODE -ne 0) { throw 'RDS backup failed' }
   Get-FileHash -Algorithm SHA256 -LiteralPath $EncryptedDump
   ~~~

4. Restore into a disposable isolated MySQL instance with the event scheduler disabled. Compare table and view definitions, columns, indexes, constraints, triggers, routines, events and auto-increment metadata. Compare per-table row counts and canonical fingerprints keyed by primary key. Confirm the password hashes and date/time values are included without displaying their values. Record source/restore agreement or stop. Keep the original encrypted artifact and checksum. If DBA permissions prevent complete backup, stop and obtain an approved complete backup.
5. Reconfirm the exact Neon project, branch, database, direct hostname and empty destination. Set PGHOST to the direct hostname, PGPORT=5432, PGDATABASE=neondb, PGSSLMODE=verify-full and a trusted PGSSLROOTCERT outside Git. Using a TLS-verified operator connection and the approved import identity, apply V001 transactionally. Use the restored immutable MySQL snapshot as import input. Inject the import environment variables from approved secret storage, with the MySQL CA and TLS verification enabled.

   ~~~powershell
   psql -X -v ON_ERROR_STOP=1 -1 -f src/main/resources/db/postgresql/V001__baseline.sql
   if ($LASTEXITCODE -ne 0) { throw 'Baseline failed' }
   python scripts/deployment/copy_mysql_to_postgresql.py --confirm-empty-destination --allow-absent-archives
   if ($LASTEXITCODE -ne 0) { throw 'Import or reconciliation failed' }
   ~~~

   Use the archive exception only when the fresh source has exactly the reviewed 13 tables and neither archive table. Otherwise reconcile the objects before proceeding. Capture the import report and independently verify PostgreSQL counts, fingerprint parity, password hashes, dates and timestamps, PKs, validated foreign keys, unique/check constraints, indexes, next identity values, both archives and engagement-view rows. No conflicting snapshots or partial results qualify.

## Deploy with writes frozen

1. Create a non-owner application login with no memberships, schema creation rights or inherited PUBLIC write access. Apply validation grants with verified psql connection settings and the target runtime role.

   ~~~powershell
   psql -X -v ON_ERROR_STOP=1 -1 -v "runtime_role=$RuntimeRole" -f scripts/deployment/postgresql-runtime-grants.sql
   if ($LASTEXITCODE -ne 0) { throw 'Validation grants failed' }
   ~~~

   Check effective table/sequence/database/schema permissions including PUBLIC. Use the runtime identity to confirm SELECT succeeds and DML, DDL and sequence advancement fail. The application filter and DB grants are independent controls. Preserve the separate import identity outside the runtime service.

2. Configure the existing production backend only in the separately approved window. Use SPRING_PROFILES_ACTIVE=postgresql, APP_WRITE_FREEZE=true, DB_POOL_MAX=3, DB_URL=jdbc:postgresql://ep-lively-hall-bi1qoisc.c-5.ap-southeast-1.aws.neon.tech:5432/neondb, DB_USERNAME and DB_PASSWORD from private secret storage. The profile verifies hostname and certificate using the Java trust store. Keep the existing SERVER_PORT, frontend and ML URLs, CORS, and a blank Docker command override. Initial bounds are pgJDBC connect 10 s, SSL response 10 s, login 20 s and socket 60 s, plus Hikari acquisition 30 s, validation 5 s, minimum idle 0 and maximum pool 3. These are starting limits, not measured worst cases. Check startup and recovery within the actual 512 MB Free instance before widening any limit. Render's shared Free hours and cold starts constrain production availability.
3. Deploy the exact approved candidate SHA with Auto-Deploy off. Verify actual production backend JDBC and connection security, safe startup, source freeze, and that direct mutation routes return 503. Verify existing worker and contractor login, dashboards, profiles, notifications if applicable, jobs, search and filtering, details, applications, recommendations and matching, attendance, replacement, progress, and analytics read paths. Exercise registration, job create/edit/close/delete, applications, hiring, attendance corrections and replacements during the isolated rehearsal, while keeping production read-only during validation. Verify the ML model digest ea57ff5513a99263abc182725e67b889e7c72266f6b255f33b3169c14f1995d0, ordered 16 features, backend-to-ML inference, response shapes and labeled fallback. No fit score should be shown as an employment probability.
4. Hold for separate approval to enable Neon writes. Once approved, apply enable_writes=true to the same grant script, confirm the intended privilege set, and change APP_WRITE_FREEZE=false as an approved production configuration change. Verify the approved revision and no concurrent MySQL writers. Watch new writes, errors, connection timeouts, resource use and domain invariants. Keep Auto-Deploy off until the connected branch is reviewed and the operator explicitly restores it.

## Rollback and costs

- Before any Neon writes, keep all writers frozen, restore the verified MySQL datasource and the startup-safe rollback configuration, confirm source object/record parity and public health, and reopen MySQL writes only after approval. Leave Neon unchanged for analysis.
- After Neon accepts any write, refreeze the application and database, take a verified Neon backup, capture the write boundary, and reconcile all Neon additions, updates and deletions into an isolated restore of MySQL. Check fingerprints, identities and domain constraints. Obtain separate approval before routing traffic to the reconciled MySQL database. A settings-only switch would lose newer records.
- Allow an initial two-hour planning window for the write outage including backup, restore, import, both backend starts and approval. It is a scheduling estimate, not an SLA. Read downtime begins when the original backend is stopped and ends after the frozen candidate is healthy. Measure full-sized timings before booking the window and agree a rollback deadline.
- Propose retaining AWS RDS for seven days after acceptance, subject to the owner's retention and cost approval. Check Cost Explorer and RDS inventories in the relevant Regions for the instance, storage, manual snapshots, automated backups and retained backups. Charges can continue during retention. No decommissioning or backup deletion occurs without separate explicit authorization. [AWS retained backup billing](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_WorkingWithAutomatedBackups.Retaining.html)
- At the approved transition, rotate previously exposed MySQL and JWT credentials with all consumers. Verify each replacement connection before revoking the previous secret. Use a separate fresh rollback credential during retention. Rotate import and operator credentials according to their exposure and destroy temporary copies at close. No rotation is authorized by this runbook alone.
