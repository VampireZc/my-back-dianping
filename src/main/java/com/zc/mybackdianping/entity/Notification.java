package com.zc.mybackdianping.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_notifications")
@Builder
public class Notification {
    @TableId(type = IdType.AUTO)
    private Long id;
    // 收件人
    private Long userId;
    // 触发人
    private Long sourceUserId;
    // 1回复我的评论 2点赞我的评论 3评论了我的笔记 4关注广播
    private Integer type;
    private Long blogId;
    // 目标对象id：type1/2=评论id 3=一级评论id 4=笔记id，NOT NULL（uk 防重依赖它）
    private Long commentId;
    // 内容快照
    private String content;
    // 0未读 1已读
    private Integer status;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
