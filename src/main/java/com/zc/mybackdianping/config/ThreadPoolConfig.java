package com.zc.mybackdianping.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Configuration
public class ThreadPoolConfig {

    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor notifyExecutor() {
        return new ThreadPoolExecutor(
                4, // 基础线程处理对象
                8, // 最大线程处理对象
                60, // 线程空闲时间
                TimeUnit.SECONDS,// 秒
                new ArrayBlockingQueue<>(200), // 等待执行队列
                r -> new Thread(r, "notify-" + System.nanoTime()), // 线程创建工厂（修改线程名称）
                new ThreadPoolExecutor.CallerRunsPolicy() // 线程拒绝 (满了退化为同步)
        );
    }

    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor broadcastExecutor(){
        return new ThreadPoolExecutor(
                2,
                4,
                60,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> new Thread(r, "broadcast-" + System.nanoTime()),
                new ThreadPoolExecutor.AbortPolicy() // 拒绝策略 （ 默认 ）
        );
    }

    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor insertHistoryExecutor(){
        return new ThreadPoolExecutor(
                2,
                4,
                60,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> new Thread(r, "insertHistory-" + System.nanoTime()),
                new ThreadPoolExecutor.AbortPolicy() // 拒绝策略 （ 默认 ）
        );
    }


}
