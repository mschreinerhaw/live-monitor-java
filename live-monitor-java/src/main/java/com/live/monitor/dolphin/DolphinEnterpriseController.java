package com.live.monitor.dolphin;

import com.fasterxml.jackson.databind.JsonNode;
import com.live.monitor.entity.MonitorService;
import com.live.monitor.entity.TUser;
import com.live.monitor.mapper.AlertMapper;
import com.live.monitor.service.DolphinSchedulerService;
import com.live.monitor.service.MonitorCheckExecution;
import com.live.monitor.util.MonitorTime;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

import javax.servlet.http.HttpSession;

@RestController
@RequestMapping({"/api/dolphinscheduler/{id}/enterprise", "/api/dolphinscheduler/{id}/monitor"})
public class DolphinEnterpriseController {
    @org.springframework.beans.factory.annotation.Autowired
    DolphinNames names;
    final DolphinStore store;
    final DolphinSchedulerService api;
    final DolphinCollector collector;
    final AlertMapper groups;

    public DolphinEnterpriseController(
            DolphinStore store,
            DolphinSchedulerService api,
            DolphinCollector collector,
            AlertMapper groups) {
        this.store = store;
        this.api = api;
        this.collector = collector;
        this.groups = groups;
    }

    void admin(HttpSession session) {
        Object user = session.getAttribute(com.live.monitor.controller.AuthController.SESSION_USER);
        if (!(user instanceof TUser) || !"admin".equalsIgnoreCase(((TUser) user).userId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator required");
    }

    void project(long cluster, String code) {
        api.require(cluster);
        if (code == null || code.isEmpty()) return;
        if (!code.matches("[0-9]{1,18}"))
            throw new IllegalArgumentException("Invalid project code");
        Set<String> scope = new HashSet<>();
        for (String p :
                Objects.toString(api.config(api.require(cluster)).get("project_codes"), "")
                        .split(",")) if (!p.trim().isEmpty()) scope.add(p.trim());
        if (!scope.isEmpty() && !scope.contains(code))
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Project outside configured scope");
    }

    List<Map<String, Object>> scoped(long id, String kind, String project) {
        project(id, project);
        List<Map<String, Object>> rows = store.entities(id, kind, project);
        Set<String> scope = new HashSet<>();
        for (String p :
                Objects.toString(api.config(api.require(id)).get("project_codes"), "").split(","))
            if (!p.trim().isEmpty()) scope.add(p.trim());
        return scope.isEmpty()
                ? rows
                : rows.stream()
                        .filter(r -> scope.contains(r.get("project_code")))
                        .collect(Collectors.toList());
    }

    @PostMapping("/sync")
    public Object sync(@PathVariable long id, HttpSession session) {
        admin(session);
        collector.enqueue(api.require(id), true);
        return Collections.singletonMap("status", "queued");
    }

    @PostMapping("/test")
    public Object test(@PathVariable long id, HttpSession session) {
        admin(session);
        MonitorService s = api.require(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project_count", collector.projects(s).size());
        result.put("status", "connected");
        result.put("read_only", true);
        return result;
    }

    @GetMapping("/dashboard")
    public Object dashboard(@PathVariable long id) {
        return dashboardData(id, null, null, null, null);
    }

    private Map<String,Object> dashboardData(long id, String project, String date, String start, String end) {
        MonitorService s = api.require(id);
        List<Map<String, Object>> collections = collectionStates(id);
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> projects = projectRows(id, project, date, start, end);
        result.put("projects", projects);
        result.put("collection", collections);
        result.put("nodes", store.entities(id, "node", null));
        result.put("databases", store.entities(id, "database", null));
        result.put("project_count", hasSuccess(id, "inventory") ? projects.size() : null);
        result.put(
                "workflow_definitions",
                hasSuccess(id, "inventory")
                        ? scoped(id, "workflow_definition", null).size()
                        : null);
        result.put(
                "online_workflows",
                hasSuccess(id, "inventory")
                        ? scoped(id, "workflow_definition", null).stream()
                                .filter(r -> "ONLINE".equals(r.get("releaseState")))
                                .count()
                        : null);
        String scope = Objects.toString(api.config(s).get("project_codes"), "");
        result.put("task_definitions", hasSuccess(id, "inventory")
                ? new DolphinRunQuery(store, id, "task_definition", project, scope).count() : null);
        boolean runtime = hasSuccess(id, "runtime");
        for (String kind : Arrays.asList("workflow", "task")) {
            DolphinRunQuery query = new DolphinRunQuery(store, id, kind + "_instance", project, scope);
            query.filter(null, null, null, date, start, end);
            result.put(kind + "_statistics", runtime ? query.statistics() : null);
        }
        result.put(
                "active_incidents",
                store.jdbc().queryForObject("SELECT COUNT(*) FROM ds_incident WHERE cluster_id=? AND active=1", Long.class, id));
        result.put(
                "pending_deliveries",
                store.jdbc()
                        .queryForObject(
                                "SELECT COUNT(*) FROM alert_delivery_task WHERE service_id=? AND"
                                        + " delivery_status IN ('PENDING','FAILED','SENDING')",
                                Long.class,
                                id));
        result.put(
                "api_profile",
                api.config(s)
                        .getOrDefault(
                                "api_profile", "ld-2.0.8-compatible (verify per deployment)"));
        result.put(
                "enterprise_enabled", Boolean.TRUE.equals(api.config(s).get("enterprise_enabled")));
        result.put("server_time", MonitorTime.nowText());
        return result;
    }

    boolean hasSuccess(long id, String lane) {
        return store.collection(id, lane).get("last_success") != null;
    }

    @GetMapping("/summary")
    public Object summary(
            @PathVariable long id,
            @RequestParam(required = false) String project,
            @RequestParam(name = "etl_date", required = false) String date,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end) {
        project(id, project);
        DolphinRunSummary.validate(date, start, end);
        Map<String, Object> result = dashboardData(id, project, date, start, end);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) result.get("projects");
        result.put(
                "project_options",
                rows.stream()
                        .map(
                                p -> {
                                    Map<String, Object> option = new LinkedHashMap<>();
                                    option.put("id", p.get("id"));
                                    option.put("name", p.get("name"));
                                    option.put("description", p.get("description"));
                                    return option;
                                })
                        .collect(Collectors.toList()));
        if (!empty(project))
            rows =
                    rows.stream()
                            .filter(p -> project.equals(p.get("id")))
                            .collect(Collectors.toList());
        List<Map<String, Object>> collection = (List<Map<String, Object>>) result.get("collection");
        Map<String, Boolean> fresh = new HashMap<>();
        for (Map<String, Object> lane : collection)
            fresh.put(lane.get("lane").toString(), Boolean.TRUE.equals(lane.get("fresh")));
        boolean reliable = true, inventoryKnown = true, runtimeKnown = true;
        long online = 0, missing = 0, unknown = 0, taskDefinitions = 0;
        for (Map<String, Object> row : rows) {
            String code = row.get("id").toString();
            List<Map<String,Object>> defs = store.entities(id, "workflow_definition", code);
            boolean inventory = row.get("online_count") != null,
                    runtime = row.get("workflow_statistics") != null;
            boolean complete =
                    fresh.getOrDefault("inventory:" + code, false)
                            && fresh.getOrDefault("runtime:" + code, false);
            String coverage =
                    Objects.toString(
                            store.collection(id, "runtime_coverage:" + code).get("watermark"), "");
            String until =
                    Objects.toString(store.collection(id, "runtime:" + code).get("watermark"), "");
            String retainedSince =
                    MonitorTime.now()
                            .minusDays(
                                    DolphinCollector.setting(
                                            api.config(api.require(id)),
                                            "retention_days",
                                            90,
                                            1,
                                            3650))
                            .format(MonitorTime.TEXT_TIME);
            if (!coverage.isEmpty()
                    && DolphinCollector.parse(coverage)
                            .isBefore(DolphinCollector.parse(retainedSince)))
                coverage = retainedSince;
            complete &=
                    !coverage.isEmpty()
                            && (empty(end) || !empty(start))
                            && (empty(end)
                                    || !DolphinCollector.parse(end)
                                            .isBefore(DolphinCollector.parse(coverage)))
                            && (empty(start)
                                    || DolphinCollector.parse(start)
                                                    .compareTo(DolphinCollector.parse(coverage))
                                            >= 0)
                            && (empty(start)
                                    || !until.isEmpty()
                                            && DolphinCollector.parse(start)
                                                            .compareTo(
                                                                    DolphinCollector.parse(until))
                                                    <= 0);
            row.put("coverage_start", coverage);
            row.put("collected_until", until);
            Map<String, Object> accounting =
                    DolphinRunSummary.missing(store, id, code, defs, date, start, end, complete);
            row.putAll(accounting);
            inventoryKnown &= inventory;
            runtimeKnown &= runtime;
            reliable &= complete;
            if (inventory) {
                online += ((Number) row.get("online_count")).longValue();
                taskDefinitions += ((Number) row.get("task_definition_count")).longValue();
            }
            if (accounting.get("not_executed_workflows") instanceof Number)
                missing += ((Number) accounting.get("not_executed_workflows")).longValue();
            unknown += ((Number) accounting.get("unclassified_workflows")).longValue();
        }
        boolean known = hasSuccess(id, "inventory");
        result.put("projects", rows);
        result.put("project_count", known ? rows.size() : null);
        result.put("online_workflows", known && inventoryKnown ? online : null);
        result.put("task_definitions", known && inventoryKnown ? taskDefinitions : null);
        if (!runtimeKnown) {
            result.put("workflow_statistics", null);
            result.put("task_statistics", null);
        }
        result.put("not_executed_workflows", known && reliable ? missing : null);
        result.put("unclassified_workflows", known ? unknown : null);
        result.put("execution_coverage_reliable", known && reliable);
        result.put("etl_date", date);
        result.put("start", start);
        result.put("end", end);
        return result;
    }

    List<Map<String, Object>> collectionStates(long id) {
        Map<String, Object> config = api.config(api.require(id));
        List<Map<String, Object>> states = store.collections(id);
        for (Map<String, Object> state : states) {
            String lane = state.get("lane").toString().split(":")[0];
            int interval =
                    DolphinCollector.setting(
                            config,
                            lane + "_interval_seconds",
                            lane.equals("resources") ? 15 : lane.equals("runtime") ? 30 : 300,
                            1,
                            86400);
            String status = "INITIALIZING";
            if (DolphinAlerts.integer(state, "failures") > 0) status = "FAILED";
            else if (state.get("last_success") != null) {
                long age =
                        Duration.between(
                                        DolphinCollector.parse(
                                                state.get("last_success").toString()),
                                        MonitorTime.now())
                                .getSeconds();
                state.put("age_seconds", age);
                status = age > interval * 3L ? "STALE" : "FRESH";
                if (lane.equals("runtime") && state.get("watermark") != null) {
                    long lag =
                            Duration.between(
                                            DolphinCollector.parse(
                                                    state.get("watermark").toString()),
                                            api.sourceNow(api.require(id)))
                                    .getSeconds();
                    state.put("cursor_lag_seconds", lag);
                    if (lag > interval * 3L) status = "CATCHING_UP";
                }
            }
            state.put("collection_status", status);
            state.put("fresh", "FRESH".equals(status));
        }
        return states;
    }

    List<Map<String, Object>> projectRows(long id, String project, String date, String start, String end) {
        List<Map<String, Object>> rows = scoped(id, "project", null);
        for (Map<String, Object> row : rows) {
            String code = row.get("id").toString();
            if (!empty(project) && !project.equals(code)) continue;
            List<Map<String, Object>> defs = store.entities(id, "workflow_definition", code);
            Map<String, Object> checkpoint = store.collection(id, "inventory:" + code);
            boolean known = checkpoint.get("last_success") != null;
            row.put("workflow_count", known ? defs.size() : null);
            row.put(
                    "online_count",
                    known
                            ? defs.stream()
                                    .filter(r -> "ONLINE".equals(r.get("releaseState")))
                                    .count()
                            : null);
            row.put(
                    "offline_count",
                    known
                            ? defs.stream()
                                    .filter(r -> "OFFLINE".equals(r.get("releaseState")))
                                    .count()
                            : null);
            row.put("task_definition_count", known ? new DolphinRunQuery(store, id, "task_definition", code, "").count() : null);
            row.put(
                    "schedule_count",
                    known
                            ? defs.stream()
                                    .filter(r -> "ONLINE".equals(r.get("scheduleReleaseState")))
                                    .count()
                            : null);
            row.put(
                    "unknown_schedule_count",
                    known
                            ? defs.stream()
                                    .filter(r -> r.get("scheduleReleaseState") == null)
                                    .count()
                            : null);
            boolean runtimeKnown =
                    store.collection(id, "runtime:" + code).get("last_success") != null;
            for (String kind : Arrays.asList("workflow", "task")) {
                DolphinRunQuery query = new DolphinRunQuery(store, id, kind + "_instance", code, "");
                query.filter(null, null, null, date, start, end);
                row.put(kind + "_statistics", runtimeKnown ? query.statistics() : null);
            }
            row.put("etl_dates", store.jdbc().queryForList(
                    "SELECT DISTINCT etl_date FROM ds_entity WHERE cluster_id=? AND kind='task_instance'"
                    + " AND project_code=? AND etl_date<>'' ORDER BY etl_date", String.class, id, code));
            row.put("last_run", store.jdbc().queryForObject(
                    "SELECT COALESCE(MAX(start_time),'') FROM ds_entity WHERE cluster_id=?"
                    + " AND kind='workflow_instance' AND project_code=?", String.class, id, code));
            Map<String,Object> projectConfig=new LinkedHashMap<>(store.config(id,code));
            projectConfig.put("contact_ids",contacts==null?Collections.emptyList():contacts.ids("DS_PROJECT",id+":"+code));
            row.put("config",projectConfig);
            row.put("inventory_status", checkpoint);
            row.put("runtime_status", store.collection(id, "runtime:" + code));
        }
        return rows;
    }

    @GetMapping("/projects")
    public Object projects(@PathVariable long id) {
        api.require(id);
        return projectRows(id, null, null, null, null);
    }

    @GetMapping("/users")
    public Object users(@PathVariable long id) {
        api.require(id);
        return store.entities(id, "user", null);
    }

    @GetMapping("/projects/{project}/authorizations")
    public Object authorizations(@PathVariable long id, @PathVariable String project) {
        return scoped(id, "authorization", project);
    }

    @GetMapping("/names/metrics")
    public Object nameMetrics(@PathVariable long id,HttpSession session) {admin(session);api.require(id);return names.metrics();}
    @PostMapping("/names/refresh")
    public Object refreshNames(@PathVariable long id,HttpSession session) {admin(session);api.require(id);names.refresh(id);return Collections.singletonMap("status","refreshed");}
    @GetMapping("/definitions")
    public Object definitions(
            @PathVariable long id,
            @RequestParam(required = false) String project,
            @RequestParam(defaultValue = "workflow_definition") String kind,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(name="page_size",defaultValue = "20") int pageSize) {
        if (!Arrays.asList("workflow_definition", "task_definition").contains(kind))
            throw new IllegalArgumentException("Invalid definition kind");
        project(id, project);
        String scope = Objects.toString(api.config(api.require(id)).get("project_codes"), "");
        DolphinRunQuery definitions = new DolphinRunQuery(store, id, kind, project, scope);
        int size = Math.max(1, Math.min(200, pageSize));
        List<Map<String,Object>> items = definitions.definitionPage(size, (long) (Math.max(1, page) - 1) * size);
        Map<String,String> latest = new DolphinRunQuery(store, id, "workflow_instance", project, scope).latestRuns(items);
        for (Map<String,Object> row : items)
            row.put("last_collected_run", latest.get(Objects.toString(
                    row.get("definition_code"), Objects.toString(row.get("id"), ""))));
        DolphinNames.localDescriptions(store, id, items, "workflow_definition".equals(kind));
        if(names!=null)names.enrich(id,items,true);
        Map<String,Object> response=new LinkedHashMap<>();response.put("items",items);response.put("total",definitions.count());return response;
    }

    @GetMapping("/instances")
    public Object instances(
            @PathVariable long id,
            @RequestParam(defaultValue = "workflow_instance") String kind,
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String workflow,
            @RequestParam(required = false) String task,
            @RequestParam(required = false) String state,
            @RequestParam(name = "etl_date", required = false) String date,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize) {
        if (!Arrays.asList("workflow_instance", "task_instance").contains(kind))
            throw new IllegalArgumentException("Invalid instance kind");
        if (date != null && !date.isEmpty()) LocalDate.parse(date);
        if (start != null && !start.isEmpty()) DolphinCollector.parse(start);
        if (end != null && !end.isEmpty()) DolphinCollector.parse(end);
        if (!empty(start)
                && !empty(end)
                && DolphinCollector.parse(start).isAfter(DolphinCollector.parse(end)))
            throw new IllegalArgumentException("Start time must not follow end time");
        project(id, project);
        String scope = Objects.toString(api.config(api.require(id)).get("project_codes"), "");
        DolphinRunQuery query = new DolphinRunQuery(store, id, kind, project, scope);
        query.filter(workflow, task, state, date, start, end);
        Map<String,Object> stats = query.statistics();
        int total = (int) stats.get("total");
        int size = Math.max(1, Math.min(200, pageSize)),
                p = Math.max(1, Math.min(page, Math.max(1, (total + size - 1) / size)));
        List<Map<String,Object>> items = query.page(size, (p - 1) * size);
        Map<String, List<Map<String, Object>>> children = new HashMap<>();
        if ("workflow_instance".equals(kind))
            for (Map<String,Object> child : new DolphinRunQuery(store, id, "task_instance", project, scope).children(items))
                children.computeIfAbsent(
                                Objects.toString(child.get("workflow_instance_id"), ""),
                                k -> new ArrayList<>())
                        .add(child);
        for (Map<String, Object> row : items) {
            if (!Objects.toString(row.get("start_time"), "").isEmpty()) {
                try {
                    java.time.LocalDateTime until =
                            empty(Objects.toString(row.get("end_time"), ""))
                                    ? DolphinCollector.ACTIVE.contains(row.get("state"))
                                            ? api.sourceNow(api.require(id))
                                            : null
                                    : DolphinCollector.parse(row.get("end_time").toString());
                    if (until != null) {
                        long seconds =
                                Math.max(
                                        0,
                                        Duration.between(
                                                        DolphinCollector.parse(
                                                                row.get("start_time").toString()),
                                                        until)
                                                .getSeconds());
                        row.put("duration_seconds", seconds);
                        row.put("duration", seconds + " s");
                    }
                } catch (java.time.DateTimeException ignored) {
                    /* unavailable source time stays unknown */
                }
            }
            if ("workflow_instance".equals(kind)) {
                List<Map<String, Object>> nodes = new ArrayList<>();
                for (Map<String, Object> child :
                        children.getOrDefault(row.get("id").toString(), Collections.emptyList())) {
                    if (DolphinCollector.ACTIVE.contains(child.get("state"))) {
                        Map<String, Object> node = new LinkedHashMap<>();
                        for (String field : Arrays.asList("id", "name", "host", "state"))
                            node.put(field, child.get(field));
                        nodes.add(node);
                    }
                    if (DolphinAlerts.failed(child)
                            && empty(Objects.toString(row.get("failure_reason"), "")))
                        row.put("failure_reason", child.get("failure_reason"));
                }
                row.put("running_nodes", nodes);
            }
        }
        DolphinNames.localDescriptions(store, id, items, false);
        if(names!=null) names.enrich(id,items,false);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("items", items);
        response.put(
                "total",
                hasSuccess(
                                        id,
                                        project == null || project.isEmpty()
                                                ? "runtime"
                                                : "runtime:" + project)
                                || total > 0
                        ? total
                        : null);
        response.put("page", p);
        response.put("page_size", size);
        response.put("statistics", stats);
        response.put("collection", collectionStates(id));
        return response;
    }

    @GetMapping("/business-dates")
    public Object dates(@PathVariable long id, @RequestParam(required = false) String project) {
        project(id, project);
        String scope = Objects.toString(api.config(api.require(id)).get("project_codes"), "");
        return new DolphinRunQuery(store, id, "task_instance", project, scope).dates();
    }

    @GetMapping("/nodes/{node}/history")
    public Object nodeHistory(
            @PathVariable long id,
            @PathVariable String node,
            @RequestParam(defaultValue = "24") int hours) {
        api.require(id);
        if (hours < 1 || hours > 168)
            throw new IllegalArgumentException("History range must be 1–168 hours");
        return store.samples(id, node, hours);
    }

    @GetMapping("/logs/{task}")
    public Object log(
            @PathVariable long id,
            @PathVariable String task,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "100") int limit) {
        Map<String, Object> row = store.entity(id, "task_instance", task);
        if (row == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Task has not been collected");
        project(id, row.get("project_code").toString());
        if (offset < 0 || offset > 1000000 || limit < 1 || limit > 500)
            throw new IllegalArgumentException("Invalid log window");
        Map<String, String> params = new LinkedHashMap<>();
        params.put("taskInstanceId", task);
        params.put("skipLineNum", Integer.toString(offset));
        params.put("limit", Integer.toString(limit));
        JsonNode data = api.get(api.require(id), "/log/detail", params);
        String content =
                data.isTextual()
                        ? data.asText()
                        : data.path("message").asText(data.path("log").asText(""));
        return Collections.singletonMap("content", redactLog(content));
    }

    static String redactLog(String value) {
        String safe =
                value.replaceAll(
                        "(?i)(password|passwd|secret|token|api_key)([\\s=:]+)[^\\s,;&]+",
                        "$1$2[redacted]");
        return safe.substring(0, Math.min(200000, safe.length()));
    }

    @GetMapping("/rules")
    public Object rules(@PathVariable long id) {
        api.require(id);
        return store.rules(id);
    }

    @GetMapping("/incidents")
    public Object incidents(@PathVariable long id) {
        api.require(id);
        return store.incidents(id);
    }

    private com.live.monitor.service.AlertContactService contacts;
    @org.springframework.beans.factory.annotation.Autowired
    public void setContacts(com.live.monitor.service.AlertContactService contacts){this.contacts=contacts;}

    @org.springframework.transaction.annotation.Transactional
    @PutMapping("/projects/{project}/config")
    public Object config(
            @PathVariable long id,
            @PathVariable String project,
            @RequestBody Map<String, Object> body,
            HttpSession session) {
        admin(session);
        project(id, project);
        String primary = Objects.toString(body.get("primary_owner"), ""),
                backup = Objects.toString(body.get("backup_owner"), "");
        if (primary.length() > 255 || backup.length() > 255)
            throw new IllegalArgumentException("Owner name too long");
        List<Long> ids =
                store.groups(store.encode(body.getOrDefault("group_ids", Collections.emptyList())));
        for (Long group : ids)
            if (groups.findGroup(group) == null)
                throw new IllegalArgumentException("Alert group not found");
        if(contacts!=null&&body.containsKey("contact_ids")) {
            if(!(body.get("contact_ids") instanceof List))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"contact_ids must be a list");
            List<Long> contactIds=new ArrayList<>();
            try{for(Object value:(List<?>)body.get("contact_ids"))contactIds.add(Long.valueOf(value.toString()));}
            catch(Exception e){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid contact ID");}
            contacts.replace("DS_PROJECT",id+":"+project,contactIds);
        }
        store.saveConfig(
                id,
                project,
                primary,
                backup,
                ids,
                !Boolean.FALSE.equals(body.get("alert_enabled")));
        Map<String,Object> response=new LinkedHashMap<>(store.config(id,project));
        response.put("contact_ids",contacts==null?Collections.emptyList():contacts.ids("DS_PROJECT",id+":"+project));
        return response;
    }

    @PutMapping("/rules")
    public Object rule(
            @PathVariable long id, @RequestBody Map<String, Object> rule, HttpSession session) {
        admin(session);
        api.require(id);
        if (!Arrays.asList("platform", "project", "workflow", "task")
                        .contains(rule.get("scope_type"))
                || !Objects.toString(rule.get("scope_id"), "").matches("[0-9]{1,18}|\\*"))
            throw new IllegalArgumentException("Invalid rule scope");
        if (!Arrays.asList(
                        "WORKFLOW_FAILURE",
                        "TASK_FAILURE",
                        "TIMEOUT",
                        "ETL_DEADLINE",
                        "BACKLOG",
                        "CPU_HIGH",
                        "MEMORY_HIGH",
                        "JVM_HIGH",
                        "DISK_LOW")
                .contains(rule.get("rule_type")))
            throw new IllegalArgumentException("Invalid rule type");
        if (rule.get("threshold_value") != null) {
            double value = Double.parseDouble(rule.get("threshold_value").toString());
            if (!Double.isFinite(value) || value < 0 || value > 31536000)
                throw new IllegalArgumentException("Invalid rule threshold");
        }
        if ("ETL_DEADLINE".equals(rule.get("rule_type"))) {
            LocalDate.parse(Objects.toString(rule.get("business_date"), ""));
            DolphinCollector.parse(Objects.toString(rule.get("deadline"), ""));
        }
        store.saveRule(id, rule);
        return store.rules(id);
    }

    static boolean empty(String value) {
        return value == null || value.isEmpty();
    }

    static boolean matchesState(Map<String, Object> row, String state) {
        if (empty(state)) return true;
        if ("success".equals(state)) return DolphinAlerts.success(row);
        if ("waiting".equals(state))
            return DolphinCollector.ACTIVE.contains(row.get("state"))
                    && !"RUNNING_EXECUTION".equals(row.get("state"));
        return state.equals(row.get("state"));
    }

    public static Map<String, Object> statistics(List<Map<String, Object>> rows) {
        DolphinRunQuery.Counts counts = new DolphinRunQuery.Counts();
        for (Map<String,Object> row : rows)
            counts.add(Objects.toString(row.get("state"), ""), 1,
                    Objects.toString(row.get("etl_date"), "").isEmpty() ? 1 : 0);
        return counts.result();
    }

    @ExceptionHandler({IllegalArgumentException.class, java.time.DateTimeException.class})
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public Object invalid(Exception ex) {
        return Collections.singletonMap("detail", MonitorCheckExecution.safe(ex.getMessage()));
    }
}
