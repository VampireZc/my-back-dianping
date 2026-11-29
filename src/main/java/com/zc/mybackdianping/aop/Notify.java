package com.zc.mybackdianping.aop;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// 打在需要生成通知的业务方法上，切面据此捕获事件（PRD §7）
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Notify {
    NotifyScene scene();
}
