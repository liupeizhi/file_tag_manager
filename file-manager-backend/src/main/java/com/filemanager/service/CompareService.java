package com.filemanager.service;

import com.filemanager.dto.CompareEntryDTO;
import com.filemanager.dto.ComparePageDTO;
import com.filemanager.dto.CompareRequest;
import com.filemanager.dto.CompareSummaryDTO;
import com.filemanager.dto.CompareTaskDTO;
import com.filemanager.dto.FileResource;
import com.filemanager.entity.ServerConfig;
import com.filemanager.repository.ServerConfigRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 单向文件比较（只读）：判断左侧目录里的文件是否都已经在右侧目录里。
 *
 * 按「相对路径」配对：
 *   右侧没有            -> LEFT_ONLY   （未上传）
 *   右侧有但大小不同     -> SIZE_DIFF   （没传完 / 版本不同）
 *   右侧有且大小相同     -> 视为已上传
 *   严格模式下再比内容   -> CONTENT_DIFF
 *
 * 右侧多出来的文件不影响判定，只给个数量。
 */
@Slf4j
@Service
public class CompareService {

    private static final int READ_BUFFER = 64 * 1024;

    /** 单次任务最多扫描的文件数，避免误选巨目录把内存打满 */
    private static final int MAX_FILES = 200_000;

    private static final int MAX_TASKS = 12;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired
    private FileService fileService;

    @Autowired
    private ServerConfigRepository serverConfigRepository;

    private final ExecutorService coordinator = Executors.newFixedThreadPool(2);
    private final ExecutorService hashPool = Executors.newFixedThreadPool(4);
    private final Map<String, CompareTask> tasks = new ConcurrentHashMap<>();

    @PreDestroy
    public void shutdown() {
        coordinator.shutdownNow();
        hashPool.shutdownNow();
    }

    /* ==================== 对外接口 ==================== */

    public String createTask(CompareRequest request) {
        if (request == null
                || request.getLeftServerId() == null || request.getRightServerId() == null
                || request.getLeftPath() == null || request.getRightPath() == null) {
            throw new IllegalArgumentException("请选择左右两侧的服务器与目录");
        }

        String leftPath = normalize(request.getLeftPath());
        String rightPath = normalize(request.getRightPath());
        request.setLeftPath(leftPath);
        request.setRightPath(rightPath);

        if (request.getLeftServerId().equals(request.getRightServerId())) {
            // 同一台服务器上路径不区分大小写(macOS / Windows), 必须按同一目录处理
            if (leftPath.equalsIgnoreCase(rightPath)) {
                throw new IllegalArgumentException("左右两侧是同一个目录，无法比较");
            }
            if (isUnder(leftPath, rightPath) || isUnder(rightPath, leftPath)) {
                throw new IllegalArgumentException("两个目录存在包含关系（一个是另一个的子目录）");
            }
        }

        ServerConfig leftServer = serverConfigRepository.findById(request.getLeftServerId())
                .orElseThrow(() -> new IllegalArgumentException("左侧服务器不存在"));
        ServerConfig rightServer = serverConfigRepository.findById(request.getRightServerId())
                .orElseThrow(() -> new IllegalArgumentException("右侧服务器不存在"));

        CompareTask task = new CompareTask(request);
        task.leftLabel = leftServer.getName() + " · " + leftPath;
        task.rightLabel = rightServer.getName() + " · " + rightPath;

        tasks.put(task.id, task);
        evictOldTasks();

        coordinator.submit(() -> run(task));
        return task.id;
    }

    public CompareTaskDTO getTask(String taskId) {
        return toDTO(requireTask(taskId));
    }

    public ComparePageDTO listEntries(String taskId, int page, int size, String type, Long minSize) {
        CompareTask task = requireTask(taskId);

        List<CompareEntryDTO> filtered = task.entries.stream()
                .filter(e -> {
                    if (type == null || type.isBlank() || "all".equalsIgnoreCase(type)) return true;
                    return type.equalsIgnoreCase(e.getType());
                })
                .filter(e -> minSize == null || minSize <= 0 || e.getMaxSize() >= minSize)
                .collect(Collectors.toList());

        int pageSize = Math.max(1, Math.min(200, size));
        int pageIndex = Math.max(0, page);
        int from = Math.min(filtered.size(), pageIndex * pageSize);
        int to = Math.min(filtered.size(), from + pageSize);

        ComparePageDTO dto = new ComparePageDTO();
        dto.setTotal(filtered.size());
        dto.setPage(pageIndex);
        dto.setSize(pageSize);
        dto.setItems(new ArrayList<>(filtered.subList(from, to)));
        return dto;
    }

    public void cancel(String taskId) {
        CompareTask task = requireTask(taskId);
        if ("RUNNING".equals(task.status)) {
            task.cancelled = true;
            task.message = "正在取消…";
        }
    }

    /** 导出差异报告（UTF-8 BOM，Excel 打开不乱码） */
    public byte[] exportCsv(String taskId) {
        CompareTask task = requireTask(taskId);
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("差异类型,相对路径,左侧完整路径,右侧完整路径,右侧是否存在,左侧大小(字节),右侧大小(字节),左侧修改时间,右侧修改时间\n");
        for (CompareEntryDTO e : task.entries) {
            sb.append(csv(typeLabel(e.getType()))).append(',')
                    .append(csv(e.getRelativePath())).append(',')
                    .append(csv(e.getLeftPath())).append(',')
                    .append(csv(e.getRightPath())).append(',')
                    .append(Boolean.TRUE.equals(e.getRightExists()) ? "是" : "否").append(',')
                    .append(e.getLeftSize() == null ? "" : e.getLeftSize()).append(',')
                    .append(e.getRightSize() == null ? "" : e.getRightSize()).append(',')
                    .append(csv(e.getLeftModified())).append(',')
                    .append(csv(e.getRightModified())).append('\n');
        }
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /* ==================== 任务执行 ==================== */

    private void run(CompareTask task) {
        try {
            Map<String, Item> left = scan(task, "LEFT", task.request.getLeftServerId(),
                    task.request.getLeftPath(), task.scannedLeft);
            if (task.cancelled) { finishCancelled(task); return; }

            task.phase = "SCAN_RIGHT";
            Map<String, Item> right = scan(task, "RIGHT", task.request.getRightServerId(),
                    task.request.getRightPath(), task.scannedRight);
            if (task.cancelled) { finishCancelled(task); return; }

            task.phase = "COMPARING";
            List<CompareEntryDTO> entries = new ArrayList<>();
            int identical = 0;
            List<Pair> pending = new ArrayList<>();

            for (Item l : left.values()) {
                Item r = right.get(l.relativePath);
                if (r == null) {
                    entries.add(toEntry(LEFT_ONLY, l, null, task.request.getRightPath()));
                } else if (r.size != l.size) {
                    entries.add(toEntry(SIZE_DIFF, l, r, task.request.getRightPath()));
                } else {
                    pending.add(new Pair(l, r));
                }
            }

            // 严格模式: 大小相同的再比内容
            boolean strict = Boolean.TRUE.equals(task.request.getStrict());
            task.hashTotal = strict ? pending.size() : 0;
            task.totalBytes = strict
                    ? pending.stream().mapToLong(p -> p.left.size * 2).sum()
                    : 0;

            if (strict && !pending.isEmpty()) {
                task.phase = "HASHING";
                hashPairs(task, pending);
                if (task.cancelled) { finishCancelled(task); return; }
                for (Pair p : pending) {
                    if (p.different) {
                        entries.add(toEntry(CONTENT_DIFF, p.left, p.right, task.request.getRightPath()));
                    } else {
                        identical++;
                    }
                }
            } else {
                identical = pending.size();
            }

            int rightOnly = (int) right.keySet().stream()
                    .filter(p -> !left.containsKey(p))
                    .count();

            entries.sort(Comparator
                    .comparingInt((CompareEntryDTO e) -> typeOrder(e.getType()))
                    .thenComparing(CompareEntryDTO::getRelativePath, String.CASE_INSENSITIVE_ORDER));

            task.entries = entries;
            task.summary = summarize(task, entries, identical, rightOnly);

            finish(task, "DONE", entries.isEmpty()
                    ? "左侧文件在右侧都找到了"
                    : null);
        } catch (Exception e) {
            log.warn("文件比较失败: {}", e.getMessage());
            task.status = "FAILED";
            task.message = e.getMessage() == null ? "比较失败" : e.getMessage();
            task.finishedAt = LocalDateTime.now().format(TIME_FMT);
        }
    }

    private void finishCancelled(CompareTask task) {
        task.status = "CANCELLED";
        task.message = "已取消";
        task.finishedAt = LocalDateTime.now().format(TIME_FMT);
    }

    private void finish(CompareTask task, String status, String message) {
        task.status = status;
        if ("DONE".equals(status)) {
            task.phase = "DONE";
            task.percent = 100;
            task.message = message == null ? "" : message;
        }
        task.finishedAt = LocalDateTime.now().format(TIME_FMT);
        evictOldTasks();
    }

    /** 递归扫一个目录，返回 相对路径 -> 文件 的映射 */
    private Map<String, Item> scan(CompareTask task, String side, Long serverId,
                                   String rootPath, AtomicInteger counter) {
        Map<String, Item> files = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(rootPath);

        boolean ignoreHidden = !Boolean.FALSE.equals(task.request.getIgnoreHidden());
        long minSize = task.request.getMinSize() != null ? Math.max(0, task.request.getMinSize()) : 0;

        while (!queue.isEmpty()) {
            if (task.cancelled) return files;
            String dir = queue.poll();
            if (!visited.add(dir)) continue;

            List<FileResource> entries;
            try {
                entries = fileService.listResources(serverId, dir);
            } catch (Exception e) {
                task.warnings.incrementAndGet();
                if (dir.equals(rootPath)) {
                    throw new IllegalStateException("无法读取目录：" + rootPath + "（" + e.getMessage() + "）");
                }
                continue;
            }

            for (FileResource resource : entries) {
                if (task.cancelled) return files;
                String path = normalize(resource.getPath());
                if (path.equals(dir)) continue;

                if (resource.isDirectory()) {
                    queue.add(path);
                    continue;
                }
                long size = resource.getSize();
                if (size <= 0) continue;
                if (size < minSize) continue;
                if (ignoreHidden && isJunk(resource.getName())) continue;
                if (files.size() + counter.get() >= MAX_FILES) {
                    throw new IllegalStateException("文件数量超过 " + MAX_FILES + "，请选择更小的目录范围");
                }

                Item item = new Item();
                item.side = side;
                item.serverId = serverId;
                item.path = path;
                item.name = nfc(resource.getName());
                item.relativePath = nfc(relativePath(rootPath, path));
                item.size = size;
                item.lastModified = resource.getLastModified();
                files.put(item.relativePath, item);
                counter.incrementAndGet();
            }
        }
        return files;
    }

    /** 严格模式：逐对读完整内容做 SHA-256 */
    private void hashPairs(CompareTask task, List<Pair> pairs) {
        AtomicInteger cursor = new AtomicInteger();
        int threads = Math.min(4, pairs.size());
        List<Callable<Void>> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            workers.add(() -> {
                while (!task.cancelled) {
                    int pos = cursor.getAndIncrement();
                    if (pos >= pairs.size()) break;
                    Pair pair = pairs.get(pos);
                    try {
                        String a = digest(task, pair.left);
                        String b = digest(task, pair.right);
                        pair.different = !a.equals(b);
                    } catch (Exception e) {
                        task.warnings.incrementAndGet();
                        // 读不出来就当作"不同"，宁可多报也不漏报
                        pair.different = true;
                    } finally {
                        task.hashed.incrementAndGet();
                    }
                }
                return null;
            });
        }
        try {
            hashPool.invokeAll(workers);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String digest(CompareTask task, Item item) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = fileService.downloadFile(item.serverId, item.path)) {
            byte[] buffer = new byte[READ_BUFFER];
            int n;
            while ((n = in.read(buffer)) > 0 && !task.cancelled) {
                md.update(buffer, 0, n);
                task.readBytes.addAndGet(n);
            }
        }
        return hex(md.digest());
    }

    private static final String LEFT_ONLY = "LEFT_ONLY";
    private static final String SIZE_DIFF = "SIZE_DIFF";
    private static final String CONTENT_DIFF = "CONTENT_DIFF";

    private CompareEntryDTO toEntry(String type, Item left, Item right, String rightRoot) {
        CompareEntryDTO e = new CompareEntryDTO();
        e.setType(type);
        e.setRelativePath(left.relativePath);
        e.setLeftPath(left.path);
        e.setLeftSize(left.size);
        e.setLeftModified(fmt(left.lastModified));
        if (right != null) {
            e.setRightExists(true);
            e.setRightPath(right.path);
            e.setRightSize(right.size);
            e.setRightModified(fmt(right.lastModified));
            e.setMaxSize(Math.max(left.size, right.size));
        } else {
            e.setRightExists(false);
            // 右侧没有这个文件时，给出"按右侧根目录推算出来的应有路径"，方便排查
            e.setRightPath(join(rightRoot, left.relativePath));
            e.setMaxSize(left.size);
        }
        return e;
    }

    private CompareSummaryDTO summarize(CompareTask task, List<CompareEntryDTO> entries,
                                        int identical, int rightOnly) {
        CompareSummaryDTO s = new CompareSummaryDTO();
        s.setDiffCount(entries.size());
        s.setLeftOnlyCount((int) entries.stream().filter(e -> LEFT_ONLY.equals(e.getType())).count());
        s.setSizeDiffCount((int) entries.stream().filter(e -> SIZE_DIFF.equals(e.getType())).count());
        s.setContentDiffCount((int) entries.stream().filter(e -> CONTENT_DIFF.equals(e.getType())).count());
        s.setIdenticalCount(identical);
        s.setRightOnlyCount(rightOnly);
        s.setLeftFiles(task.scannedLeft.longValue());
        s.setRightFiles(task.scannedRight.longValue());
        s.setDurationMs(System.currentTimeMillis() - task.startedAtMs);
        return s;
    }

    private CompareTaskDTO toDTO(CompareTask task) {
        CompareTaskDTO dto = new CompareTaskDTO();
        dto.setId(task.id);
        dto.setStatus(task.status);
        dto.setPhase(task.phase);
        dto.setMessage(task.message);
        dto.setLeftLabel(task.leftLabel);
        dto.setRightLabel(task.rightLabel);
        dto.setScannedLeft(task.scannedLeft.get());
        dto.setScannedRight(task.scannedRight.get());
        dto.setHashTotal(task.hashTotal);
        dto.setHashedCount(task.hashed.get());
        dto.setTotalBytes(task.totalBytes);
        dto.setReadBytes(task.readBytes.get());
        dto.setPercent(percentOf(task));
        dto.setWarningCount(task.warnings.get());
        dto.setStartedAt(task.startedAt);
        dto.setFinishedAt(task.finishedAt);
        dto.setSummary(task.summary);
        return dto;
    }

    private int percentOf(CompareTask task) {
        if ("DONE".equals(task.status)) return 100;
        if ("FAILED".equals(task.status) || "CANCELLED".equals(task.status)) return task.percent;
        switch (task.phase) {
            case "SCAN_LEFT": return 8;
            case "SCAN_RIGHT": return 20;
            case "HASHING": {
                if (task.hashTotal <= 0) return 25;
                int done = Math.min(task.hashed.get(), task.hashTotal);
                return 25 + (int) Math.round(65.0 * done / task.hashTotal);
            }
            case "COMPARING": return 93;
            default: return 0;
        }
    }

    /* ==================== 工具 ==================== */

    private CompareTask requireTask(String taskId) {
        CompareTask task = tasks.get(taskId);
        if (task == null) throw new IllegalArgumentException("任务不存在或已过期");
        return task;
    }

    private void evictOldTasks() {
        if (tasks.size() <= MAX_TASKS) return;
        tasks.entrySet().stream()
                .filter(e -> !"RUNNING".equals(e.getValue().status))
                .sorted(Comparator.comparingLong(e -> e.getValue().startedAtMs))
                .limit(tasks.size() - MAX_TASKS)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList())
                .forEach(tasks::remove);
    }

    private static String normalize(String path) {
        if (path == null || path.isBlank()) return "/";
        String s = path.trim().replace('\\', '/');
        if (!s.startsWith("/")) s = "/" + s;
        s = s.replaceAll("/{2,}", "/");
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return nfc(s);
    }

    private static boolean isUnder(String parent, String child) {
        String p = parent.toLowerCase(Locale.ROOT);
        String c = child.toLowerCase(Locale.ROOT);
        if ("/".equals(p)) return !"/".equals(c);
        return c.startsWith(p + "/");
    }

    private static String relativePath(String root, String path) {
        if ("/".equals(root)) return path.startsWith("/") ? path.substring(1) : path;
        String prefix = root + "/";
        return path.startsWith(prefix) ? path.substring(prefix.length()) : path;
    }

    private static String join(String root, String relative) {
        if ("/".equals(root)) return "/" + relative;
        return root + "/" + relative;
    }

    private static boolean isJunk(String name) {
        if (name == null || name.isBlank()) return true;
        String lower = name.toLowerCase();
        if (lower.equals(".ds_store") || lower.equals("thumbs.db") || lower.equals("desktop.ini")) return true;
        return lower.startsWith(".");
    }

    private static String nfc(String s) {
        return s == null ? null : Normalizer.normalize(s, Normalizer.Form.NFC);
    }

    private static String fmt(LocalDateTime time) {
        return time == null ? null : time.format(TIME_FMT);
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String csv(String value) {
        if (value == null) return "";
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String typeLabel(String type) {
        if (LEFT_ONLY.equals(type)) return "右侧没有";
        if (SIZE_DIFF.equals(type)) return "大小不同";
        if (CONTENT_DIFF.equals(type)) return "内容不同";
        return type;
    }

    private static int typeOrder(String type) {
        if (LEFT_ONLY.equals(type)) return 0;
        if (SIZE_DIFF.equals(type)) return 1;
        if (CONTENT_DIFF.equals(type)) return 2;
        return 3;
    }

    /* ==================== 内部数据结构 ==================== */

    private static class Item {
        String side;
        Long serverId;
        String path;
        String name;
        String relativePath;
        long size;
        LocalDateTime lastModified;
    }

    private static class Pair {
        final Item left;
        final Item right;
        volatile boolean different;

        Pair(Item left, Item right) {
            this.left = left;
            this.right = right;
        }
    }

    private static class CompareTask {
        final String id = UUID.randomUUID().toString().replace("-", "");
        final CompareRequest request;
        final long startedAtMs = System.currentTimeMillis();
        final String startedAt = LocalDateTime.now().format(TIME_FMT);

        volatile String status = "RUNNING";
        volatile String phase = "SCAN_LEFT";
        volatile String message = "";
        volatile boolean cancelled = false;
        volatile String finishedAt;
        volatile int hashTotal = 0;
        volatile long totalBytes = 0;
        volatile int percent = 0;
        volatile List<CompareEntryDTO> entries = List.of();
        volatile CompareSummaryDTO summary;
        volatile String leftLabel = "";
        volatile String rightLabel = "";

        final AtomicInteger scannedLeft = new AtomicInteger();
        final AtomicInteger scannedRight = new AtomicInteger();
        final AtomicInteger hashed = new AtomicInteger();
        final AtomicInteger warnings = new AtomicInteger();
        final AtomicLong readBytes = new AtomicLong();

        CompareTask(CompareRequest request) {
            this.request = request;
        }
    }
}
