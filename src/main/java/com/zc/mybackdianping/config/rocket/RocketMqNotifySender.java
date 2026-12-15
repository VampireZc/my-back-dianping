package com.zc.mybackdianping.config.rocket;

import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.springframework.beans.factory.annotation.Autowired;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.zc.mybackdianping.dto.PostPublishedMsg;
import com.zc.mybackdianping.interceptor.TraceIdInterceptor;
import com.zc.mybackdianping.service.INotificationService;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadPoolExecutor;

@Slf4j
@Component
public class RocketMqNotifySender {

    @Value("${rocketmq.topic}")
    String topic;

    @Autowired
    private DefaultMQProducer producer;

    @Autowired
    @Qualifier("broadcastExecutor")
    private ThreadPoolExecutor broadcastExecutor;

    @Autowired
    private INotificationService notificationService;

    public void sendPostPublished(PostPublishedMsg payload){
        String traceId = MDC.get(TraceIdInterceptor.TRACE_ID);
        try {
            Message message = new Message(
                    topic,
                    "POST_PUBLISHED",
                    StrUtil.toString(payload.getBlogId()),
                    JSONUtil.toJsonStr(payload).getBytes(StandardCharsets.UTF_8));
            if (traceId != null) {
                message.putUserProperty(TraceIdInterceptor.TRACE_ID, traceId);
            }
            log.info("发送消息成功，topic:{}, tag:{}, key:{}, body:{}", topic, "POST_PUBLISHED", payload.getBlogId(), payload);
            SendResult result = producer.send(message);
            if (!(result.getSendStatus() == SendStatus.SEND_OK)){
                throw new RuntimeException("发送消息失败");
            }
        } catch (Exception e) {
            log.error("发送消息失败", e);
            broadcastExecutor.execute(() -> notificationService.fanoutAsync(
                    payload.getBlogId(), payload.getAuthorId(), payload.getContent()
            ));
        }
    }

}
