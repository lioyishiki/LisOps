package io.lisops.controlplane.schedule.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import java.util.List;

/** 浏览器用例合同统一动作、owner和主机资源授权，不暴露持久化或调度实现。 */
public interface SchedulePlanService {
    /** 查询当前资源范围内的计划。 @return 有界计划列表 */
    List<ScheduleDtos.Plan> list();
    /** 读取一个计划。 @param id 计划身份 @return 计划及其当前版本 */
    ScheduleDtos.Plan find(EntityId id);
    /** 新建默认禁用计划。 @param request 固定配置 @return 新计划 */
    ScheduleDtos.Plan create(ScheduleDtos.PlanWrite request);
    /** 修改停用且撤销旧审批。 @param id 计划 @param request 配置与CAS版本 @return 新版本 */
    ScheduleDtos.Plan update(EntityId id,ScheduleDtos.PlanWrite request);
    /** 按目标状态启停计划。 @param id 计划 @param request CAS及目标 @return 当前计划 */
    ScheduleDtos.Plan enabled(EntityId id,ScheduleDtos.Enable request);
    /** 逻辑删除保留历史任务。 @param id 计划 @param version CAS版本 */
    void delete(EntityId id,long version);
    /** 只读预览，不创建任务。 @param request Cron及时区 @return 下五次UTC */
    ScheduleDtos.Preview preview(ScheduleDtos.PreviewRequest request);
    /** 独立审批人授予有限精确许可。 @param id 计划 @param request 许可窗口 @return 新审批 */
    ScheduleDtos.Approval approve(EntityId id,ScheduleDtos.ApprovalRequest request);
    /** 查询批准、撤销和消耗事实。 @param id 计划 @return 审批历史 */
    List<ScheduleDtos.Approval> approvals(EntityId id);
    /** 区分无任务跳过与真实执行。 @param id 计划 @param page 页码 @param size 有界页大小 @return 触发页 */
    ScheduleDtos.RunPage runs(EntityId id,int page,int size);
}
