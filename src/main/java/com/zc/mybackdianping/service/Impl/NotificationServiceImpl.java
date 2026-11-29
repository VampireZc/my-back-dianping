package com.zc.mybackdianping.service.Impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zc.mybackdianping.dto.NotificationReadDTO;
import com.zc.mybackdianping.dto.Result;
import com.zc.mybackdianping.dto.UserDTO;
import com.zc.mybackdianping.entity.Blog;
import com.zc.mybackdianping.entity.Notification;
import com.zc.mybackdianping.entity.User;
import com.zc.mybackdianping.mapper.NotificationMapper;
import com.zc.mybackdianping.service.IBlogService;
import com.zc.mybackdianping.service.INotificationService;
import com.zc.mybackdianping.service.IUserService;
import com.zc.mybackdianping.utils.UserContent;
import com.zc.mybackdianping.vo.NotificationVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class NotificationServiceImpl extends ServiceImpl<NotificationMapper, Notification> implements INotificationService {
    private final IUserService userService;
    private final IBlogService blogService;
    @Override
    public Result getPages(Integer current, Integer type) {
        long userId = checkUser();
        // 查询消息列表
        Page<Notification> page = this.page(
                new Page<>(current, 10),
                new LambdaQueryWrapper<Notification>()
                        .eq(Notification::getUserId, userId)
                        .eq(type != null,Notification::getType, type)
                        .orderByDesc(Notification::getCreateTime)
        );
        List<Notification> rows = page.getRecords();
        // 获取用户ids
        Set<Long> userIds = rows.stream().map(Notification::getUserId).collect(Collectors.toSet());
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
        );

        // 获取blog信息
        CompletableFuture<Map<Long, Blog>> blogAsync = CompletableFuture.supplyAsync(() -> {
            List<Blog> blogList = blogService.listByIds(blogIds);
            return blogList.stream().collect(Collectors.toMap(
                    Blog::getId,
                    b -> b
            ));
        });

        // 一起获取用户和blog信息, 并且组装成NotificationVO
       return CompletableFuture.allOf(userAsync, blogAsync)
                .thenApply(v-> {
                    List<NotificationVO> voList = rows.stream()
                            .map(n -> {
                                // 获取拿到的信息
                                User user = userAsync.join().get(n.getUserId());
                                Blog blog = blogAsync.join().get(n.getBlogId());
                                return NotificationVO.builder()
                                        .id(n.getId())
                                        .type(n.getType())
                                        .status(n.getStatus())
                                        .createTime(n.getCreateTime())
                                        .sourceNick(user.getNickName())
                                        .sourceIcon(user.getIcon())
                                        .blogId(blog.getId())
                                        .blogTitle(blog.getTitle())
                                        .commentId(n.getCommentId())
                                        .content(blog.getContent().substring(0, 20) + "...")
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
        List<Map<Integer, Integer>> mapList = getBaseMapper().getUnreadCount(userId);
        // 获取消息类型和数量的映射
        Map<String, String> collect = mapList.stream().collect(
                Collectors.toMap(
                        item -> String.valueOf(item.get("type")),
                        item -> String.valueOf(item.get("count"))
                )
        );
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
            return Result.ok();
        }
        return Result.fail("操作失败");
    }

    // 校验用户
    private long checkUser() {
        UserDTO user = UserContent.getUser();
        if (user == null) {
            throw new RuntimeException("用户未登录");
        }
        return user.getId();
    }


}
