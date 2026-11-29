package com.zc.mybackdianping.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

// 前端分页契约：records/total/current/pages（与评论页一致）
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NotificationPageVO {
    private List<NotificationVO> records;
    private long total;
    private long current;
    private long size;
    private long pages;
}
