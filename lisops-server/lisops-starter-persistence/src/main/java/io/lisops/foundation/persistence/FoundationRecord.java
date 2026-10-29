package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import io.lisops.contracts.EntityId;

/** 映射基础记录表的实体，version 字段由 MyBatis 乐观锁插件参与并发检查。 */
@TableName(value = "foundation_records", autoResultMap = true)
public class FoundationRecord {
    @TableId(type = IdType.INPUT)
    private EntityId id;
    private String label;
    @Version
    private Integer version;

    /**
     * 读取用例预先分配的雪花记录标识。
     *
     * @return 记录主键，新建实体尚未由用例赋值时可为 null
     */
    public EntityId getId() { return id; }
    /**
     * 设置持久化记录标识，供映射和指定记录更新使用。
     *
     * @param id 发号器赋值或更新定位用的记录标识，新建前可能为 null
     */
    public void setId(EntityId id) { this.id = id; }
    /**
     * 读取基础记录标签。
     *
     * @return 记录标签，尚未初始化或来自故意非法测试夹具时可为 null
     */
    public String getLabel() { return label; }
    /**
     * 设置待持久化的基础记录标签。
     *
     * @param label 需要持久化的基础记录标签
     */
    public void setLabel(String label) { this.label = label; }
    /**
     * 读取用于并发更新比较的版本号。
     *
     * @return 乐观锁版本，尚未初始化或未映射时可为 null
     */
    public Integer getVersion() { return version; }
    /**
     * 设置调用方或数据库映射提供的乐观锁版本。
     *
     * @param version 数据库映射或调用方提供的乐观锁版本，新实体未初始化时可为 null
     */
    public void setVersion(Integer version) { this.version = version; }
}
