package com.live.monitor.dolphin;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/** Read-only accounting: definitions without observed runs are never instance counts. */
public final class DolphinRunSummary {
    private DolphinRunSummary() {}

    public static List<Map<String, Object>> filter(
            List<Map<String, Object>> rows, String date, String start, String end) {
        return rows.stream()
                .filter(r -> inTime(r, start, end))
                .filter(r -> empty(date) || date.equals(text(r, "etl_date")))
                .collect(Collectors.toList());
    }

    public static Map<String, Object> missing(
            List<Map<String, Object>> definitions,
            List<Map<String, Object>> runs,
            String date,
            String start,
            String end,
            boolean reliable) {
        Set<String> online = new HashSet<>(), executed = new HashSet<>(), unknown = new HashSet<>();
        for (Map<String, Object> d : definitions)
            if ("ONLINE".equals(d.get("releaseState"))) online.add(text(d, "id"));
        for (Map<String,Object> run : runs) {
            String code = text(run, "definition_code");
            if (!online.contains(code)) continue;
            boolean timeUnknown = (!empty(start) || !empty(end)) && empty(text(run, "start_time"));
            if (timeUnknown) {
                unknown.add(code);
                continue;
            }
            if (!inTime(run, start, end)) continue;
            if (!empty(date) && empty(text(run, "etl_date"))) unknown.add(code);
            else if (empty(date) || date.equals(text(run, "etl_date"))) executed.add(code);
        }
        return accounting(online, executed, unknown, reliable);
    }

    static Map<String,Object> missing(DolphinStore store, long id, String code,
            List<Map<String,Object>> definitions, String date, String start, String end, boolean reliable) {
        Set<String> online = new HashSet<>(), executed = new HashSet<>(), unknown = new HashSet<>();
        for (Map<String,Object> d : definitions)
            if ("ONLINE".equals(d.get("releaseState"))) online.add(text(d, "id"));
        // One result per definition. A known execution overrides any ambiguous attempts.
        boolean timed = !empty(start) || !empty(end);
        StringBuilder sql = new StringBuilder("SELECT workflow_code, MAX(");
        if (timed || !empty(date)) sql.append("CASE ");
        List<Object> args = new ArrayList<>();
        if (timed) sql.append("WHEN start_time='' THEN 1 ");
        if (!empty(date)) {
            sql.append("WHEN etl_date='' THEN 1 WHEN etl_date<>? THEN 0 ");
            args.add(date);
        }
        sql.append(timed || !empty(date) ? "ELSE 2 END" : "2");
        sql.append(") FROM ds_entity WHERE cluster_id=?"
                + " AND kind='workflow_instance' AND project_code=?");
        args.add(id);
        args.add(code);
        if (!empty(start)) {
            sql.append(" AND (start_time='' OR start_time>=?)");
            args.add(DolphinCollector.parse(start).format(DolphinCollector.TIME));
        }
        if (!empty(end)) {
            sql.append(" AND start_time<=?");
            args.add(DolphinCollector.parse(end).format(DolphinCollector.TIME));
        }
        store.jdbc().query(sql + " GROUP BY workflow_code",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    String workflow = rs.getString(1);
                    if (!online.contains(workflow)) return;
                    if (rs.getInt(2) == 2) executed.add(workflow);
                    if (rs.getInt(2) == 1) unknown.add(workflow);
                }, args.toArray());
        return accounting(online, executed, unknown, reliable);
    }

    private static Map<String,Object> accounting(Set<String> online, Set<String> executed,
            Set<String> unknown, boolean reliable) {
        unknown.removeAll(executed);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("executed_workflows", executed.size());
        result.put(
                "unclassified_workflows",
                reliable ? unknown.size() : online.size() - executed.size());
        result.put(
                "not_executed_workflows",
                reliable ? online.size() - executed.size() - unknown.size() : null);
        result.put("execution_coverage_reliable", reliable);
        return result;
    }

    public static void validate(String date, String start, String end) {
        if (!empty(date)) LocalDate.parse(date);
        if (!empty(start)) DolphinCollector.parse(start);
        if (!empty(end)) DolphinCollector.parse(end);
        if (!empty(start)
                && !empty(end)
                && DolphinCollector.parse(start).isAfter(DolphinCollector.parse(end)))
            throw new IllegalArgumentException("Start time must not follow end time");
    }

    static boolean inTime(Map<String, Object> row, String start, String end) {
        String at = text(row, "start_time");
        if (empty(start) && empty(end)) return true;
        if (empty(at)) return false;
        try {
            java.time.LocalDateTime time = DolphinCollector.parse(at);
            return (empty(start) || !time.isBefore(DolphinCollector.parse(start)))
                    && (empty(end) || !time.isAfter(DolphinCollector.parse(end)));
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }

    static String text(Map<String, Object> row, String key) {
        return Objects.toString(row.get(key), "");
    }

    static boolean empty(String value) {
        return value == null || value.isEmpty();
    }
}
