package com.zc.mybackdianping.vo;

import com.zc.mybackdianping.entity.Shop;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShopPageVO {
    private List<Shop> records;
    private long total;
    private long current;
    private long size;
    private long pages;
}
