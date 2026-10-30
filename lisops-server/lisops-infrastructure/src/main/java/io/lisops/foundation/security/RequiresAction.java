package io.lisops.foundation.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 声明控制器或方法所需的动作权限，由授权拦截器读取。 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequiresAction {
    /**
     * 返回权限动作编码，必须与平台已定义动作一致。
     *
     * @return 授权拦截器应检查且由平台预定义的动作权限编码
     */
    String value();
}
