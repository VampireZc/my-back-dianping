package com.zc.mybackdianping.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.zc.mybackdianping.entity.Search;

public interface ISearchService extends IService<Search> {
    void insertHis(Search search);
}
