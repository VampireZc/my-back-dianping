package com.zc.mybackdianping.config;

import cn.hutool.core.lang.UUID;
import com.zc.mybackdianping.interceptor.TraceIdInterceptor;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.aopalliance.intercept.MethodInterceptor;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@RequiredArgsConstructor
public class RabbitConfig {
    private final RabbitTemplate rabbitTemplate;

    @PostConstruct // 初始化
    public void initRabbitTemplate(){
        rabbitTemplate.addBeforePublishPostProcessors(message -> {
            String traceId = MDC.get(TraceIdInterceptor.TRACE_ID);
            if (traceId != null && !traceId.isBlank()){
                message.getMessageProperties().setHeader(TraceIdInterceptor.TRACE_ID, traceId);
            }
            return message;
        });
    }


    /**
     * 消费端拦截器：消费前从消息 Header 取出 traceId 放进 MDC，消费完清理
     */
    @Bean
    public static MethodInterceptor mqTraceAdvice() {
        return invocation -> {
            String traceId = null;
            for (Object arg : invocation.getArguments()) {
                if (arg instanceof Message msg) {
                    Object header = msg.getMessageProperties().getHeader(TraceIdInterceptor.TRACE_ID);
                    if (header != null) {
                        traceId = header.toString();
                    }
                    break;
                }
            }
            // 兜底：如果上游没带（比如控制台手动发的消息），自动生成一个
            if (traceId == null || traceId.isBlank()) {
                traceId = "mq-" + UUID.randomUUID().toString(true).substring(0, 8);
            }
            MDC.put(TraceIdInterceptor.TRACE_ID, traceId);
            try {
                return invocation.proceed();
            } finally {
                // 必须清理，防止监听线程复用导致 traceId 串味
                MDC.remove(TraceIdInterceptor.TRACE_ID);
            }
        };
    }
}
