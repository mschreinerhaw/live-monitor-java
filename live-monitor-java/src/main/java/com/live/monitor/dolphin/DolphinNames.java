package com.live.monitor.dolphin;

import com.github.benmanes.caffeine.cache.*;
import com.live.monitor.service.*;
import com.live.monitor.entity.MonitorService;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.LongAdder;

/** Optional, demand-only metadata. Never invoked by inventory or runtime collectors. */
@Service
public class DolphinNames {
    final DolphinSchedulerService api;
    final LiveMonitorService services;
    final DatabaseMonitorService database;
    static class Entry {
        final Map<String,Object> value; final long until;
        Entry(Map<String,Object> value, long ttl) { this.value=value; until=System.nanoTime()+TimeUnit.SECONDS.toNanos(ttl); }
    }
    static class Cluster {
        final ReentrantLock lock=new ReentrantLock();
        volatile long retryAfter;
    }
    final Cache<String,Entry> cache=Caffeine.newBuilder().maximumSize(20000).expireAfterAccess(24,TimeUnit.HOURS).recordStats().build();
    final Cache<Long,Cluster> clusters=Caffeine.newBuilder().maximumSize(256).expireAfterAccess(1,TimeUnit.HOURS).build();
    final LongAdder hits=new LongAdder(), misses=new LongAdder(), queries=new LongAdder(), nanos=new LongAdder(), backoffs=new LongAdder();
    public DolphinNames(DolphinSchedulerService api, LiveMonitorService services, DatabaseMonitorService database) {this.api=api;this.services=services;this.database=database;}
    String key(long id,String kind,String code,Object source) {return id+":"+source+":"+kind+":"+code;}
    public Map<String,Map<String,Object>> lookup(long id,String kind,Collection<String> codes) {
        Map<String,Map<String,Object>> result=new HashMap<>();
        try {
            Object source=api.config(api.require(id)).get("metadata_database_service_id");
            if(source==null)return result;
            Set<String> pending=new LinkedHashSet<>();
            for(String code:codes) {
                if(code==null || !code.matches("[0-9]{1,19}"))continue;
                Entry e=cache.getIfPresent(key(id,kind,code,source));
                if(e!=null && e.value!=null) result.put(code,e.value);
                if(e!=null && e.until>System.nanoTime())hits.increment(); else {misses.increment();pending.add(code);}
                if(pending.size()>=200)break;
            }
            if(pending.isEmpty())return result;
            Cluster state=clusters.get(id,k->new Cluster());
            // One bounded connection per cluster; concurrent requests share the completed batch.
            if(!state.lock.tryLock(2200,TimeUnit.MILLISECONDS))return result;
            try {
                pending.removeIf(code->{Entry e=cache.getIfPresent(key(id,kind,code,source));if(e!=null && e.value!=null)result.put(code,e.value);return e!=null && e.until>System.nanoTime();});
                if(pending.isEmpty())return result;
                if(state.retryAfter>System.nanoTime()){backoffs.increment();return result;}
                long started=System.nanoTime();
                try {
                    MonitorService db=services.databaseConnectionForUse(null,Long.valueOf(source.toString()));
                    String sql="project".equals(kind)?"SELECT code,name,description FROM t_ds_project":"SELECT code,name,description,project_code FROM t_ds_process_definition";
                    queries.increment();
                    List<Map<String,Object>> rows=database.metadataPreview(db.serviceType,db.host,db.port,db.databaseName,db.databaseUsername,db.databasePassword,sql+" WHERE code IN ("+String.join(",",pending)+")",db.jdbcDriverClass,db.jdbcUrl,200,2).rows;
                    Map<String,Map<String,Object>> found=new HashMap<>();
                    for(Map<String,Object> row:rows) {Map<String,Object> lower=new HashMap<>();row.forEach((k,v)->lower.put(k.toLowerCase(Locale.ROOT),v));found.put(Objects.toString(lower.get("code")),lower);}
                    for(String code:pending) {Map<String,Object> value=found.get(code);cache.put(key(id,kind,code,source),new Entry(value,value==null?15:600));if(value!=null)result.put(code,value);}
                } catch(Exception ex) {state.retryAfter=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);backoffs.increment();}
                finally {nanos.add(System.nanoTime()-started);}
            } finally {state.lock.unlock();}
        } catch(InterruptedException ex) {Thread.currentThread().interrupt();} catch(Exception ignored) { /* auxiliary data must never fail core responses */ }
        return result;
    }
    // Resolve only the current page, including instances collected before descriptions were stored.
    static void localDescriptions(DolphinStore store, long id, List<Map<String,Object>> rows, boolean workflows) {
        Set<String> codes = new LinkedHashSet<>();
        if (!workflows) {
            for (Map<String,Object> row : rows) {
                String code = Objects.toString(row.get("definition_code"), "");
                if (!code.isEmpty()) codes.add(code);
            }
        }
        Map<String,Map<String,Object>> definitions = new HashMap<>();
        if (!codes.isEmpty()) {
            List<Object> args = new ArrayList<>();
            args.add(id);
            args.addAll(codes);
            store.jdbc().query("SELECT object_id,payload FROM ds_entity WHERE cluster_id=?"
                    + " AND kind='workflow_definition' AND object_id IN ("
                    + String.join(",", Collections.nCopies(codes.size(), "?")) + ")",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                            definitions.put(rs.getString(1), store.decode(rs.getString(2))), args.toArray());
        }
        for (Map<String,Object> row : rows) {
            Map<String,Object> definition = workflows ? row : definitions.get(Objects.toString(row.get("definition_code"), ""));
            if (definition == null || !Objects.equals(row.get("project_code"), definition.get("project_code"))) continue;
            String description = Objects.toString(definition.get("description"), "").trim();
            if (!description.isEmpty()) {
                row.put("workflow_description", description);
                row.put("workflow_name", description);
            }
        }
    }

    public void enrich(long id,List<Map<String,Object>> rows,boolean definitions) {
        try {
            Set<String> codes=new LinkedHashSet<>(), projects=new LinkedHashSet<>();
            for(Map<String,Object> row:rows){if (!row.containsKey("workflow_description")) codes.add(Objects.toString(row.get("definition_code"),definitions?Objects.toString(row.get("id"),""):""));projects.add(Objects.toString(row.get("project_code"),""));}
            Map<String,Map<String,Object>> workflows=lookup(id,"workflow",codes);
            for(Map<String,Object> w:workflows.values())projects.add(Objects.toString(w.get("project_code"),""));
            Map<String,Map<String,Object>> names=lookup(id,"project",projects);
            for(Map<String,Object> row:rows) {
                Map<String,Object> w=workflows.get(Objects.toString(row.get("definition_code"),definitions?Objects.toString(row.get("id"),""):""));
                if (w != null && !row.containsKey("workflow_description")
                        && Objects.toString(w.get("project_code"), "").equals(Objects.toString(row.get("project_code"), ""))) {
                    String description = Objects.toString(w.get("description"), "").trim();
                    if (!description.isEmpty()) row.put("workflow_description", description);
                    row.put("workflow_name", description.isEmpty() ? w.get("name") : description);
                }
                Map<String,Object> project=names.get(Objects.toString(row.get("project_code"),""));
                if(project!=null){String title=projectTitle(project);row.put("project_name",title);row.put("userName",title);row.put("owner",title);}
            }
        } catch(Exception ignored) {}
    }
    static String projectTitle(Map<String,Object> project) {
        String description=Objects.toString(project.get("description"),"").trim();
        return description.isEmpty()?Objects.toString(project.get("name"),""):description;
    }
    public void refresh(long id) {cache.asMap().keySet().removeIf(k->k.startsWith(id+":"));Cluster c=clusters.getIfPresent(id);if(c!=null)c.retryAfter=0;}
    public Map<String,Object> metrics() {Map<String,Object> m=new LinkedHashMap<>();long h=hits.sum(),n=misses.sum();m.put("hits",h);m.put("misses",n);m.put("hit_rate",h+n==0?0:(double)h/(h+n));m.put("database_queries",queries.sum());m.put("query_millis",nanos.sum()/1000000.0);m.put("backoffs",backoffs.sum());return m;}
}
