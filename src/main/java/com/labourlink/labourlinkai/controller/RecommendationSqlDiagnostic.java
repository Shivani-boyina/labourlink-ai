package com.labourlink.labourlinkai.controller;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

record RecommendationSqlDiagnostic(String sqlState, int vendorCode, String driverMessage) {
    private static final Pattern MISSING_TABLE = Pattern.compile(
            "(?i)\\ATable '(?:[a-z0-9_-]+\\.)?([a-z0-9_]+)' doesn't exist\\z");
    private static final Set<String> MATCHING_OBJECTS = Set.of("jobs", "workers", "contractors", "applications",
            "worker_allocations", "replacement_coverage", "worker_reviews", "verified_worker_engagements",
            "archived_application_history", "daily_attendance", "replacement_offers", "replacement_requests");

    static RecommendationSqlDiagnostic from(RuntimeException failure) {
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var pending = new ArrayDeque<ExceptionLink>();
        pending.push(new ExceptionLink(failure, 0));
        SQLException deepest = null;
        int deepestLevel = -1;
        while (!pending.isEmpty()) {
            var link = pending.pop();
            if (!seen.add(link.exception())) continue;
            if (link.exception().getCause() != null) {
                pending.push(new ExceptionLink(link.exception().getCause(), link.depth() + 1));
            }
            if (link.exception() instanceof SQLException sql) {
                if (link.depth() > deepestLevel) {
                    deepest = sql;
                    deepestLevel = link.depth();
                }
                if (sql.getNextException() != null) {
                    pending.push(new ExceptionLink(sql.getNextException(), link.depth() + 1));
                }
            }
        }
        if (deepest == null) return null;
        String state = deepest.getSQLState();
        return new RecommendationSqlDiagnostic(state != null && state.matches("[A-Z0-9]{5}") ? state : "unknown",
                deepest.getErrorCode(), sanitize(deepest));
    }

    private static String sanitize(SQLException sql) {
        // Never emit free-form driver text, SQL, schema names, or parameter values.
        if ("42P01".equals(sql.getSQLState())) return "Table or view does not exist (name withheld)";
        if ("42501".equals(sql.getSQLState())) return "Database privilege denied";
        if ("42703".equals(sql.getSQLState())) return "Unknown column (name withheld)";
        if (sql.getErrorCode() == 1146 && sql.getMessage() != null) {
            var match = MISSING_TABLE.matcher(sql.getMessage());
            if (match.matches()) {
                String object = match.group(1).toLowerCase(Locale.ROOT);
                if (MATCHING_OBJECTS.contains(object)) return "Table " + object + " does not exist";
            }
        }
        return switch (sql.getErrorCode()) {
            case 1146 -> "Table does not exist (name withheld)";
            case 1142, 1143 -> "Database privilege denied";
            case 1356 -> "Invalid view or insufficient view privileges";
            case 1054 -> "Unknown column (name withheld)";
            default -> "Driver message withheld";
        };
    }

    private record ExceptionLink(Throwable exception, int depth) {}
}
