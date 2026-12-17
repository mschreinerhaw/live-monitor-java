package com.live.monitor.dolphin;

import java.util.*;

/** Parameterized filters shared by counts, page reads and workflow child lookups. */
final class DolphinRunQuery {
    private final DolphinStore store;
    private String from = " FROM ds_entity WHERE cluster_id=? AND kind=?";
    private final List<Object> args = new ArrayList<>();

    DolphinRunQuery(DolphinStore store, long id, String kind, String project, String scope) {
        this.store = store;
        args.add(id);
        args.add(kind);
        if (!empty(project)) equal("project_code", project);
        else {
            Set<String> codes = new HashSet<>();
            for (String code : scope.split(",")) if (!code.trim().isEmpty()) codes.add(code.trim());
            if (!codes.isEmpty()) in("project_code", codes);
        }
    }

    private static boolean empty(String value) { return value == null || value.isEmpty(); }

    private void equal(String column, String value) {
        if (!empty(value)) {
            from += " AND " + column + "=?";
            args.add(value);
        }
    }

    private void in(String column, Collection<String> values) {
        from += " AND " + column + " IN (" + String.join(",", Collections.nCopies(values.size(), "?")) + ")";
        args.addAll(values);
    }

    void filter(String workflow, String task, String state, String date, String start, String end) {
        equal("workflow_code", workflow);
        equal("task_code", task);
        equal("etl_date", date);
        if ("success".equals(state)) in("state", Arrays.asList("SUCCESS", "FORCED_SUCCESS"));
        else if ("waiting".equals(state)) {
            Set<String> waiting = new HashSet<>(DolphinCollector.ACTIVE);
            waiting.remove("RUNNING_EXECUTION");
            in("state", waiting);
        } else equal("state", state);
        if (!empty(start)) {
            from += " AND start_time>=?";
            args.add(DolphinCollector.parse(start).format(DolphinCollector.TIME));
        }
        if (!empty(end)) {
            from += " AND start_time<>'' AND start_time<=?";
            args.add(DolphinCollector.parse(end).format(DolphinCollector.TIME));
        }
    }

    int count() {
        return store.jdbc().queryForObject("SELECT COUNT(*)" + from, Integer.class, args.toArray());
    }

    static final class Counts {
        int total, success, failed, running, waiting, other, unknown;

        void add(String state, int count, int missingDate) {
            total += count;
            unknown += missingDate;
            if ("SUCCESS".equals(state) || "FORCED_SUCCESS".equals(state)) success += count;
            else if ("FAILURE".equals(state)) failed += count;
            else if ("RUNNING_EXECUTION".equals(state)) running += count;
            else if (DolphinCollector.ACTIVE.contains(state)) waiting += count;
            else other += count;
        }

        Map<String,Object> result() {
            Map<String,Object> r = new LinkedHashMap<>();
            r.put("total", total);
            r.put("success", success);
            r.put("failed", failed);
            r.put("running", running);
            r.put("waiting", waiting);
            r.put("other", other);
            r.put("active", running + waiting);
            r.put("unfinished", total - success);
            r.put("unknown_business_date", unknown);
            return r;
        }
    }

    Map<String,Object> statistics() {
        Counts counts = new Counts();
        store.jdbc().query("SELECT state,COUNT(*),SUM(CASE WHEN etl_date='' THEN 1 ELSE 0 END)"
                + from + " GROUP BY state", (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                counts.add(rs.getString(1), rs.getInt(2), rs.getInt(3)), args.toArray());
        return counts.result();
    }

    List<Map<String,Object>> dates() {
        // Adjacent attempts share a logical task. Only the first contributes to completion.
        class DateCounts {
            final Counts all = new Counts(), latest = new Counts();
            String previous;
        }
        Map<String,DateCounts> groups = new TreeMap<>();
        store.jdbc().query("SELECT etl_date,project_code,workflow_code,task_code,state" + from
                + " ORDER BY etl_date,project_code,workflow_code,task_code,start_time DESC,object_id DESC",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    String date = rs.getString(1);
                    int unknown = date.isEmpty() ? 1 : 0;
                    DateCounts counts = groups.computeIfAbsent(date.isEmpty() ? "UNKNOWN" : date, k -> new DateCounts());
                    String key = rs.getString(2) + ":" + rs.getString(3) + ":" + rs.getString(4);
                    counts.all.add(rs.getString(5), 1, unknown);
                    if (!key.equals(counts.previous)) counts.latest.add(rs.getString(5), 1, unknown);
                    counts.previous = key;
                }, args.toArray());
        List<Map<String,Object>> result = new ArrayList<>();
        groups.forEach((date, counts) -> {
            Map<String,Object> row = counts.all.result();
            row.put("etl_date", date);
            row.put("latest_attempt_statistics", counts.latest.result());
            row.put("retry_attempts", counts.all.total - counts.latest.total);
            row.put("completion_rate", "UNKNOWN".equals(date) ? null
                    : 100.0 * counts.latest.success / counts.latest.total);
            result.add(row);
        });
        return result;
    }

    List<Map<String,Object>> page(int size, int offset) {
        return payloads(" ORDER BY start_time DESC,object_id DESC LIMIT " + size + " OFFSET " + offset);
    }

    List<Map<String,Object>> definitionPage(int size, long offset) {
        return payloads(" ORDER BY object_id LIMIT " + size + " OFFSET " + offset);
    }

    Map<String,String> latestRuns(List<Map<String,Object>> items) {
        Map<String,String> latest = new HashMap<>();
        if (items.isEmpty()) return latest;
        Set<String> codes = new HashSet<>();
        for (Map<String,Object> row : items)
            codes.add(Objects.toString(row.get("definition_code"), Objects.toString(row.get("id"), "")));
        in("workflow_code", codes);
        store.jdbc().query("SELECT workflow_code,MAX(start_time)" + from
                + " AND start_time<>'' GROUP BY workflow_code",
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                    latest.put(rs.getString(1), rs.getString(2)), args.toArray());
        return latest;
    }

    List<Map<String,Object>> children(List<Map<String,Object>> items) {
        if (items.isEmpty()) return Collections.emptyList();
        List<String> ids = new ArrayList<>();
        for (Map<String,Object> item : items) ids.add(item.get("id").toString());
        in("workflow_instance_id", ids);
        Set<String> states = new HashSet<>(DolphinCollector.ACTIVE);
        states.add("FAILURE");
        in("state", states);
        return payloads("");
    }

    private List<Map<String,Object>> payloads(String suffix) {
        return store.jdbc().query("SELECT payload,observed_at" + from + suffix, (rs,n) -> {
            Map<String,Object> row = store.decode(rs.getString(1));
            row.put("observed_at", rs.getString(2));
            return row;
        }, args.toArray());
    }
}
