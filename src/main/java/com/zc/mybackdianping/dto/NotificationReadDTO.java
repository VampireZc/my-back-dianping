package com.zc.mybackdianping.dto;

import lombok.Data;

import java.util.List;

// PUT /notification/read 请求体：{"ids":[1,2]} 或 {"all":true}
@Data
public class NotificationReadDTO {
    private List<Long> ids;
    private Boolean all;
}
