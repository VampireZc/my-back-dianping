package com.zc.mybackdianping.dto;

import com.zc.mybackdianping.aop.NotifyScene;
import lombok.Builder;
import lombok.Data;

// 跨线程传递的不可变事件对象：请求线程组装，池线程只读
// 纪律：actorId 必须在请求线程捕获进来，池线程禁止碰 UserContent（ThreadLocal 跨线程必丢）
@Data
@Builder
public class NotifyEvent {
    private NotifyScene scene;
    // 触发人（请求线程上从 UserContent 取）
    private Long actorId;
    // 评论场景：本次发/回的评论数据
    private Long blogId;
    private Long commentId;
    private Integer answerId;
    // 点赞场景：proceed 前快照的"之前是否已赞"
    private Boolean likedBefore;
    // 内容快照（评论正文/笔记标题，落库前截断255）
    private String content;
}
