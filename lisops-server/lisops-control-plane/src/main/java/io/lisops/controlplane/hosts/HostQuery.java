package io.lisops.controlplane.hosts;

import java.util.UUID;

public final class HostQuery {
    private long page = 1;
    private int size = 20;
    private String sort = "name";
    private String order = "asc";
    private UUID groupId;
    private String name;
    private HostTypes.RegistrationStatus status;

    HostTypes.HostFilter filter() { return new HostTypes.HostFilter(page, size, sort, order, groupId, name, status); }

    public long getPage() { return page; }
    public void setPage(long page) { this.page = page; }
    public int getSize() { return size; }
    public void setSize(int size) { this.size = size; }
    public String getSort() { return sort; }
    public void setSort(String sort) { this.sort = sort; }
    public String getOrder() { return order; }
    public void setOrder(String order) { this.order = order; }
    public UUID getGroupId() { return groupId; }
    public void setGroupId(UUID groupId) { this.groupId = groupId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public HostTypes.RegistrationStatus getStatus() { return status; }
    public void setStatus(HostTypes.RegistrationStatus status) { this.status = status; }
}
