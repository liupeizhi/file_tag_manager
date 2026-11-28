package com.filemanager.dto;

import lombok.Data;

/** 一条「左侧有、右侧缺失或不一致」的记录 */
@Data
public class CompareEntryDTO {

    /**
     * LEFT_ONLY  右侧没有这个文件（未上传）
     * SIZE_DIFF  右侧有同路径文件但大小不同（可能没传完/版本不同）
     * CONTENT_DIFF 大小相同但内容不同（仅严格模式下会产生）
     */
    private String type;

    /** 相对各自根目录的路径 */
    private String relativePath;

    /** 左侧完整路径 */
    private String leftPath;

    /** 右侧完整路径；右侧没有该文件时是「按右侧根目录推算出的应有路径」 */
    private String rightPath;

    /** 右侧是否真的有这个文件 */
    private Boolean rightExists;

    private Long leftSize;

    private Long rightSize;

    private String leftModified;

    private String rightModified;

    /** 取两侧较大值，用于「最小文件」筛选 */
    private Long maxSize;
}
