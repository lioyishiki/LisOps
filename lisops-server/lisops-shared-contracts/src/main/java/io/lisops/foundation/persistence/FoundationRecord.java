package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;

@TableName("foundation_records")
public class FoundationRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String label;
    @Version
    private Integer version;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
}
