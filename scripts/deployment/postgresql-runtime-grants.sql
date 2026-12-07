-- Run in a dedicated destination database after V001 and import verification.
-- Supply a fresh non-owner role with no memberships and psql -v runtime_role=...
-- Defaults to validation privileges; separately authorize -v enable_writes=true.
-- Use psql -X -v ON_ERROR_STOP=1 -1 to apply all statements atomically.
\if :{?enable_writes}
\else
\set enable_writes false
\endif
REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA public FROM :"runtime_role";
REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public FROM :"runtime_role";
REVOKE ALL PRIVILEGES ON SCHEMA public FROM :"runtime_role";
GRANT USAGE ON SCHEMA public TO :"runtime_role";
GRANT SELECT ON TABLE workers, contractors, jobs, applications,
    worker_allocations, daily_attendance, replacement_requests, replacement_offers,
    replacement_coverage, worker_reviews, analytics_validation_runs TO :"runtime_role";
GRANT SELECT ON TABLE attendance_corrections TO :"runtime_role";
GRANT SELECT ON TABLE archived_application_history, archived_application_worker_access,
    verified_worker_engagements TO :"runtime_role";
-- Hibernate validates the legacy table mapping; the route remains denied or read-only
-- according to the deployed security configuration. Grant data access only if approved.
GRANT REFERENCES ON TABLE labours TO :"runtime_role";
\if :enable_writes
GRANT INSERT, UPDATE, DELETE ON TABLE workers, contractors, jobs, applications,
    worker_allocations, daily_attendance, replacement_requests, replacement_offers,
    replacement_coverage, worker_reviews, analytics_validation_runs TO :"runtime_role";
GRANT INSERT ON TABLE attendance_corrections TO :"runtime_role";
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO :"runtime_role";
\endif
