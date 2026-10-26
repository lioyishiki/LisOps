package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;

/** 映射基础记录表的实体，version 字段由 MyBatis 乐观锁插件参与并发检查。 */
@TableName("foundation_records")
public class FoundationRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String label;
    @Version
    private Integer version;

    /** 读取数据库生成的记录标识。 */
    public Long getId() { return id; }
    /** 设置持久化记录标识，供映射和指定记录更新使用。 */
    public void setId(Long id) { this.id = id; }
    /** 读取基础记录标签。 */
    public String getLabel() { return label; }
    /** 设置待持久化的基础记录标签。 */
    public void setLabel(String label) { this.label = label; }
    /** 读取用于并发更新比较的版本号。 */
    public Integer getVersion() { return version; }
    /** 设置调用方或数据库映射提供的乐观锁版本。 */
    public void setVersion(Integer version) { this.version = version; }
}
