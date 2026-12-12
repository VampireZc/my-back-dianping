package com.zc.mybackdianping.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
public class ThreadPoolConfig {

    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor notifyExecutor() {
        AtomicInteger idx = new AtomicInteger(1);
        return new MdcThreadPoolExecutor(
                4, // 基础线程处理对象
                8, // 最大线程处理对象
                60, // 线程空闲时间
                TimeUnit.SECONDS,// 秒
                new ArrayBlockingQueue<>(200), // 等待执行队列
                r -> new Thread(r, "notify-" + idx.getAndIncrement()), // 线程创建工厂（修改线程名称）
                new ThreadPoolExecutor.CallerRunsPolicy() // 线程拒绝 (满了退化为同步)
        );
    }

    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor broadcastExecutor(){
        AtomicInteger idx = new AtomicInteger(1);
        return new MdcThreadPoolExecutor(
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
        AtomicInteger idx = new AtomicInteger(1);
        return new MdcThreadPoolExecutor(
                2,
                4,
                60,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> new Thread(r, "insertHistory-" + idx.getAndIncrement()),
                new ThreadPoolExecutor.AbortPolicy() // 拒绝策略 （ 默认 ）
        );
    }

    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor cacheRebuildExecutor() {
        AtomicInteger idx = new AtomicInteger(1);
        return new MdcThreadPoolExecutor(
                4, 8, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(128),
                r -> new Thread(r, "cache-rebuild-" + idx.getAndIncrement()),
                new ThreadPoolExecutor.DiscardPolicy() // 缓存重建队列满时直接丢弃，由下次请求再触发，不拖垮主线程
        );
    }


}
