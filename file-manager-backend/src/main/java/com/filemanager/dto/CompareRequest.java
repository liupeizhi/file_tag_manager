package com.filemanager.dto;

import lombok.Data;

/**
 * 单向文件比较的入参：判断「左侧目录里的文件是否都已经在右侧目录里」。
 */
@Data
public class CompareRequest {

    private Long leftServerId;

    private Long rightServerId;

    private String leftPath;

    private String rightPath;

    /** 忽略小于该字节数的文件; null 视为 0 */
    private Long minSize;

    /** 忽略隐藏文件与系统垃圾文件; null 视为 true */
    private Boolean ignoreHidden;

    /**
     * 严格模式: 对「右侧存在且大小相同」的文件再读内容哈希。
     * 默认 false —— 只按路径 + 大小判断，速度快。
     */
    private Boolean strict;
}
