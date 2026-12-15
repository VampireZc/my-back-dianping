package com.zc.mybackdianping.listener;

import cn.hutool.json.JSONUtil;
import com.zc.mybackdianping.dto.PostPublishedMsg;
import com.zc.mybackdianping.interceptor.TraceIdInterceptor;
import com.zc.mybackdianping.service.INotificationService;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

@Slf4j
@Component
public class ConsumerMq implements MessageListenerConcurrently {
    @Autowired
    private INotificationService notificationService;
    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> msgs, ConsumeConcurrentlyContext context) {

            for (MessageExt msg : msgs){
                String traceId = msg.getUserProperty(TraceIdInterceptor.TRACE_ID);
                if (traceId == null || traceId.isBlank()){
                    traceId = "rmq-" + msg.getMsgId();
                }

                MDC.put(TraceIdInterceptor.TRACE_ID, traceId);
                try {
                    PostPublishedMsg event = JSONUtil.toBean(
                            new String(msg.getBody(), StandardCharsets.UTF_8),
                            PostPublishedMsg.class
                    );
                    log.info("收到发动态广播消息, blogId={}, authorId={}, reconsumeTimes={}",
                            event.getBlogId(), event.getAuthorId(), msg.getReconsumeTimes());

                    notificationService.fanoutAsync(event.getBlogId(), event.getAuthorId(), event.getContent());

                }catch (Exception e){
                    log.error("消费消息失败", e);
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER; // 告诉 RocketMQ 我们消费失败，请重新消费
                }finally {
                    MDC.remove(TraceIdInterceptor.TRACE_ID);
                }
            }

        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }
}
