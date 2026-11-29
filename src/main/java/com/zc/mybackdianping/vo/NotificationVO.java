package com.zc.mybackdianping.vo;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

// 前端契约（PRD §9），字段名冻结勿改
@Data
@Builder
public class NotificationVO {
    private Long id;
    private Integer type;
    private Integer status;
    private LocalDateTime createTime;
    private Long sourceUserId;
    private String sourceNick;
    private String sourceIcon;
    private Long blogId;
    private String blogTitle;
    private Long commentId;
    private String content;
}
