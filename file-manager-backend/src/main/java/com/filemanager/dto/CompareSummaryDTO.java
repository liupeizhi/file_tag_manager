package com.filemanager.dto;

import lombok.Data;

@Data
public class CompareSummaryDTO {

    /** 左侧有、右侧缺失或不一致的文件数 */
    private Integer diffCount;

    /** 右侧完全没有该文件 */
    private Integer leftOnlyCount;

    /** 右侧有同路径但大小不同 */
    private Integer sizeDiffCount;

    /** 大小相同但内容不同（仅严格模式） */
    private Integer contentDiffCount;

    /** 右侧已存在且判定一致 */
    private Integer identicalCount;

    /** 右侧多出来的文件数（不影响"是否都上传完"的判定） */
    private Integer rightOnlyCount;

    private Long leftFiles;

    private Long rightFiles;

    private Long durationMs;
}
