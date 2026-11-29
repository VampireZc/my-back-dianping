package com.zc.mybackdianping.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zc.mybackdianping.entity.Notification;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

@Mapper
public interface NotificationMapper extends BaseMapper<Notification> {


    List<Map<Integer, Integer>> getUnreadCount(long userId);

    // 批量插入 + 幂等复活（PRD §4.3），返回值为各行的 ON DUPLICATE 影响行数之和：
    // 1=新插入 2=已读复活 0=本就未读——用返回值判断要不要失效未读缓存
    int batchInsertWithUpsert(@Param("list") List<Notification> list);
}
