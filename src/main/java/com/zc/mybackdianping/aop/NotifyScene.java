package com.zc.mybackdianping.aop;

public enum NotifyScene {
    // addComments：answerId==0 → type3 评论了我的笔记，否则 type1 回复了我的评论
    COMMENT_CREATED,
    // likeComment：type2 点赞了我的评论（toggle，需前置快照判断方向）
    COMMENT_LIKED,
    // saveBlog：type4 关注广播，粉丝查询与分片在池线程做
    BLOG_PUBLISHED
}
