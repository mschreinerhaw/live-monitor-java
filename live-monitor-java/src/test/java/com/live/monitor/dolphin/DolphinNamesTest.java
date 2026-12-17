package com.live.monitor.dolphin;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.live.monitor.service.*;
import com.live.monitor.entity.MonitorService;
import java.util.*;
import java.util.concurrent.*;
class DolphinNamesTest {
 @Test void projectDescriptionIsDisplayedInsteadOfNumericName() {
  Map<String,Object> project=new HashMap<>();project.put("name","280366002863325184");project.put("description","IDS智能账单");
  assertEquals("IDS智能账单",DolphinNames.projectTitle(project));
  project.put("description","  ");assertEquals("280366002863325184",DolphinNames.projectTitle(project));
  project.put("description",null);assertEquals("280366002863325184",DolphinNames.projectTitle(project));
 }
 @Test void cacheBatchIsolationFailureAndConcurrency() throws Exception {
  DolphinSchedulerService api=mock(DolphinSchedulerService.class);LiveMonitorService services=mock(LiveMonitorService.class);DatabaseMonitorService db=mock(DatabaseMonitorService.class);
  MonitorService cluster=new MonitorService(),source=new MonitorService();source.serviceType="mysql";source.host="test";source.port=3306;
  when(api.require(anyLong())).thenReturn(cluster);when(api.config(cluster)).thenReturn(Collections.singletonMap("metadata_database_service_id",34));when(services.databaseConnectionForUse(null,34L)).thenReturn(source);
  DatabaseMonitorService.PreviewResult result=new DatabaseMonitorService.PreviewResult();Map<String,Object> row=new HashMap<>();row.put("code",123L);row.put("description","中文工作流");row.put("name","fallback");row.put("project_code",8L);result.rows=Collections.singletonList(row);
  when(db.metadataPreview(any(),any(),any(),any(),any(),any(),any(),any(),any(),anyInt(),anyDouble())).thenAnswer(i->{Thread.sleep(30);return result;});
  DolphinNames names=new DolphinNames(api,services,db);
  ExecutorService pool=Executors.newFixedThreadPool(8);List<Future<?>> tasks=new ArrayList<>();for(int i=0;i<8;i++)tasks.add(pool.submit(()->assertEquals("中文工作流",names.lookup(1,"workflow",Arrays.asList("123","123")).get("123").get("description"))));for(Future<?> f:tasks)f.get();pool.shutdownNow();
  assertEquals(1L,names.queries.sum());names.lookup(1,"workflow",Arrays.asList("123"));assertEquals(1L,names.queries.sum());
  names.lookup(2,"workflow",Arrays.asList("123"));assertEquals(2L,names.queries.sum());
  names.lookup(1,"workflow",Arrays.asList("999"));names.lookup(1,"workflow",Arrays.asList("999"));assertEquals(3L,names.queries.sum());
  names.cache.put(names.key(1,"workflow","123",34),new DolphinNames.Entry(row,-1));
  when(db.metadataPreview(any(),any(),any(),any(),any(),any(),any(),any(),any(),anyInt(),anyDouble())).thenThrow(new IllegalArgumentException("offline"));
  assertEquals("中文工作流",names.lookup(1,"workflow",Arrays.asList("123")).get("123").get("description"));names.lookup(1,"workflow",Arrays.asList("123"));assertEquals(4L,names.queries.sum());assertTrue(names.backoffs.sum()>=2);
  System.out.println("NAME_CACHE_ACCEPTANCE "+names.metrics());
 }
}
