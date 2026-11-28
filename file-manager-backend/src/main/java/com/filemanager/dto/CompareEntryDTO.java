package com.filemanager.dto;

import lombok.Data;

import java.util.List;

/** 一条「左侧有、但右侧全目录里都找不到相同内容」的记录 */
@Data
public class CompareEntryDTO {

    /**
     * SIZE_MISS    右侧连同样大小的文件都没有
     * CONTENT_MISS 右侧有同样大小的文件，但内容都不同
     */
    private String type;

    /** 左侧文件相对源目录的路径 */
    private String relativePath;

    /** 左侧完整路径 */
    private String leftPath;

    private Long leftSize;

    private String leftModified;

    /** 便于理解的说明，例如「右侧有 2 个同大小文件，内容不同」 */
    private String rightHint;

    /** 右侧同样大小的文件数量（0 表示没有） */
    private Integer rightSameSizeCount;

    /** 右侧「同名」文件的路径（存在时给出，便于核对是不是大小对不上） */
    private String rightSameNamePath;

    /** 右侧「同名」文件的大小（字节） */
    private Long rightSameNameSize;

    /** 左侧有多少个内容完全相同的副本（含本条） */
    private Integer duplicateCount;

    /** 这些副本的完整路径（含本条） */
    private List<String> duplicatePaths;
}
