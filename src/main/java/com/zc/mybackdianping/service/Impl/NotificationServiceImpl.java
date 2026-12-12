package com.zc.mybackdianping.service.Impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zc.mybackdianping.constants.RedisConstants;
import com.zc.mybackdianping.dto.NotificationReadDTO;
import com.zc.mybackdianping.dto.NotifyEvent;
import com.zc.mybackdianping.dto.Result;
import com.zc.mybackdianping.dto.UserDTO;
import com.zc.mybackdianping.entity.*;
import com.zc.mybackdianping.mapper.NotificationMapper;
import com.zc.mybackdianping.service.*;
import com.zc.mybackdianping.utils.UserContent;
import com.zc.mybackdianping.vo.NotificationPageVO;
import com.zc.mybackdianping.vo.NotificationVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static cn.hutool.core.collection.ListUtil.partition;

@Service
@Slf4j
@RequiredArgsConstructor
public class NotificationServiceImpl extends ServiceImpl<NotificationMapper, Notification> implements INotificationService {
    private final IUserService userService;
    private final IBlogService blogService;
    private final StringRedisTemplate stringRedisTemplate;
    private final ICommentService commentService;
    private final IFollowService followService;
    @Qualifier("broadcastExecutor")
    private final ExecutorService broadcastExecutor;

    @Qualifier("notifyExecutor")
    private final ExecutorService notifyExecutor;

    @Override
    public Result getPages(Integer current, Integer type) {
        long userId = checkUser();
        // 查询消息列表
        Page<Notification> page = this.page(
                new Page<>(current, 10),
                new LambdaQueryWrapper<Notification>()
                        .eq(Notification::getUserId, userId)
                        .eq(type != null,Notification::getType, type)
                        .orderByDesc(Notification::getId)
        );
        List<Notification> rows = page.getRecords();
        if (rows.isEmpty()) {
            return Result.ok(NotificationPageVO.builder()
                    .records(List.of())
                    .total(0).current(current).size(10).pages(0)
                    .build());
        }
        // 获取用户ids
        Set<Long> userIds = rows.stream().map(Notification::getSourceUserId).collect(Collectors.toSet());
        // 获取blog的ids
        Set<Long> blogIds = rows.stream().map(Notification::getBlogId).collect(Collectors.toSet());

        // 获取用户信息
        CompletableFuture<Map<Long, User>> userAsync = CompletableFuture.supplyAsync(() -> {
                    List<User> userList = userService.listByIds(userIds);
                    return userList.stream().collect(Collectors.toMap(
                            User::getId,
                            u -> u
                    ));
                }
        , notifyExecutor);

        // 获取blog信息
        CompletableFuture<Map<Long, Blog>> blogAsync = CompletableFuture.supplyAsync(() -> {
            List<Blog> blogList = blogService.listByIds(blogIds);
            return blogList.stream().collect(Collectors.toMap(
                    Blog::getId,
                    b -> b
            ));
        }, notifyExecutor);

        // 一起获取用户和blog信息, 并且组装成NotificationVO
       return CompletableFuture.allOf(userAsync, blogAsync)
                .thenApply(v-> {
                    Map<Long, User> userMap = userAsync.join();
                    Map<Long, Blog> blogMap = blogAsync.join();

                    List<NotificationVO> voList = rows.stream()
                            .map(n -> {
                                // 获取拿到的信息
                                User user = userMap.get(n.getSourceUserId());
                                Blog blog = blogMap.get(n.getBlogId());
                                return NotificationVO.builder()
                                        .id(n.getId())
                                        .type(n.getType())
                                        .status(n.getStatus())
                                        .createTime(n.getCreateTime())
                                        .sourceUserId(n.getSourceUserId())
                                        .sourceNick(user != null ? user.getNickName() : "已注销用户")
                                        .sourceIcon(user != null ? user.getIcon() : "")
                                        .blogId(n.getBlogId())
                                        .blogTitle(blog != null ? blog.getTitle() : "笔记已删除")
                                        .commentId(n.getCommentId())
                                        .content(StrUtil.maxLength(n.getContent(), 50))
                                        .build();
                            })
                            .collect(Collectors.toList());
                    Page<NotificationVO> voPage = new Page<NotificationVO>().setRecords(voList);
                    return Result.ok(voPage);
                })
                .exceptionally(
                        e -> {
                            log.error("获取消息列表失败", e);
                            return Result.fail("获取消息列表失败");
                        }
                )
                .join();
    }

    @Override
    public Result getUnreadCount() {
        long userId = checkUser();
        String key = (RedisConstants.NOTIFY_UNCOUNT_KEY + userId);
        if (stringRedisTemplate.hasKey(key)) {
            log.info("消息数量命中存在缓存");
            Map<Object, Object> map = stringRedisTemplate.opsForHash().entries(key);
            // 如果匹配到了空缓存空数据不返回
            if ("0".equals(map.get("total"))) {
                return Result.ok(List.of());
            }
            return Result.ok(map);
        }
        List<Map<Integer, Integer>> mapList = getBaseMapper().getUnreadCount(userId);
        // 获取消息类型和数量的映射
        Map<String, String> collect = mapList.stream().collect(
                Collectors.toMap(
                        item -> String.valueOf(item.get("type")),
                        item -> String.valueOf(item.get("count"))
                )
        );
        // 累加count
        long total = collect.values().stream().mapToLong(Long::parseLong).sum();
        collect.put("total", String.valueOf(total));
        if ("0".equals(collect.get("total"))){
            // 缓存空值防止缓存击穿
            stringRedisTemplate.opsForHash().putAll(key, Map.of(
                    "1", "0", "2", "0","3", "0", "4", "0","total", "0"
            ));
            stringRedisTemplate.expire(key, RedisConstants.NOTIFY_UNCOUNT_EXPIRE, TimeUnit.MINUTES);
        }else {
            stringRedisTemplate.opsForHash().putAll(key, collect);
            stringRedisTemplate.expire(key, RedisConstants.NOTIFY_UNCOUNT_EXPIRE, TimeUnit.MINUTES);

        }

        return Result.ok(collect);
    }

    @Override
    public Result readNotification(NotificationReadDTO notificationReadDTO) {
        long userId = checkUser();
        boolean update = false;
        if (notificationReadDTO.getIds() != null && !notificationReadDTO.getIds().isEmpty()){ // 读单条消息
                 update = update()
                    .set("status", 1)
                    .eq("user_id", userId)
                    .eq("status", 0)
                    .in("id", notificationReadDTO.getIds())
                    .update();
        }else { // 点击批量已读
                 update = update()
                    .set("status", 1)
                    .eq("user_id", userId)
                    .eq("status", 0)
                    .update();
        }
        if (update){
            stringRedisTemplate.delete(RedisConstants.NOTIFY_UNCOUNT_KEY + userId);
            return Result.ok();
        }
        return Result.fail("操作失败");
    }

    @Override
    public void saveNotification(NotifyEvent event) {
        try {
            // 收件人id
            Long receiverId = null;
            Integer type = null;
            Long commentId = null;
            String content = null;
            switch (event.getScene()){
                case COMMENT_CREATED -> { // 回复评论
                    Integer answerId = event.getAnswerId();
                    if (answerId == 0){ // 一级评论 → 通知笔记作者
                        Blog blog = blogService.getById(event.getBlogId());
                        if (blog == null) return;
                        receiverId = blog.getUserId();
                        commentId = event.getCommentId(); // 本次新评论id（save后回填进事件）
                        type = 3;
                    }else {             // 二级回复 → 通知被回复评论的作者
                        Comments comments = commentService.getById(answerId);
                        if (comments == null) return;
                        receiverId = comments.getUserId();
                        commentId = comments.getId();     // 被回复的那条评论id
                        type = 1;
                    }
                    content = StrUtil.maxLength(event.getContent(), 255);

                }
                case COMMENT_LIKED -> { // 点赞（commentId 装被点赞的评论id）
                    if (Boolean.TRUE.equals(event.getLikedBefore())){
                        return; // 取消点赞不通知
                    }
                    Comments comments = commentService.getById(event.getCommentId());
                    if (comments == null) return;
                    commentId = comments.getId();
                    receiverId = comments.getUserId();
                    content = null; // 点赞卡片前端不渲染内容块
                    type = 2;
                }
                case BLOG_PUBLISHED -> { // 广播走第7步 fanoutAsync 分片实现，不进本方法
                    log.warn("BLOG_PUBLISHED 不在 saveNotification 处理，忽略：{}", event);
                    return;
                }
            }
            if (Objects.equals(receiverId, event.getActorId())) return; // 自己触发不通知
            Notification built = Notification.builder()
                    .userId(receiverId)
                    .sourceUserId(event.getActorId())
                    .type(type)
                    .blogId(event.getBlogId())
                    .commentId(commentId)
                    .content(content)
                    .status(0)
                    .createTime(LocalDateTime.now())
                    .updateTime(LocalDateTime.now())
                    .build();

            int rows = getBaseMapper().batchInsertWithUpsert(List.of(built));
            log.info("通知落库完成 scene={} receiver={} rows={}", event.getScene(), receiverId, rows);
            if (rows >= 1){ // 1=新插入 2=已读复活；0=重复触发且本就未读，无需动缓存
                stringRedisTemplate.delete(RedisConstants.NOTIFY_UNCOUNT_KEY + receiverId);
            }
        } catch (Exception e) {
            log.error("通知生成失败 event={}", event, e);
        }
    }

    @Override
    public void fanoutAsync(Long blogId, Long bloggerId, String title) {
        List<Follow> list = followService.query().eq("follow_user_id", bloggerId).list();
        // 获取粉丝id集合
        List<Long> ids = list.stream().map(f -> f.getUserId()).toList();
        if (ids.isEmpty()) return;

        long now = System.currentTimeMillis();

        // 按200开始切片
        int batchSize = 200;
        List<List<Long>> partition = partition(ids, batchSize);
        log.info("分片总数：{}", partition.size());

        // 每个切片一个任务
        List<CompletableFuture<Integer>> futures = partition.stream().map(idsSlice -> CompletableFuture.supplyAsync(() -> {
            log.info("开始处理切片：{}", idsSlice);
            try {
                List<Notification> rows = idsSlice.stream().map(id -> Notification.builder()
                        .userId(id)
                        .sourceUserId(bloggerId)
                        .type(4)
                        .blogId(blogId)
                        .commentId(blogId)
                        .content(StrUtil.maxLength(title, 255))
                        .status(0)
                        .createTime(LocalDateTime.now())
                        .updateTime(LocalDateTime.now())
                        .build()).toList();

                int r = getBaseMapper().batchInsertWithUpsert(rows);
                syncRedisAfterFanout(idsSlice, blogId, now); // 同步Redis
                // 数据落库之后批量删除现有缓存，防止不一致情况：N 个删除命令 → 1 次往 Redis
                // delUncountBatch(idsSlice);
                log.info("切片处理完成：{}，影响行数：{}", idsSlice, r);
                return r;
            } catch (Exception e) {
                log.error("广播分片失败 blogger={} size={}", bloggerId, idsSlice.size(), e);
                return 0;
            }
        }, broadcastExecutor)).toList();

        // 汇总allOf统计成功数的日志
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .whenComplete((v, ex) -> {
                    int ok = futures.stream().mapToInt(f -> f.getNow(0)).sum();
                    log.info("广播完成 blog={} 目标={} 成功分片={}", blogId, ids.size(), ok);
                });

    }

    private void delUncountBatch(List<Long> idsSlice) {
        stringRedisTemplate.executePipelined(
                (RedisCallback<Object>) connection -> {
                    for (Long id : idsSlice) {
                        connection.keyCommands().del((RedisConstants.NOTIFY_UNCOUNT_KEY + id).getBytes());
                    }
                    return null;
                }
        );
    }

    // 校验用户
    private long checkUser() {
        UserDTO user = UserContent.getUser();
        if (user == null) {
            throw new RuntimeException("用户未登录");
        }
        return user.getId();
    }

    private void syncRedisAfterFanout(List<Long> idsSlice, Long blogId, long score) {
        byte[] blogIdBytes = blogId.toString().getBytes(StandardCharsets.UTF_8);
        stringRedisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            for (Long fanId : idsSlice) {
                connection.keyCommands().del((RedisConstants.NOTIFY_UNCOUNT_KEY + fanId).getBytes(StandardCharsets.UTF_8));
                connection.zSetCommands().zAdd(
                        (RedisConstants.BLOG_FANS_KEY + fanId).getBytes(StandardCharsets.UTF_8),
                        score,
                        blogIdBytes
                );
            }
            return null;
        });
    }


}
