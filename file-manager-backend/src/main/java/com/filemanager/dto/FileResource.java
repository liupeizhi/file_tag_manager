package com.filemanager.dto;

import lombok.Data;
import java.time.LocalDateTime;

@Data
public class FileResource {
    private String path;
    private String name;
    private boolean isDirectory;
    private long size;
    /** 服务端是否返回了 content-length; false 表示大小未知(不是空文件) */
    private boolean sizeKnown = true;
    private LocalDateTime lastModified;
    private String contentType;
    
    public FileResource() {}
    
    public FileResource(String path, String name, boolean isDirectory, long size, LocalDateTime lastModified, String contentType) {
        this.path = path;
        this.name = name;
        this.isDirectory = isDirectory;
        this.size = size;
        this.lastModified = lastModified;
        this.contentType = contentType;
    }
}