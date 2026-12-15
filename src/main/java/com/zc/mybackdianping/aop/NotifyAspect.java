package com.zc.mybackdianping.aop;

import com.zc.mybackdianping.constants.RedisConstants;
import com.zc.mybackdianping.dto.CommentDTO;
import com.zc.mybackdianping.dto.NotifyEvent;
import com.zc.mybackdianping.dto.Result;
import com.zc.mybackdianping.entity.Blog;
import com.zc.mybackdianping.entity.Comments;
import com.zc.mybackdianping.service.ICommentService;
import com.zc.mybackdianping.service.INotificationService;
import com.zc.mybackdianping.utils.UserContent;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.io.Serializable;
import java.util.concurrent.ThreadPoolExecutor;

@Aspect
@Component
    public class NotifyAspect {    // 切面

    @Autowired
    @Qualifier("notifyExecutor")
    private ThreadPoolExecutor notifyExecutor;
    @Autowired
    @Qualifier("broadcastExecutor")
    private ThreadPoolExecutor broadcastExecutor;
    @Autowired
    private INotificationService notificationService;
    @Autowired
    private ICommentService commentService;
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Around("@annotation(notify)") // 切入点
    public Object notify(ProceedingJoinPoint pjp, Notify notify) throws Throwable {

        Long userId = UserContent.getUser().getId();
        Object[] args = pjp.getArgs(); // 获取参数

        // proceed 前
        Boolean likedBefore = null;
        NotifyEvent event = NotifyEvent.builder()
                .scene(notify.scene())
                .actorId(userId)
                .build();
        if (notify.scene() == NotifyScene.COMMENT_LIKED){ // 评论点赞
            Comments comments = commentService.getById((Serializable) args[0]);
            event.setCommentId(comments.getId());
            event.setBlogId(comments.getBlogId());

            // 获取点赞状态
            Double score = stringRedisTemplate.opsForZSet()
                    .score(RedisConstants.BLOG_COMMENT_LIKED + comments.getId(), userId.toString());
            event.setLikedBefore(score != null);
        }

        if (notify.scene() == NotifyScene.COMMENT_CREATED){ // 回复评论
            CommentDTO comment = (CommentDTO) args[0];
            event.setCommentId(Long.valueOf(comment.getAnswerId()));
            event.setBlogId(comment.getBlogId());
            event.setAnswerId(comment.getAnswerId());
            event.setContent(comment.getContent());
        }

        // proceed 执行业务
        Object result = pjp.proceed();

        if (!(result instanceof Result r) || !Boolean.TRUE.equals(r.getSuccess())){ // 如果业务执行失败
            return result;
        }

        // proceed 后
        if (notify.scene() == NotifyScene.BLOG_PUBLISHED){ // 发表博客单独走一个线程池
//            Blog blog = (Blog) args[0];
//            broadcastExecutor.execute(() -> notificationService.fanoutAsync(
//                    blog.getId(), event.getActorId(), blog.getContent()
//            ));
        }else {
            if (notify.scene() == NotifyScene.COMMENT_CREATED && event.getAnswerId() == 0){ // 回复评论
                event.setCommentId((Long) r.getData());
            }
            notifyExecutor.execute(() -> notificationService.saveNotification(event));
        }



        return result;
    }
}
