package com.zc.mybackdianping.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.zc.mybackdianping.dto.NotificationReadDTO;
import com.zc.mybackdianping.dto.NotifyEvent;
import com.zc.mybackdianping.dto.Result;
import com.zc.mybackdianping.entity.Notification;

public interface INotificationService extends IService<Notification> {

    // 获取分页消息列表
    Result getPages(Integer current, Integer type);

    // 获取未读消息数量
    Result getUnreadCount();

    // 读取消息
    Result readNotification(NotificationReadDTO notificationReadDTO);

    // 存消息
    void saveNotification(NotifyEvent event);

    // 博客发布
    void fanoutAsync (Long blogId, Long bloggerId, String title);
}
