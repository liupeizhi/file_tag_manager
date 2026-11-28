package com.filemanager.controller;

import com.filemanager.dto.ApiResponse;
import com.filemanager.dto.ComparePageDTO;
import com.filemanager.dto.CompareRequest;
import com.filemanager.dto.CompareTaskDTO;
import com.filemanager.service.CompareService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 单向文件比较：左侧目录里的文件是否都已经在右侧目录里。
 */
@RestController
@RequestMapping("/api/compare")
public class CompareController {

    @Autowired
    private CompareService compareService;

    @PostMapping
    public ApiResponse<Map<String, String>> compare(@RequestBody CompareRequest request) {
        try {
            String taskId = compareService.createTask(request);
            return ApiResponse.success(Map.of("taskId", taskId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(400, e.getMessage());
        }
    }

    @GetMapping("/tasks/{taskId}")
    public ApiResponse<CompareTaskDTO> getTask(@PathVariable String taskId) {
        try {
            return ApiResponse.success(compareService.getTask(taskId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(404, e.getMessage());
        }
    }

    @GetMapping("/tasks/{taskId}/entries")
    public ApiResponse<ComparePageDTO> getEntries(
            @PathVariable String taskId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) Long minSize) {
        try {
            return ApiResponse.success(compareService.listEntries(taskId, page, size, type, minSize));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(404, e.getMessage());
        }
    }

    @PostMapping("/tasks/{taskId}/cancel")
    public ApiResponse<Void> cancel(@PathVariable String taskId) {
        try {
            compareService.cancel(taskId);
            return ApiResponse.success("已取消", null);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(404, e.getMessage());
        }
    }

    @GetMapping("/tasks/{taskId}/export")
    public ResponseEntity<byte[]> export(@PathVariable String taskId) {
        byte[] csv;
        try {
            csv = compareService.exportCsv(taskId);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        }
        String filename = URLEncoder.encode("compare-" + taskId + ".csv", StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + filename)
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv);
    }
}
