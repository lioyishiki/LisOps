package io.lisops.controlplane.hosts;

import java.util.UUID;

/** 接收 Spring MVC 查询参数，并转换为不可变的主机过滤条件。 */
public final class HostQuery {
    private long page = 1;
    private int size = 20;
    private String sort = "name";
    private String order = "asc";
    private UUID groupId;
    private String name;
    private HostTypes.RegistrationStatus status;

    /** 将已绑定查询参数冻结为供仓储校验和筛选的不可变条件。 */
    HostTypes.HostFilter filter() { return new HostTypes.HostFilter(page, size, sort, order, groupId, name, status); }

    /** 读取从 1 开始的请求页码。 */
    public long getPage() { return page; }
    /** 接收 MVC 绑定的页码，后续由过滤条件校验其范围。 */
    public void setPage(long page) { this.page = page; }
    /** 读取请求的每页记录数量。 */
    public int getSize() { return size; }
    /** 接收 MVC 绑定的每页数量，查询前统一校验上限。 */
    public void setSize(int size) { this.size = size; }
    /** 读取请求使用的排序字段名称。 */
    public String getSort() { return sort; }
    /** 接收排序字段，仓储只会采用白名单中的列。 */
    public void setSort(String sort) { this.sort = sort; }
    /** 读取升序或降序方向。 */
    public String getOrder() { return order; }
    /** 接收排序方向，查询前限定为 asc 或 desc。 */
    public void setOrder(String order) { this.order = order; }
    /** 读取可选的分组过滤标识。 */
    public UUID getGroupId() { return groupId; }
    /** 接收分组过滤标识，空值表示不按分组筛选。 */
    public void setGroupId(UUID groupId) { this.groupId = groupId; }
    /** 读取可选的主机名称关键词。 */
    public String getName() { return name; }
    /** 接收名称关键词，仓储按忽略大小写的文本包含关系筛选。 */
    public void setName(String name) { this.name = name; }
    /** 读取可选的主机注册状态条件。 */
    public HostTypes.RegistrationStatus getStatus() { return status; }
    /** 接收注册状态条件，空值表示不限制注册状态。 */
    public void setStatus(HostTypes.RegistrationStatus status) { this.status = status; }
}
