package com.zc.mybackdianping.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;

@Data
@EqualsAndHashCode(callSuper = false) // 父类的属性不参与比较
@Accessors(chain = true) // 开启链式调用
@TableName("tb_search_history")
@Builder
public class Search implements Serializable {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String keyword;
    @TableField(fill = FieldFill.INSERT)
    private String createTime;
}
