package com.zc.mybackdianping.service.Impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zc.mybackdianping.entity.Search;
import com.zc.mybackdianping.mapper.SearchMapper;
import com.zc.mybackdianping.service.ISearchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class SearchServiceImpl extends ServiceImpl<SearchMapper, Search> implements ISearchService  {
    @Override
    @Async("insertHistoryExecutor")
    public void insertHis(Search search) {
        // 插入搜索历史
        save(search);
        log.info("插入搜索历史: {}", search);
    }
}
