package com.bemodel.compute;

import com.bemodel.auth.CurrentUser;
import com.bemodel.common.BizException;
import com.bemodel.common.PageResult;
import com.fasterxml.jackson.databind.*;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** M-08 identity registry. Observations and reviewed associations never change scheduling or execution facts. */
@Service
@Profile("compute")
final class ComputeRuntimeIdentityService {
    record Gpu(String uuid, int index) {}
    record Observed(String key, String name, String state, List<String> gpuUuids, boolean gpuIdentityComplete) {}
    record Report(String nodeKey, String runtime, String sourceKind, String source, String reportKey,
                  String observedAt, List<Gpu> gpus, List<Observed> instances) {}
    private final ComputeDatabase.Store store;
    private final ObjectMapper json;
    ComputeRuntimeIdentityService(ComputeDatabase.Store store, ObjectMapper json) { this.store=store; this.json=json; }

    Map<String,Object> record(JsonNode body) {
        Report command = parse(body);
        String fingerprint = digest(write(command));
        for (int attempt=0;;attempt++) {
            try { return store.transactions().execute(tx -> recordOnce(command,fingerprint)); }
            catch (DuplicateKeyException race) { if(attempt>=2) throw new BizException("实例登记存在并发冲突，请用原报告编号重试"); }
        }
    }

    private Map<String,Object> recordOnce(Report r,String fingerprint) {
        var j=store.jdbc();
        var existing=j.queryForList("SELECT id,fingerprint FROM compute_runtime_report WHERE node_key=? AND source_kind=? AND runtime_kind=? AND source=? AND report_key=?",
                r.nodeKey(),r.sourceKind(),r.runtime(),r.source(),r.reportKey());
        if(!existing.isEmpty()) {
            if(!fingerprint.equals(existing.getFirst().get("fingerprint"))) throw new BizException("同一报告编号的内容不一致");
            return reportResult(((Number)existing.getFirst().get("id")).longValue(),true);
        }
        long report=ComputeReleaseBridge.insert(j,"INSERT INTO compute_runtime_report(node_key,runtime_kind,source_kind,source,report_key,fingerprint,observed_at,gpu_inventory,actor) VALUES(?,?,?,?,?,?,?,?,?)",
                r.nodeKey(),r.runtime(),r.sourceKind(),r.source(),r.reportKey(),fingerprint,time(Instant.parse(r.observedAt())),write(r.gpus()),actor());
        for(var observed:r.instances()) {
            var ids=j.queryForList("SELECT id FROM compute_runtime_instance WHERE node_key=? AND source_kind=? AND runtime_kind=? AND instance_key=? FOR UPDATE",Long.class,r.nodeKey(),r.sourceKind(),r.runtime(),observed.key());
            long instance=ids.isEmpty()?ComputeReleaseBridge.insert(j,"INSERT INTO compute_runtime_instance(node_key,source_kind,runtime_kind,instance_key,first_report_id) VALUES(?,?,?,?,?)",
                    r.nodeKey(),r.sourceKind(),r.runtime(),observed.key(),report):ids.getFirst();
            ComputeReleaseBridge.insert(j,"INSERT INTO compute_runtime_observation(report_id,instance_id,instance_name,runtime_state,gpu_uuids,gpu_identity_complete) VALUES(?,?,?,?,?,?)",
                    report,instance,observed.name(),observed.state(),write(observed.gpuUuids()),observed.gpuIdentityComplete());
        }
        event("RUNTIME_REPORT_RECORDED","RUNTIME_REPORT",report,Map.of("reportId",report,"instances",r.instances().size()));
        return reportResult(report,false);
    }

    private Map<String,Object> reportResult(long id,boolean repeated) {
        return Map.of("reportId",id,"repeated",repeated,"instances",store.jdbc().queryForList("SELECT instance_id,id AS observation_id FROM compute_runtime_observation WHERE report_id=? ORDER BY instance_id",id),
                "authorizesExecution",false,"schedulingEvidence",false);
    }

    PageResult<Map<String,Object>> list(String nodeKey,int page,int size) {
        return list(nodeKey,null,page,size);
    }
    PageResult<Map<String,Object>> list(String nodeKey,String namePrefix,int page,int size) {
        int offset;
        try { offset=Math.multiplyExact(page-1,size); } catch(ArithmeticException e) { throw new BizException("页码超出范围"); }
        String filter=" WHERE 1=1";var parameters=new ArrayList<Object>();
        if(nodeKey!=null&&!nodeKey.isBlank()){filter+=" AND i.node_key=?";parameters.add(nodeKey);}
        if(namePrefix!=null&&!namePrefix.isEmpty()){if(namePrefix.length()>128)throw new BizException("名称前缀过长");filter+=" AND o.instance_name LIKE ? ESCAPE '='";parameters.add(namePrefix.replace("=","==").replace("%","=%").replace("_","=_")+"%");}
        String from=" FROM compute_runtime_instance i JOIN compute_runtime_observation o ON o.id=(SELECT o2.id FROM compute_runtime_observation o2 JOIN compute_runtime_report r2 ON r2.id=o2.report_id WHERE o2.instance_id=i.id ORDER BY r2.observed_at DESC,o2.id DESC LIMIT 1) JOIN compute_runtime_report r ON r.id=o.report_id LEFT JOIN compute_runtime_binding b ON b.active_instance_id=i.id";
        long total=store.jdbc().queryForObject("SELECT COUNT(*)"+from+filter,Long.class,parameters.toArray());
        parameters.add(size);parameters.add(offset);
        var rows=store.jdbc().queryForList("SELECT i.*,o.id AS observation_id,o.instance_name,o.runtime_state,o.gpu_identity_complete,r.source,r.observed_at,r.received_at,b.id AS binding_id,b.job_id,b.deployment_revision_id,b.project_id,b.owner_employee_id"+from+filter+" ORDER BY i.id DESC LIMIT ? OFFSET ?",parameters.toArray());
        rows.forEach(row->{row.put("ownership",row.get("binding_id")==null?"UNATTRIBUTED":"REVIEWED");row.put("authorizesExecution",false);});
        return PageResult.of(rows,total,page,size);
    }

    Map<String,Object> detail(long id) {
        var instance=instance(id,false); var result=new LinkedHashMap<>(instance);
        result.put("observations",store.jdbc().queryForList("SELECT o.id,o.report_id,o.instance_name,o.runtime_state,o.gpu_uuids,o.gpu_identity_complete,r.source,r.source_kind,r.observed_at,r.received_at FROM compute_runtime_observation o JOIN compute_runtime_report r ON r.id=o.report_id WHERE o.instance_id=? ORDER BY r.observed_at DESC,o.id DESC",id));
        result.put("bindings",store.jdbc().queryForList("SELECT id,instance_id,observation_id,node_id,job_id,deployment_revision_id,project_id,owner_employee_id,replaces_binding_id,bound_at,ended_at,actor,reason FROM compute_runtime_binding WHERE instance_id=? ORDER BY id",id));
        result.put("authorizesExecution",false); result.put("schedulingEvidence",false);
        result.put("gpuMeaning","容器可见/请求的 GPU，不等于实时使用或资源分配许可");
        return result;
    }

    Map<String,Object> bind(long id,JsonNode body) {
        fields(body,Set.of("observationId","jobId","deploymentRevisionId","replacesBindingId","reason"));
        long observation=id(body,"observationId"); Long job=optionalId(body,"jobId"),revision=optionalId(body,"deploymentRevisionId"),replaces=optionalId(body,"replacesBindingId");
        if((job==null)==(revision==null)) throw new BizException("必须且只能选择作业或固定部署修订");
        String reason=text(body,"reason",512);
        return store.transactions().execute(tx -> {
            var j=store.jdbc();
            var observed=observation(observation,id,false);
            long node=assetNode(observed);
            ComputeSchedulingLocks.node(j,node);
            var predecessor=replaces==null?null:binding(replaces,false);
            var instanceIds=new TreeSet<Long>(); instanceIds.add(id);
            if(predecessor!=null) instanceIds.add(n(predecessor,"instance_id"));
            for(long lockId:instanceIds) instance(lockId,true);
            observed=observation(observation,id,true);
            var active=j.queryForList("SELECT * FROM compute_runtime_binding WHERE active_instance_id=? FOR UPDATE",id);
            if(!active.isEmpty()) {
                var old=active.getFirst();
                if(n(old,"observation_id")==observation && Objects.equals(old.get("job_id"),job) && Objects.equals(old.get("deployment_revision_id"),revision)
                        && Objects.equals(old.get("replaces_binding_id"),replaces) && reason.equals(old.get("reason"))) return detail(id);
                throw new BizException("该实例已有归属，不能覆盖历史绑定");
            }
            if(n(latest(id,true),"id")!=observation) throw new BizException("观测已变化，请刷新后核对");
            if(!"RUNNING".equals(observed.get("runtime_state"))) throw new BizException("新绑定必须引用已采集的运行中实例");
            var owner=owner(job,revision,node);
            checkGpuMembership(observed,owner);
            if(predecessor!=null) {
                predecessor=binding(replaces,true);
                var priorInstance=instance(n(predecessor,"instance_id"),false); var current=instance(id,false);
                if(n(predecessor,"instance_id")==id || !priorInstance.get("node_key").equals(current.get("node_key"))
                        || !priorInstance.get("source_kind").equals(current.get("source_kind")) || !priorInstance.get("runtime_kind").equals(current.get("runtime_kind"))) throw new BizException("接续实例的节点、来源阶段或运行时不一致");
                if(!Objects.equals(predecessor.get("job_id"),job) || !Objects.equals(predecessor.get("deployment_revision_id"),revision)) throw new BizException("重建实例必须沿用原作业或固定部署修订");
                var exited=latest(n(predecessor,"instance_id"),true);
                if(!"EXITED".equals(exited.get("runtime_state"))) throw new BizException("旧容器尚未确认退出，不能将重建当成原实例已结束");
                closeRow(predecessor,n(exited,"id"));
            }
            long binding=ComputeReleaseBridge.insert(j,"INSERT INTO compute_runtime_binding(instance_id,observation_id,node_id,job_id,deployment_revision_id,project_id,owner_employee_id,replaces_binding_id,actor,reason) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    id,observation,node,job,revision,owner.get("project_id"),owner.get("owner_employee_id"),replaces,actor(),reason);
            event("RUNTIME_INSTANCE_BOUND","RUNTIME_INSTANCE",id,Map.of("bindingId",binding,"observationId",observation));
            return detail(id);
        });
    }

    Map<String,Object> close(long bindingId,JsonNode body) {
        fields(body,Set.of("observationId")); long expected=id(body,"observationId");
        return store.transactions().execute(tx->{
            var row=binding(bindingId,false); ComputeSchedulingLocks.node(store.jdbc(),n(row,"node_id")); instance(n(row,"instance_id"),true); row=binding(bindingId,true);
            if(row.get("ended_at")==null) {
                var last=latest(n(row,"instance_id"),true);
                if(n(last,"id")!=expected || !"EXITED".equals(last.get("runtime_state"))) throw new BizException("必须引用最新的退出观测才能结束关联");
                closeRow(row,n(last,"id"));
            }
            return detail(n(row,"instance_id"));
        });
    }

    private void closeRow(Map<String,Object> binding,long exitObservation) {
        if(binding.get("ended_at")!=null) return;
        store.jdbc().update("UPDATE compute_runtime_binding SET ended_at=UTC_TIMESTAMP(6) WHERE id=? AND ended_at IS NULL",binding.get("id"));
        event("RUNTIME_BINDING_CLOSED","RUNTIME_INSTANCE",n(binding,"instance_id"),Map.of("bindingId",binding.get("id"),"exitObservationId",exitObservation));
    }

    private long assetNode(Map<String,Object> observed) {
        JsonNode inventory=read(observed.get("gpu_inventory"));
        if(inventory.isEmpty()) throw new BizException("节点 GPU 身份缺失，归属待核实");
        Long node=null; var expected=new HashSet<String>();
        for(var gpu:inventory) {
            var rows=store.jdbc().queryForList("SELECT node_id,gpu_index FROM gpu_device WHERE gpu_uuid=?",gpu.path("uuid").asText());
            if(rows.isEmpty()) throw new BizException("真实 GPU 尚未登记到业务资产，保留未确认归属");
            long candidate=n(rows.getFirst(),"node_id");
            if(node!=null&&node!=candidate || ((Number)rows.getFirst().get("gpu_index")).intValue()!=gpu.path("index").asInt()) throw new BizException("GPU UUID、节点或卡号不一致");
            node=candidate; expected.add(gpu.path("uuid").asText());
        }
        var registered=new HashSet<>(store.jdbc().queryForList("SELECT gpu_uuid FROM gpu_device WHERE node_id=?",String.class,node));
        if(!registered.equals(expected)) throw new BizException("节点 GPU 清单不完整或与资产登记不符");
        return node;
    }

    private Map<String,Object> owner(Long job,Long revision,long node) {
        var rows=job!=null?store.jdbc().queryForList("SELECT r.project_id,r.employee_id AS owner_employee_id,a.group_id,a.id AS allocation_id FROM compute_job j JOIN compute_request r ON r.id=j.request_id JOIN gpu_allocation a ON a.job_id=j.id JOIN gpu_group g ON g.id=a.group_id WHERE j.id=? AND g.node_id=?",job,node)
                :store.jdbc().queryForList("SELECT d.project_id,d.owner_employee_id,d.group_id FROM deployment_revision v JOIN deployment d ON d.id=v.deployment_id JOIN gpu_group g ON g.id=d.group_id WHERE v.id=? AND g.node_id=?",revision,node);
        if(rows.isEmpty()) throw new BizException("作业或部署修订不存在于该物理节点，不能推断项目与负责人");
        return rows.getFirst();
    }

    private void checkGpuMembership(Map<String,Object> observed,Map<String,Object> owner) {
        if(!Boolean.TRUE.equals(observed.get("gpu_identity_complete")) && !Integer.valueOf(1).equals(observed.get("gpu_identity_complete"))) throw new BizException("容器 GPU 标识未完整解析，归属待核实");
        var allowed=owner.get("allocation_id")!=null?store.jdbc().queryForList("SELECT g.gpu_uuid FROM allocation_gpu a JOIN gpu_device g ON g.id=a.gpu_id WHERE a.allocation_id=?",String.class,owner.get("allocation_id"))
                :store.jdbc().queryForList("SELECT gpu_uuid FROM gpu_device WHERE group_id=?",String.class,owner.get("group_id"));
        for(var gpu:read(observed.get("gpu_uuids"))) if(!allowed.contains(gpu.asText())) throw new BizException("容器可见 GPU 与作业使用卡或部署原卡组不符");
    }

    private Map<String,Object> instance(long id,boolean locked) { return one("SELECT * FROM compute_runtime_instance WHERE id=?"+(locked?" FOR UPDATE":""),"运行实例不存在",id); }
    private Map<String,Object> binding(long id,boolean locked) { return one("SELECT * FROM compute_runtime_binding WHERE id=?"+(locked?" FOR UPDATE":""),"归属绑定不存在",id); }
    private Map<String,Object> observation(long observed,long instance,boolean locked) { return one("SELECT o.*,r.gpu_inventory,r.source_kind,r.source,r.observed_at FROM compute_runtime_observation o JOIN compute_runtime_report r ON r.id=o.report_id WHERE o.id=? AND o.instance_id=?"+(locked?" FOR UPDATE":""),"观测不属于该实例",observed,instance); }
    private Map<String,Object> latest(long id,boolean locked) { return one("SELECT o.* FROM compute_runtime_observation o JOIN compute_runtime_report r ON r.id=o.report_id WHERE o.instance_id=? ORDER BY r.observed_at DESC,o.id DESC LIMIT 1"+(locked?" FOR UPDATE":""),"实例缺少观测",id); }
    private Map<String,Object> one(String sql,String message,Object...args) { var rows=store.jdbc().queryForList(sql,args); if(rows.isEmpty()) throw new BizException(message); return rows.getFirst(); }

    private Report parse(JsonNode body) {
        fields(body,Set.of("nodeKey","runtime","sourceKind","source","reportKey","observedAt","gpus","instances"));
        String node=token(body,"nodeKey",128),runtime=token(body,"runtime",16),kind=token(body,"sourceKind",16),source=token(body,"source",128),key=token(body,"reportKey",128);
        if(!Set.of("DOCKER","K8S").contains(runtime)||!Set.of("REAL","SIMULATED").contains(kind)) throw new BizException("运行时或来源阶段非法");
        Instant observed;
        try { observed=Instant.parse(text(body,"observedAt",40)); } catch(Exception e) { throw new BizException("采集时间必须是 UTC ISO-8601"); }
        if(observed.isAfter(Instant.now().plusSeconds(30))) throw new BizException("不能登记未来观测");
        if(!body.path("gpus").isArray()||body.path("gpus").size()>64 || !body.path("instances").isArray()||body.path("instances").size()>1000) throw new BizException("GPU 或实例清单非法或过大");
        var gpus=new ArrayList<Gpu>(); var uuids=new HashSet<String>(); var indices=new HashSet<Integer>();
        for(var gpu:body.path("gpus")) {
            fields(gpu,Set.of("uuid","index")); String uuid=token(gpu,"uuid",80); var index=gpu.path("index");
            if(!index.isIntegralNumber()||!index.canConvertToInt()||index.asInt()<0||!uuids.add(uuid)||!indices.add(index.asInt())) throw new BizException("GPU UUID 或卡号重复/非法");
            gpus.add(new Gpu(uuid,index.asInt()));
        }
        var instances=new ArrayList<Observed>(); var keys=new HashSet<String>();
        for(var instance:body.path("instances")) {
            fields(instance,Set.of("key","name","state","gpuUuids","gpuIdentityComplete")); String instanceKey=token(instance,"key",128),name=text(instance,"name",128),state=token(instance,"state",16);
            if(!keys.add(instanceKey)||!Set.of("RUNNING","EXITED","CREATED","PAUSED","RESTARTING","UNKNOWN").contains(state)) throw new BizException("实例编号重复或状态非法");
            if("DOCKER".equals(runtime)&&!instanceKey.matches("[a-f0-9]{64}")) throw new BizException("Docker 实例必须使用完整的 64 位容器编号");
            if(!instance.path("gpuIdentityComplete").isBoolean()||!instance.path("gpuUuids").isArray()||instance.path("gpuUuids").size()>64) throw new BizException("容器 GPU 身份字段不完整");
            var cards=new TreeSet<String>(); for(var gpu:instance.path("gpuUuids")) if(!gpu.isTextual()||!gpu.asText().matches("[A-Za-z0-9_.:-]{1,80}")||!cards.add(gpu.asText())) throw new BizException("容器 GPU 标识重复或非法");
            if(instance.path("gpuIdentityComplete").asBoolean()&&!uuids.containsAll(cards)) throw new BizException("容器 GPU 不在当前节点清单内");
            instances.add(new Observed(instanceKey,name,state,List.copyOf(cards),instance.path("gpuIdentityComplete").asBoolean()));
        }
        gpus.sort(Comparator.comparing(Gpu::uuid)); instances.sort(Comparator.comparing(Observed::key));
        return new Report(node,runtime,kind,source,key,observed.toString(),List.copyOf(gpus),List.copyOf(instances));
    }
    private void event(String type,String subject,long id,Map<String,Object> detail) { var audit=new LinkedHashMap<>(detail);audit.put("actor",actor());store.jdbc().update("INSERT INTO resource_event(source,event_type,subject_kind,subject_id,occurred_at,impact_scope,payload) VALUES('COMPUTE_RUNTIME_IDENTITY',?,?,?,UTC_TIMESTAMP(6),'{}',?)",type,subject,id,write(audit)); }
    private void fields(JsonNode body,Set<String> allowed) { if(body==null||!body.isObject()) throw new BizException("输入必须是对象"); body.fieldNames().forEachRemaining(k->{if(!allowed.contains(k))throw new BizException("存在未允许的字段："+k);}); }
    private String text(JsonNode b,String key,int max) { var v=b.path(key); if(!v.isTextual()||v.asText().isBlank()||v.asText().length()>max) throw new BizException(key+" 必须是长度不超过 "+max+" 的非空文字"); return v.asText().trim(); }
    private String token(JsonNode b,String key,int max) { String value=text(b,key,max); if(!value.matches("[A-Za-z0-9_.:/-]+"))throw new BizException(key+" 格式非法"); return value; }
    private long id(JsonNode b,String key) { var v=b.path(key); if(!v.isIntegralNumber()||!v.canConvertToLong()||v.asLong()<1)throw new BizException(key+" 必须是有效正整数");return v.asLong(); }
    private Long optionalId(JsonNode b,String key) { return b.path(key).isMissingNode()||b.path(key).isNull()?null:id(b,key); }
    private static long n(Map<String,Object> row,String key) { return ((Number)row.get(key)).longValue(); }
    private String actor() { return Objects.requireNonNullElse(CurrentUser.username(),"system"); }
    private String write(Object value) { try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException("运行标识序列化失败");} }
    private JsonNode read(Object value) { try{return json.readTree(value.toString());}catch(Exception e){throw new IllegalStateException("运行标识记录损坏");} }
    private String digest(String value) { try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);} }
    private static LocalDateTime time(Instant value) { return LocalDateTime.ofInstant(value,ZoneOffset.UTC); }
}
