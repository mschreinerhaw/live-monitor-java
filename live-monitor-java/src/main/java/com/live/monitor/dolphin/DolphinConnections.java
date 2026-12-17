package com.live.monitor.dolphin;

import com.live.monitor.controller.AuthController;
import com.live.monitor.entity.MonitorService;
import com.live.monitor.entity.TUser;
import com.live.monitor.service.DolphinSchedulerService;
import com.live.monitor.service.LiveMonitorService;
import java.util.ArrayList;
import java.util.List;
import javax.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DolphinConnections {
    private final DolphinSchedulerService ds;
    private final LiveMonitorService monitor;
    private final DolphinStore store;

    public DolphinConnections(DolphinSchedulerService ds, LiveMonitorService monitor, DolphinStore store) {
        this.ds = ds;
        this.monitor = monitor;
        this.store = store;
    }

    public List<MonitorService> connections() {
        List<MonitorService> rows = new ArrayList<>();
        Long preferred = store.jdbc().queryForObject(
                "SELECT MAX(cluster_id) FROM ds_default_cluster WHERE slot_id=1", Long.class);
        for (MonitorService service : monitor.listServices(true)) {
            if (!"dolphinscheduler".equals(service.serviceType)) continue;
            service.defaultCluster = service.id.equals(preferred);
            rows.add(service);
        }
        return rows;
    }

    private void requireAdmin(HttpSession session) {
        Object user = session.getAttribute(AuthController.SESSION_USER);
        if (!(user instanceof TUser) || !"admin".equalsIgnoreCase(((TUser) user).userId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可管理默认集群或删除集群");
    }

    private void saveDefault(long id) {
        if (store.jdbc().update("UPDATE ds_default_cluster SET cluster_id=? WHERE slot_id=1", id) == 0)
            store.jdbc().update("INSERT INTO ds_default_cluster(slot_id,cluster_id) VALUES(1,?)", id);
    }

    @Transactional
    public List<MonitorService> setDefault(Long id, HttpSession session) {
        requireAdmin(session);
        ds.require(id);
        saveDefault(id);
        return connections();
    }

    @Transactional
    public List<MonitorService> delete(Long id, HttpSession session) {
        requireAdmin(session);
        ds.require(id);
        if (!monitor.delete(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "集群不存在");
        boolean wasDefault = store.jdbc().update(
                "DELETE FROM ds_default_cluster WHERE slot_id=1 AND cluster_id=?", id) > 0;
        List<MonitorService> remaining = connections();
        if (wasDefault && !remaining.isEmpty()) {
            MonitorService next = remaining.get(0);
            saveDefault(next.id);
            next.defaultCluster = true;
        }
        return remaining;
    }

}
