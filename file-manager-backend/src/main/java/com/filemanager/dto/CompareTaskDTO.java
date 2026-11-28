package com.filemanager.dto;

import lombok.Data;

@Data
public class CompareTaskDTO {

    private String id;

    /** RUNNING / DONE / FAILED / CANCELLED */
    private String status;

    /** SCAN_LEFT / SCAN_RIGHT / HASHING / COMPARING / DONE */
    private String phase;

    private String message;

    private String leftLabel;

    private String rightLabel;

    private Integer scannedLeft;

    private Integer scannedRight;

    /** 需要比对内容的文件对数（仅严格模式） */
    private Integer hashTotal;

    private Integer hashedCount;

    private Long totalBytes;

    private Long readBytes;

    private Integer percent;

    private Integer warningCount;

    private String startedAt;

    private String finishedAt;

    private CompareSummaryDTO summary;
}
