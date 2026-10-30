package io.lisops.controlplane.hosts.dto;

import io.lisops.contracts.EntityId;

/** 接收 Spring MVC 查询参数，并转换为不可变的主机过滤条件。 */
public final class HostQuery {
    private long page = 1;
    private int size = 20;
    private String sort = "name";
    private String order = "asc";
    private EntityId groupId;
    private String name;
    private HostTypes.RegistrationStatus status;

    /**
     * 将已绑定查询参数冻结为供仓储校验和筛选的不可变条件。
     *
     * @return 已冻结的主机分页、排序与组合过滤条件
     */
    public HostTypes.HostFilter filter() { return new HostTypes.HostFilter(page, size, sort, order, groupId, name, status); }

    /**
     * 读取从 1 开始的请求页码。
     *
     * @return 从 1 开始的绑定页码，尚未通过仓储范围校验
     */
    public long getPage() { return page; }
    /**
     * 接收 MVC 绑定的页码，后续由过滤条件校验其范围。
     *
     * @param page 从 1 开始的请求页码
     */
    public void setPage(long page) { this.page = page; }
    /**
     * 读取请求的每页记录数量。
     *
     * @return 当前绑定的每页数量，查询前还会校验上限
     */
    public int getSize() { return size; }
    /**
     * 接收 MVC 绑定的每页数量，查询前统一校验上限。
     *
     * @param size 每页记录数，业务查询上限为 100
     */
    public void setSize(int size) { this.size = size; }
    /**
     * 读取请求使用的排序字段名称。
     *
     * @return 当前绑定的排序字段，查询前必须映射到白名单
     */
    public String getSort() { return sort; }
    /**
     * 接收排序字段，仓储只会采用白名单中的列。
     *
     * @param sort 客户端排序字段，只会映射到已知白名单列
     */
    public void setSort(String sort) { this.sort = sort; }
    /**
     * 读取升序或降序方向。
     *
     * @return 当前绑定的排序方向，查询前限定为 asc 或 desc
     */
    public String getOrder() { return order; }
    /**
     * 接收排序方向，查询前限定为 asc 或 desc。
     *
     * @param order asc 或 desc 排序方向，查询前统一校验
     */
    public void setOrder(String order) { this.order = order; }
    /**
     * 读取可选的分组过滤标识。
     *
     * @return 可选分组过滤标识；未指定时为 null
     */
    public EntityId getGroupId() { return groupId; }
    /**
     * 接收分组过滤标识，空值表示不按分组筛选。
     *
     * @param groupId 可选分组标识；null 表示不属于任何分组
     */
    public void setGroupId(EntityId groupId) { this.groupId = groupId; }
    /**
     * 读取可选的主机名称关键词。
     *
     * @return 可选名称关键词；未指定时为 null
     */
    public String getName() { return name; }
    /**
     * 接收名称关键词，仓储按忽略大小写的文本包含关系筛选。
     *
     * @param name 可选主机名称关键词；null 或空白表示不按名称过滤
     */
    public void setName(String name) { this.name = name; }
    /**
     * 读取可选的主机注册状态条件。
     *
     * @return 可选注册状态条件；未指定时为 null
     */
    public HostTypes.RegistrationStatus getStatus() { return status; }
    /**
     * 接收注册状态条件，空值表示不限制注册状态。
     *
     * @param status 可选主机注册状态；null 表示不按注册状态过滤
     */
    public void setStatus(HostTypes.RegistrationStatus status) { this.status = status; }
}
