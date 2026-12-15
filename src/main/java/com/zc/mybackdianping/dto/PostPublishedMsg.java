package com.zc.mybackdianping.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PostPublishedMsg {
    private Long blogId;
    private Long authorId;
    private String content;
}
