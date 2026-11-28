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
 * 匹配方式是**按内容**，不看路径：
 *   - 只要右侧任意位置存在内容相同的文件，就算已上传
 *   - 右侧连同样大小的文件都没有        -> SIZE_MISS
 *   - 右侧有同样大小的文件但内容都不同   -> CONTENT_MISS
 *
 * 为了不把所有文件都读一遍：先按大小分桶，只有左右两侧都存在的大小才需要
 * 计算指纹；默认取头尾各 4MB 采样（≤8MB 的文件直接全量），严格模式全量哈希。
 */
@Slf4j
@Service
public class CompareService {

    /** L2 采样长度：头尾各 4MB */
    private static final long SAMPLE_BYTES = 4L * 1024 * 1024;

    /** 小于等于这个大小的文件直接全量哈希 */
    private static final long FULL_HASH_LIMIT = 8L * 1024 * 1024;

    private static final int READ_BUFFER = 64 * 1024;

    private static final int MAX_FILES = 200_000;

    private static final int MAX_TASKS = 12;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String SIZE_MISS = "SIZE_MISS";
    private static final String CONTENT_MISS = "CONTENT_MISS";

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
                .filter(e -> minSize == null || minSize <= 0 || e.getLeftSize() >= minSize)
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
        sb.append("差异类型,相对路径,左侧完整路径,大小(字节),修改时间,说明,右侧同名路径,右侧同名大小(字节),同内容副本数,全部副本路径\n");
        for (CompareEntryDTO e : task.entries) {
            sb.append(csv(typeLabel(e.getType()))).append(',')
                    .append(csv(e.getRelativePath())).append(',')
                    .append(csv(e.getLeftPath())).append(',')
                    .append(e.getLeftSize() == null ? "" : e.getLeftSize()).append(',')
                    .append(csv(e.getLeftModified())).append(',')
                    .append(csv(e.getRightHint())).append(',')
                    .append(csv(e.getRightSameNamePath())).append(',')
                    .append(e.getRightSameNameSize() == null ? "" : e.getRightSameNameSize()).append(',')
                    .append(e.getDuplicateCount() == null ? 1 : e.getDuplicateCount()).append(',')
                    .append(csv(e.getDuplicatePaths() == null ? null : String.join(" | ", e.getDuplicatePaths())))
                    .append('\n');
        }
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /* ==================== 任务执行 ==================== */

    private void run(CompareTask task) {
        try {
            List<Item> left = scan(task, "LEFT", task.request.getLeftServerId(),
                    task.request.getLeftPath(), task.scannedLeft);
            if (task.cancelled) { finishCancelled(task); return; }

            task.leftUnknownSizeCount = (int) left.stream().filter(i -> !i.sizeKnown).count();
            task.phase = "SCAN_RIGHT";
            List<Item> right = scan(task, "RIGHT", task.request.getRightServerId(),
                    task.request.getRightPath(), task.scannedRight);
            if (task.cancelled) { finishCancelled(task); return; }

            task.rightUnknownSizeCount = (int) right.stream().filter(i -> !i.sizeKnown).count();
            task.phase = "COMPARING";

            // 右侧按大小分桶；大小未知的单独放一边, 之后按内容比对
            Map<Long, List<Item>> rightBySize = new HashMap<>();
            List<Item> rightUnknownSize = new ArrayList<>();
            for (Item item : right) {
                if (!item.sizeKnown) rightUnknownSize.add(item);
                else if (item.size > 0) rightBySize.computeIfAbsent(item.size, k -> new ArrayList<>()).add(item);
            }
            Map<String, Item> rightByName = new HashMap<>();
            for (Item item : right) {
                rightByName.putIfAbsent(item.name, item);
            }
            Set<Long> leftSizes = left.stream()
                    .filter(i -> i.sizeKnown)
                    .map(i -> i.size)
                    .collect(Collectors.toSet());
            Set<Long> sharedSizes = rightBySize.keySet().stream()
                    .filter(leftSizes::contains)
                    .collect(Collectors.toSet());

            List<Item> leftPending = left.stream()
                    .filter(i -> i.sizeKnown && sharedSizes.contains(i.size)).collect(Collectors.toList());
            List<Item> rightPending = right.stream()
                    .filter(i -> i.sizeKnown && sharedSizes.contains(i.size)).collect(Collectors.toList());

            // 右侧有大小未知的文件时, 左侧"大小对不上"的文件也要按内容再试一次
            boolean needUnknownCompare = !rightUnknownSize.isEmpty();
            List<Item> leftNoSizeMatch = left.stream()
                    .filter(i -> i.sizeKnown && !sharedSizes.contains(i.size)).collect(Collectors.toList());
            List<Item> leftUnknownSize = left.stream().filter(i -> !i.sizeKnown).collect(Collectors.toList());
            List<Item> leftExtra = new ArrayList<>();
            if (needUnknownCompare) {
                leftExtra.addAll(leftNoSizeMatch);
                leftExtra.addAll(leftUnknownSize);
            }

            boolean strict = Boolean.TRUE.equals(task.request.getStrict());
            task.hashTotal = leftPending.size() + rightPending.size() + leftExtra.size() + rightUnknownSize.size();
            task.totalBytes = leftPending.stream().mapToLong(i -> bytesToRead(i, strict)).sum()
                    + rightPending.stream().mapToLong(i -> bytesToRead(i, strict)).sum()
                    + leftExtra.stream().mapToLong(i -> bytesToRead(i, true)).sum()
                    + rightUnknownSize.stream().mapToLong(i -> bytesToRead(i, true)).sum();

            if (task.hashTotal > 0) {
                task.phase = "HASHING";
                hashItems(task, leftPending, strict);
                hashItems(task, rightPending, strict);
                hashItems(task, rightUnknownSize, true);   // 大小未知只能全量
                hashItems(task, leftExtra, true);
                if (task.cancelled) { finishCancelled(task); return; }
            }

            // 右侧指纹索引（按大小分组，避免不同大小但同指纹的极端情况）
            Map<Long, Set<String>> rightFingerprints = new HashMap<>();
            for (Item item : rightPending) {
                if (item.fingerprint != null) {
                    rightFingerprints
                            .computeIfAbsent(item.size, k -> new HashSet<>())
                            .add(item.fingerprint);
                }
            }
            Set<String> rightUnknownFingerprints = rightUnknownSize.stream()
                    .filter(i -> i.fingerprint != null)
                    .map(i -> i.fingerprint)
                    .collect(Collectors.toSet());
            Set<String> leftFingerprints = new java.util.HashSet<>();
            java.util.stream.Stream.concat(leftPending.stream(), leftExtra.stream())
                    .filter(i -> i.fingerprint != null)
                    .forEach(i -> leftFingerprints.add(i.fingerprint));

            List<CompareEntryDTO> entries = new ArrayList<>();
            Map<CompareEntryDTO, Item> itemOf = new java.util.IdentityHashMap<>();
            int identical = 0;

            for (Item item : left) {
                Item sameName = rightByName.get(item.name);

                // 左侧大小未知: 只能与右侧大小未知的文件按内容比
                if (!item.sizeKnown) {
                    if (item.fingerprint != null && rightUnknownFingerprints.contains(item.fingerprint)) {
                        identical++;
                    } else {
                        CompareEntryDTO e = toEntry(SIZE_MISS, item, 0, sameName,
                                "左侧服务器未返回文件大小，已按内容比对");
                        entries.add(e);
                        itemOf.put(e, item);
                    }
                    continue;
                }

                List<Item> sameSizeRight = rightBySize.get(item.size);
                if (sameSizeRight == null || sameSizeRight.isEmpty()) {
                    // 右侧可能有"大小未知"的同内容文件, 已经按内容算过了
                    if (item.fingerprint != null && rightUnknownFingerprints.contains(item.fingerprint)) {
                        identical++;
                    } else {
                        CompareEntryDTO e = toEntry(SIZE_MISS, item, 0, sameName, null);
                        entries.add(e);
                        itemOf.put(e, item);
                    }
                    continue;
                }
                if (item.fingerprint == null) {
                    // 读不出来就当"没找到"，宁可多报也不漏报
                    task.warnings.incrementAndGet();
                    CompareEntryDTO e = toEntry(CONTENT_MISS, item, sameSizeRight.size(), sameName, null);
                    entries.add(e);
                    itemOf.put(e, item);
                    continue;
                }
                Set<String> candidates = rightFingerprints.get(item.size);
                if (candidates != null && candidates.contains(item.fingerprint)) {
                    identical++;
                } else {
                    CompareEntryDTO e = toEntry(CONTENT_MISS, item, sameSizeRight.size(), sameName, null);
                    entries.add(e);
                    itemOf.put(e, item);
                }
            }

            // 右侧有多少文件在左侧找不到（仅供参考，不算问题）
            int rightUnmatched = 0;
            for (Item item : right) {
                boolean matched = item.fingerprint != null && leftFingerprints.contains(item.fingerprint);
                if (!item.sizeKnown) {
                    if (!matched) rightUnmatched++;
                } else if (!sharedSizes.contains(item.size)) {
                    rightUnmatched++;
                } else if (!matched) {
                    rightUnmatched++;
                }
            }

            // 同一份内容在左侧可能有多个路径（相册里存了多份很常见）。为了不让报告
            // 里出现大量"看起来重复"的行, 先按尺寸挑出可能的副本, 只对这些文件读
            // 前 64KB 算一个快速指纹, 确认内容一致后合并成一条 —— 所有路径都保留。
            int diffFileCount = entries.size();

            Map<Long, List<CompareEntryDTO>> missingBySize = new HashMap<>();
            for (CompareEntryDTO e : entries) {
                Item item = itemOf.get(e);
                if (item != null && item.sizeKnown && item.size > 0) {
                    missingBySize.computeIfAbsent(item.size, k -> new ArrayList<>()).add(e);
                }
            }
            Map<CompareEntryDTO, String> quickKeys = new java.util.IdentityHashMap<>();
            for (List<CompareEntryDTO> bucket : missingBySize.values()) {
                if (bucket.size() < 2) continue;
                for (CompareEntryDTO e : bucket) {
                    try {
                        quickKeys.put(e, quickKey(task, itemOf.get(e)));
                    } catch (Exception ignored) {
                        // 读不出来就不合并, 多一行无所谓
                    }
                }
            }

            List<CompareEntryDTO> merged = new ArrayList<>();
            Map<String, CompareEntryDTO> byContent = new LinkedHashMap<>();
            for (CompareEntryDTO e : entries) {
                String key = quickKeys.get(e);
                if (key == null) {
                    e.setDuplicateCount(1);
                    e.setDuplicatePaths(new ArrayList<>(List.of(e.getLeftPath())));
                    merged.add(e);
                    continue;
                }
                CompareEntryDTO existing = byContent.get(key);
                if (existing == null) {
                    e.setDuplicateCount(1);
                    e.setDuplicatePaths(new ArrayList<>(List.of(e.getLeftPath())));
                    byContent.put(key, e);
                    merged.add(e);
                } else {
                    existing.setDuplicateCount(existing.getDuplicateCount() + 1);
                    existing.getDuplicatePaths().add(e.getLeftPath());
                }
            }

            merged.sort(Comparator
                    .comparingInt((CompareEntryDTO e) -> typeOrder(e.getType()))
                    .thenComparing(CompareEntryDTO::getRelativePath, String.CASE_INSENSITIVE_ORDER));

            task.entries = merged;
            task.diffFileCount = diffFileCount;
            task.summary = summarize(task, merged, identical, rightUnmatched, diffFileCount);

            finish(task, "DONE", merged.isEmpty() ? "左侧文件在右侧都找到了相同内容" : null);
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

    /** 递归扫一个目录，返回文件列表（相对路径只用于展示） */
    private List<Item> scan(CompareTask task, String side, Long serverId,
                            String rootPath, AtomicInteger counter) {
        List<Item> files = new ArrayList<>();
        Set<String> seen = new HashSet<>();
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
                // 真正的空文件跳过; 大小未知(服务端没返回 content-length)的文件要保留,
                // 后面按内容比对 —— 不能把它当成 0 字节
                long size = resource.getSize();
                boolean sizeKnown = resource.isSizeKnown();
                if (sizeKnown && size <= 0) continue;
                if (sizeKnown && size < minSize) continue;
                if (ignoreHidden && isJunk(resource.getName())) continue;
                if (counter.get() >= MAX_FILES) {
                    throw new IllegalStateException("文件数量超过 " + MAX_FILES + "，请选择更小的目录范围");
                }
                if (!seen.add(path)) continue;

                Item item = new Item();
                item.side = side;
                item.serverId = serverId;
                item.path = path;
                item.name = nfc(resource.getName());
                item.relativePath = nfc(relativePath(rootPath, path));
                item.size = size;
                item.sizeKnown = sizeKnown;
                item.lastModified = resource.getLastModified();
                files.add(item);
                counter.incrementAndGet();
            }
        }
        return files;
    }

    private void hashItems(CompareTask task, List<Item> items, boolean strict) {
        if (items.isEmpty()) return;
        AtomicInteger cursor = new AtomicInteger();
        int threads = Math.min(4, items.size());
        List<Callable<Void>> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            workers.add(() -> {
                while (!task.cancelled) {
                    int pos = cursor.getAndIncrement();
                    if (pos >= items.size()) break;
                    Item item = items.get(pos);
                    try {
                        item.fingerprint = fingerprint(task, item, strict);
                    } catch (Exception e) {
                        task.warnings.incrementAndGet();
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

    /**
     * 内容指纹：≤8MB 或严格模式时全量，否则头尾各 4MB 采样。
     * 摘要里带上模式与大小，避免不同模式/不同大小产生同一个值。
     */
    private String fingerprint(CompareTask task, Item item, boolean strict) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        boolean full = strict || !item.sizeKnown || item.size <= FULL_HASH_LIMIT;
        md.update((full ? "L3:" : "L2:").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        md.update(Long.toString(item.size).getBytes(java.nio.charset.StandardCharsets.UTF_8));

        if (full) {
            try (InputStream in = fileService.downloadFile(item.serverId, item.path)) {
                pump(task, md, in, Long.MAX_VALUE);
            }
        } else {
            try (InputStream in = fileService.downloadFile(item.serverId, item.path, 0L, SAMPLE_BYTES - 1)) {
                pump(task, md, in, SAMPLE_BYTES);
            }
            try (InputStream in = fileService.downloadFile(item.serverId, item.path,
                    item.size - SAMPLE_BYTES, item.size - 1)) {
                pump(task, md, in, SAMPLE_BYTES);
            }
        }
        return (full ? "L3-" : "L2-") + hex(md.digest());
    }

    /** 只读前 64KB 的快速指纹, 仅用于合并"同一份内容的多份副本", 不参与判定 */
    private String quickKey(CompareTask task, Item item) throws Exception {
        long limit = Math.min(item.size, 64 * 1024);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = fileService.downloadFile(item.serverId, item.path, 0L, limit - 1)) {
            pump(task, md, in, limit);
        }
        return limit + "-" + hex(md.digest());
    }

    private void pump(CompareTask task, MessageDigest md, InputStream in, long limit) throws IOException {
        byte[] buffer = new byte[READ_BUFFER];
        long remaining = limit;
        while (remaining > 0 && !task.cancelled) {
            int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (n <= 0) break;
            md.update(buffer, 0, n);
            task.readBytes.addAndGet(n);
            remaining -= n;
        }
    }

    private long bytesToRead(Item item, boolean strict) {
        if (!item.sizeKnown) return 0;   // 无法预估
        return bytesToRead(item.size, strict);
    }

    private long bytesToRead(long size, boolean strict) {
        if (strict || size <= FULL_HASH_LIMIT) return size;
        return Math.min(size, SAMPLE_BYTES * 2);
    }

    private CompareEntryDTO toEntry(String type, Item left, int rightSameSizeCount, Item sameNameRight) {
        return toEntry(type, left, rightSameSizeCount, sameNameRight, null);
    }

    private CompareEntryDTO toEntry(String type, Item left, int rightSameSizeCount, Item sameNameRight,
                                    String hintOverride) {
        CompareEntryDTO e = new CompareEntryDTO();
        e.setType(type);
        e.setRelativePath(left.relativePath);
        e.setLeftPath(left.path);
        e.setLeftSize(left.size);
        e.setLeftModified(fmt(left.lastModified));
        e.setRightSameSizeCount(rightSameSizeCount);
        if (sameNameRight != null) {
            e.setRightSameNamePath(sameNameRight.path);
            e.setRightSameNameSize(sameNameRight.size);
        }

        if (hintOverride != null) {
            e.setRightHint(hintOverride);
            return e;
        }

        if (SIZE_MISS.equals(type)) {
            if (sameNameRight != null) {
                // 有同名文件却走到这里, 说明大小对不上(或者上游没读到正确大小)
                String sizeText = humanSize(sameNameRight.size);
                String sameLabel = sameNameRight.size == left.size ? "同名同大小" : "同名但大小不同";
                e.setRightHint("右侧有" + sameLabel + "的文件（" + sizeText + "）：" + sameNameRight.path);
            } else {
                e.setRightHint("右侧没有相同大小的文件");
            }
        } else {
            String base = "右侧有 " + rightSameSizeCount + " 个相同大小的文件，但内容都不同";
            if (sameNameRight != null) {
                base += "；其中同名文件为 " + humanSize(sameNameRight.size) + "：" + sameNameRight.path;
            }
            e.setRightHint(base);
        }
        return e;
    }

    private CompareSummaryDTO summarize(CompareTask task, List<CompareEntryDTO> entries,
                                        int identical, int rightUnmatched, int diffFileCount) {
        CompareSummaryDTO s = new CompareSummaryDTO();
        s.setDiffCount(diffFileCount);
        s.setEntryCount(entries.size());
        s.setSizeMissCount(entries.stream().filter(e -> SIZE_MISS.equals(e.getType()))
                .mapToInt(e -> e.getDuplicateCount() == null ? 1 : e.getDuplicateCount()).sum());
        s.setContentMissCount(entries.stream().filter(e -> CONTENT_MISS.equals(e.getType()))
                .mapToInt(e -> e.getDuplicateCount() == null ? 1 : e.getDuplicateCount()).sum());
        s.setIdenticalCount(identical);
        s.setRightUnmatchedCount(rightUnmatched);
        s.setLeftUnknownSizeCount(task.leftUnknownSizeCount);
        s.setRightUnknownSizeCount(task.rightUnknownSizeCount);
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
            case "COMPARING": return 95;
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

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format("%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format("%.1f MB", mb);
        return String.format("%.2f GB", mb / 1024.0);
    }

    private static String csv(String value) {
        if (value == null) return "";
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String typeLabel(String type) {
        if (SIZE_MISS.equals(type)) return "未找到（无同大小）";
        if (CONTENT_MISS.equals(type)) return "未找到（内容不同）";
        return type;
    }

    private static int typeOrder(String type) {
        if (SIZE_MISS.equals(type)) return 0;
        if (CONTENT_MISS.equals(type)) return 1;
        return 2;
    }

    /* ==================== 内部数据结构 ==================== */

    private static class Item {
        String side;
        Long serverId;
        String path;
        String name;
        String relativePath;
        long size;
        /** 服务端是否返回了大小; false 表示未知(不能当成空文件) */
        boolean sizeKnown = true;
        LocalDateTime lastModified;
        volatile String fingerprint;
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
        volatile int leftUnknownSizeCount = 0;
        volatile int diffFileCount = 0;
        volatile int rightUnknownSizeCount = 0;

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
