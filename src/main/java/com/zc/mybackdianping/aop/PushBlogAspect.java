package com.zc.mybackdianping.aop;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.zc.mybackdianping.config.rocket.RocketMqConfig;
import com.zc.mybackdianping.config.rocket.RocketMqNotifySender;
import com.zc.mybackdianping.dto.PostPublishedMsg;
import com.zc.mybackdianping.dto.Result;
import com.zc.mybackdianping.entity.Blog;
import com.zc.mybackdianping.utils.UserContent;
import lombok.RequiredArgsConstructor;
import org.apache.rocketmq.common.message.Message;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

@Aspect
@Component
@RequiredArgsConstructor
public class PushBlogAspect {

    private final RocketMqNotifySender rocketMqNotifySender;

    @Around("@annotation(pushBlog)")
    public Object pushBlog(ProceedingJoinPoint pjp, PushBlog pushBlog) throws Throwable {
        if (pushBlog.scene() == NotifyScene.BLOG_PUBLISHED){ // 发布博客
            Long userId = UserContent.getUser().getId();
            Object[] args = pjp.getArgs(); // 获取参数
            Blog blog = (Blog) args[0];
            Object result = pjp.proceed();
            // 判断结果是否成功
            if (!(result instanceof Result r) || !Boolean.TRUE.equals(r.getSuccess())) {
                return result;
            }
            PostPublishedMsg msg = PostPublishedMsg.builder()
                    .content(blog.getContent())
                    .blogId(blog.getId())
                    .authorId(userId).build();

            // 发送消息
            rocketMqNotifySender.sendPostPublished(msg);
            return result;
        }
        return pjp.proceed();
    }
}
