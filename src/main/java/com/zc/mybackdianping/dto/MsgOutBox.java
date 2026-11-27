package com.zc.mybackdianping.dto;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("msg_outbox")
@Builder
public class MsgOutBox {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String bizId;
    private String exchange;
    private String routingKey;
    private String body;
    private Integer status;
    private Integer retry;
    private LocalDateTime nextTime;
    private String err;
    private LocalDateTime createTime;
}
