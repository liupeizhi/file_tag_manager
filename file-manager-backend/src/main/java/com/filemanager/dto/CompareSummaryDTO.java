package com.filemanager.dto;

import lombok.Data;

@Data
public class CompareSummaryDTO {

    /** 左侧有、但右侧找不到相同内容的文件数（按文件计） */
    private Integer diffCount;

    /** 合并同内容副本后的记录条数（表格行数） */
    private Integer entryCount;

    /** 右侧连同样大小的文件都没有 */
    private Integer sizeMissCount;

    /** 右侧有同样大小的文件，但内容都不同 */
    private Integer contentMissCount;

    /** 左侧文件在右侧找到了相同内容（路径可能不同） */
    private Integer identicalCount;

    /** 右侧有、但左侧没有相同内容的文件数（仅供参考，不算问题） */
    private Integer rightUnmatchedCount;

    /** 左侧服务器未返回大小的文件数（已按内容比对） */
    private Integer leftUnknownSizeCount;

    /** 右侧服务器未返回大小的文件数（已按内容比对） */
    private Integer rightUnknownSizeCount;

    private Long leftFiles;

    private Long rightFiles;

    private Long durationMs;
}
