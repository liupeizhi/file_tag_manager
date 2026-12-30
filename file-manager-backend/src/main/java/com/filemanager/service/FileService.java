package com.filemanager.service;

import com.filemanager.config.PasswordEncryptor;
import com.filemanager.dto.FileDTO;
import com.filemanager.dto.FileResource;
import com.filemanager.entity.FileMetadata;
import com.filemanager.entity.FileTagRelation;
import com.filemanager.entity.ServerConfig;
import com.filemanager.exception.ProtocolException;
import com.filemanager.repository.FileMetadataRepository;
import com.filemanager.repository.FileTagRelationRepository;
import com.filemanager.repository.ServerConfigRepository;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class FileService {

    private static final int MAX_RECURSION_DEPTH = 20;

    @Autowired
    private ServerConfigRepository serverConfigRepository;

    @Autowired
    private FileMetadataRepository fileMetadataRepository;

    @Autowired
    private FileTagRelationRepository fileTagRelationRepository;

    @Autowired
    private Map<String, FileProtocolService> protocolServices;

    @Autowired
    private PasswordEncryptor passwordEncryptor;
    
    private static final Map<String, Map<String, String>> FILE_TYPE_MAP = new HashMap<>();
    
    static {
        FILE_TYPE_MAP.put("pdf", Map.of("icon", "pdf", "color", "#E74C3C", "type", "document"));
        FILE_TYPE_MAP.put("doc", Map.of("icon", "word", "color", "#3498DB", "type", "document"));
        FILE_TYPE_MAP.put("docx", Map.of("icon", "word", "color", "#3498DB", "type", "document"));
        FILE_TYPE_MAP.put("xls", Map.of("icon", "excel", "color", "#27AE60", "type", "document"));
        FILE_TYPE_MAP.put("xlsx", Map.of("icon", "excel", "color", "#27AE60", "type", "document"));
        FILE_TYPE_MAP.put("jpg", Map.of("icon", "image", "color", "#9B59B6", "type", "image"));
        FILE_TYPE_MAP.put("jpeg", Map.of("icon", "image", "color", "#9B59B6", "type", "image"));
        FILE_TYPE_MAP.put("png", Map.of("icon", "image", "color", "#9B59B6", "type", "image"));
        FILE_TYPE_MAP.put("gif", Map.of("icon", "image", "color", "#9B59B6", "type", "image"));
        FILE_TYPE_MAP.put("mp4", Map.of("icon", "video", "color", "#E91E63", "type", "video"));
        FILE_TYPE_MAP.put("avi", Map.of("icon", "video", "color", "#E91E63", "type", "video"));
        FILE_TYPE_MAP.put("mp3", Map.of("icon", "audio", "color", "#00BCD4", "type", "audio"));
        FILE_TYPE_MAP.put("wav", Map.of("icon", "audio", "color", "#00BCD4", "type", "audio"));
        FILE_TYPE_MAP.put("zip", Map.of("icon", "archive", "color", "#FF9800", "type", "archive"));
        FILE_TYPE_MAP.put("txt", Map.of("icon", "text", "color", "#95A5A6", "type", "document"));
        FILE_TYPE_MAP.put("md", Map.of("icon", "markdown", "color", "#34495E", "type", "document"));
    }
    
    private FileProtocolService getProtocolService(ServerConfig server) {
        String protocol = server.getProtocol() != null ? server.getProtocol().toLowerCase() : "webdav";
        
        if (protocol.equals("http") || protocol.equals("https")) {
            protocol = "webdav";
        }
        
        String beanName = protocol.equals("webdav") ? "webDavService" : protocol + "Service";
        FileProtocolService service = protocolServices.get(beanName);
        if (service == null) {
            throw new ProtocolException(protocol, "init", "不支持的协议类型: " + protocol);
        }
        return service;
    }
    
    private String getExtension(String filename) {
        if (filename == null || filename.isEmpty()) return "";
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(dot + 1).toLowerCase() : "";
    }
    
    public List<FileDTO> getFileTree(Long serverId, String path) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        List<FileResource> resources = service.listFiles(server, path);
        
        return resources.stream()
                .filter(r -> !isSamePath(r.getPath(), path))
                .map(r -> toDTO(r, serverId))
                .collect(Collectors.toList());
    }
    
    public Page<FileDTO> getFileList(Long serverId, String path, String name, String type,
                                      String startDate, String endDate,
                                      String sortBy, String sortOrder,
                                      int page, int size) {
        if (serverId == null) {
            return Page.empty();
        }
        
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        List<FileResource> resources = service.listFiles(server, path != null ? path : "/");
        
        List<FileDTO> allFiles = resources.stream()
                .filter(r -> !isSamePath(r.getPath(), path))
                .map(r -> toDTO(r, serverId))
                .collect(Collectors.toList());
        
        if (name != null && !name.isEmpty()) {
            allFiles = allFiles.stream()
                    .filter(f -> f.getName() != null && f.getName().toLowerCase().contains(name.toLowerCase()))
                    .collect(Collectors.toList());
        }
        
        if (type != null && !type.isEmpty()) {
            allFiles = allFiles.stream()
                    .filter(f -> f.getFileType() != null && f.getFileType().equalsIgnoreCase(type))
                    .collect(Collectors.toList());
        }
        
        allFiles.sort((a, b) -> {
            if ("desc".equalsIgnoreCase(sortOrder)) {
                return compareFiles(b, a, sortBy);
            }
            return compareFiles(a, b, sortBy);
        });
        
        int total = allFiles.size();
        int fromIndex = page * size;
        int toIndex = Math.min(fromIndex + size, total);
        
        List<FileDTO> pageContent = fromIndex < total ? 
                allFiles.subList(fromIndex, toIndex) : List.of();
        
        return new org.springframework.data.domain.PageImpl<>(
                pageContent, 
                PageRequest.of(page, size), 
                total);
    }
    
    private int compareFiles(FileDTO a, FileDTO b, String sortBy) {
        if (sortBy == null) sortBy = "name";
        
        switch (sortBy) {
            case "name":
                return String.CASE_INSENSITIVE_ORDER.compare(
                        a.getName() != null ? a.getName() : "",
                        b.getName() != null ? b.getName() : "");
            case "size":
                return Long.compare(a.getSize() != null ? a.getSize() : 0, 
                                   b.getSize() != null ? b.getSize() : 0);
            case "lastModified":
                if (a.getLastModified() == null && b.getLastModified() == null) return 0;
                if (a.getLastModified() == null) return -1;
                if (b.getLastModified() == null) return 1;
                return a.getLastModified().compareTo(b.getLastModified());
            default:
                return 0;
        }
    }
    
    @Transactional
    public Map<String, Integer> syncFiles(Long serverId, String path) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        
        Map<String, Integer> result = new HashMap<>();
        result.put("added", 0);
        result.put("updated", 0);
        result.put("deleted", 0);
        
        Map<String, FileResource> fileResources = new HashMap<>();
        collectResources(service, server, path, fileResources);
        
        String pathPrefix = path.equals("/") ? "/" : path;
        List<FileMetadata> existingMetadata = fileMetadataRepository.findByServerId(serverId).stream()
                .filter(m -> m.getPath().startsWith(pathPrefix) || path.equals("/"))
                .collect(Collectors.toList());
        
        Map<String, FileMetadata> existingMap = existingMetadata.stream()
                .collect(Collectors.toMap(FileMetadata::getPath, m -> m));
        
        for (FileMetadata metadata : existingMetadata) {
            if (!fileResources.containsKey(metadata.getPath())) {
                fileTagRelationRepository.deleteByFileId(metadata.getId());
                fileTagRelationRepository.deleteByFilePathStartingWithAndServerId(metadata.getPath() + "/", serverId);
                fileMetadataRepository.delete(metadata);
                result.put("deleted", result.get("deleted") + 1);
            }
        }
        
        for (Map.Entry<String, FileResource> entry : fileResources.entrySet()) {
            String filePath = entry.getKey();
            FileResource resource = entry.getValue();
            
            if (existingMap.containsKey(filePath)) {
                FileMetadata metadata = existingMap.get(filePath);
                updateMetadataFromResource(metadata, resource);
                fileMetadataRepository.save(metadata);
                result.put("updated", result.get("updated") + 1);
            } else {
                FileMetadata metadata = createMetadataFromResource(serverId, resource);
                fileMetadataRepository.save(metadata);
                result.put("added", result.get("added") + 1);
            }
        }
        
        return result;
    }
    
    private void collectResources(FileProtocolService service, ServerConfig server, String path, Map<String, FileResource> allResources, int currentDepth) {
        if (currentDepth > MAX_RECURSION_DEPTH) {
            return;
        }
        try {
            List<FileResource> resources = service.listFiles(server, path);
            for (FileResource resource : resources) {
                if (!isSamePath(resource.getPath(), path)) {
                    allResources.put(resource.getPath(), resource);
                    if (resource.isDirectory()) {
                        collectResources(service, server, resource.getPath(), allResources, currentDepth + 1);
                    }
                }
            }
        } catch (Exception e) {
        }
    }

    /**
     * 递归取目录树(只含文件夹), 用于「目录关系图」。
     * 受 maxDepth 与 maxNodes 双重限制, 避免超大 NAS 目录导致长时间阻塞。
     */
    public List<FileDTO> getDirectoryTree(Long serverId, String path, int maxDepth, int maxNodes,
                                         boolean includeFiles, int maxFilesPerDir) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        int[] budget = { Math.max(1, maxNodes) };
        int[] fileBudget = { Math.max(0, maxFilesPerDir) };
        return collectDirectories(service, server, path, 0, Math.max(1, maxDepth),
                budget, includeFiles, fileBudget);
    }

    private List<FileDTO> collectDirectories(FileProtocolService service, ServerConfig server,
                                             String path, int depth, int maxDepth,
                                             int[] budget, boolean includeFiles, int[] fileBudget) {
        List<FileDTO> result = new ArrayList<>();
        if (depth >= maxDepth) {
            return result;
        }
        try {
            List<FileResource> resources = service.listFiles(server, path);
            for (FileResource resource : resources) {
                if (isSamePath(resource.getPath(), path)) {
                    continue;
                }
                if (!resource.isDirectory()) {
                    // 文件只作为叶子节点, 且受每层文件数限制
                    if (!includeFiles || fileBudget[0] <= 0) {
                        continue;
                    }
                    fileBudget[0]--;
                    result.add(toDTO(resource, server.getId()));
                    continue;
                }
                if (budget[0] <= 0) {
                    break;
                }
                budget[0]--;
                FileDTO dto = toDTO(resource, server.getId());
                List<FileDTO> children = collectDirectories(
                        service, server, resource.getPath(), depth + 1, maxDepth,
                        budget, includeFiles, fileBudget);
                dto.setChildren(children);
                if (budget[0] <= 0 && !children.isEmpty()) {
                    dto.setTruncated(true);
                }
                result.add(dto);
            }
        } catch (Exception e) {
            // 单个目录不可读时跳过, 不影响其余分支
        }
        return result;
    }

    private void collectResources(FileProtocolService service, ServerConfig server, String path, Map<String, FileResource> allResources) {
        collectResources(service, server, path, allResources, 0);
    }
    
    public List<FileDTO> getAllFilesRecursive(Long serverId, String path) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);

        Map<String, FileResource> allResources = new HashMap<>();
        collectResources(service, server, path, allResources);

        return allResources.values().stream()
                .map(r -> toDTO(r, serverId))
                .collect(Collectors.toList());
    }

    /**
     * 流式导出整个目录(JSON 数组)。
     *
     * 旧做法是先把整棵树收进 List、再拼成一个超大 JSON 字符串,
     * 大目录要等全部扫完才吐出第一个字节, 很容易撞上 nginx 默认 60s 的读超时。
     *
     * 这里边遍历边写出: 先立即输出 '[' 并 flush(浏览器马上开始下载),
     * 之后每扫完一层目录再 flush 一次。只要单层目录的 WebDAV 耗时
     * 不超过网关超时, 导出就没有总时长限制, 内存里也不再保留整棵树。
     */
    public void exportDirectory(Long serverId, String path, OutputStream out) throws IOException {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        String baseUrl = server != null ? server.getUrl() : "";

        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        com.fasterxml.jackson.databind.SerializerProvider provider = mapper.getSerializerProviderInstance();

        JsonGenerator gen = mapper.getFactory().createGenerator(out);
        // 输出流由容器负责关闭, 这里不用自动关
        gen.disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
        Set<String> seen = new HashSet<>();
        gen.writeStartArray();
        gen.flush();
        streamResources(service, server, serverId, baseUrl, path, 0, seen, provider, gen);
        gen.writeEndArray();
        gen.flush();
    }

    private void streamResources(FileProtocolService service, ServerConfig server, Long serverId,
                                 String baseUrl, String path, int depth, Set<String> seen,
                                 com.fasterxml.jackson.databind.SerializerProvider provider,
                                 JsonGenerator gen) throws IOException {
        if (depth > MAX_RECURSION_DEPTH) {
            return;
        }
        List<FileResource> resources;
        try {
            resources = service.listFiles(server, path);
        } catch (Exception e) {
            // 与 collectResources 一致: 单层失败忽略, 继续导出其它分支
            return;
        }
        for (FileResource resource : resources) {
            if (isSamePath(resource.getPath(), path)) {
                continue;
            }
            if (!seen.add(resource.getPath())) {
                continue;
            }
            FileDTO dto = toDTO(resource, serverId);
            applyExportBaseUrl(dto, baseUrl);
            provider.defaultSerializeValue(dto, gen);
            if (resource.isDirectory()) {
                streamResources(service, server, serverId, baseUrl, resource.getPath(),
                        depth + 1, seen, provider, gen);
            }
        }
        // 每层目录结束 flush 一次, 网关能持续收到数据, 不会被判超时
        gen.flush();
    }

    private static void applyExportBaseUrl(FileDTO file, String baseUrl) {
        if (file.getPath() != null && baseUrl != null && !baseUrl.isEmpty()) {
            String filePath = file.getPath();
            if (filePath.startsWith("/")) {
                file.setFullPath(baseUrl + filePath);
            } else {
                file.setFullPath(baseUrl + "/" + filePath);
            }
        } else {
            file.setFullPath(file.getPath());
        }
    }
    
    /**
     * 列出目录下一层的原始资源(不过滤、不组装 DTO)。
     * 供批量扫描类功能(如重复文件检测)自己掌控遍历与预算。
     */
    public List<FileResource> listResources(Long serverId, String path) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        return service.listFiles(server, path != null ? path : "/");
    }

    private void updateMetadataFromResource(FileMetadata metadata, FileResource resource) {
        metadata.setName(resource.getName());
        metadata.setIsDirectory(resource.isDirectory());
        metadata.setSize(resource.getSize());
        metadata.setContentType(resource.getContentType());
        metadata.setLastModified(resource.getLastModified());
    }
    
    private FileMetadata createMetadataFromResource(Long serverId, FileResource resource) {
        FileMetadata metadata = new FileMetadata();
        metadata.setServerId(serverId);
        metadata.setPath(resource.getPath());
        metadata.setName(resource.getName());
        metadata.setIsDirectory(resource.isDirectory());
        metadata.setSize(resource.getSize());
        metadata.setContentType(resource.getContentType());
        metadata.setLastModified(resource.getLastModified());
        return metadata;
    }
    
    public FileMetadata getOrCreateMetadata(Long serverId, String path) {
        Optional<FileMetadata> existing = fileMetadataRepository.findByServerIdAndPath(serverId, path);
        if (existing.isPresent()) {
            return existing.get();
        }
        
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        FileResource resource = service.getFileInfo(server, path);
        
        if (resource == null) {
            FileMetadata metadata = new FileMetadata();
            metadata.setServerId(serverId);
            metadata.setPath(path);
            metadata.setName(getFileNameFromPath(path));
            metadata.setIsDirectory(false);
            return fileMetadataRepository.save(metadata);
        }
        
        FileMetadata metadata = new FileMetadata();
        metadata.setServerId(serverId);
        metadata.setPath(path);
        metadata.setName(resource.getName());
        metadata.setIsDirectory(resource.isDirectory());
        metadata.setSize(resource.getSize());
        metadata.setContentType(resource.getContentType());
        metadata.setLastModified(resource.getLastModified());
        
        return fileMetadataRepository.save(metadata);
    }
    
    private String getFileNameFromPath(String path) {
        if (path == null || path.isEmpty()) return "";
        String normalized = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        int lastSlash = normalized.lastIndexOf('/');
        return lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
    }
    
    @Transactional
    public void uploadFile(Long serverId, String path, String filename, InputStream data) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        String fullPath = path.endsWith("/") ? path + filename : path + "/" + filename;
        service.uploadFile(server, fullPath, data);
    }
    
    public InputStream downloadFile(Long serverId, String path) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        return service.downloadFile(server, path);
    }

    /**
     * 按区间下载, 用于支持 Range 的协议(WebDAV)。
     */
    public InputStream downloadFile(Long serverId, String path, Long start, Long end) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        return service.downloadFile(server, path, start, end);
    }

    /**
     * 获取文件大小(字节)。优先用本地元数据缓存, 缺失时回源查询。
     */
    public Long getFileSize(Long serverId, String path) {
        try {
            FileMetadata metadata = getOrCreateMetadata(serverId, path);
            return metadata.getSize();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 获取文件元数据(大小、修改时间等), 用于缓存键计算。
     */
    public FileMetadata getMetadata(Long serverId, String path) {
        return getOrCreateMetadata(serverId, path);
    }
    
    @Transactional
    public void renameFile(Long serverId, String oldPath, String newPath) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        service.move(server, oldPath, newPath);
    }
    
    @Transactional
    public void deleteFile(Long serverId, String path) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        service.delete(server, path);
    }
    
    @Transactional
    public void createFolder(Long serverId, String path) {
        ServerConfig server = getServer(serverId);
        FileProtocolService service = getProtocolService(server);
        service.createDirectory(server, path);
    }
    
    /**
     * 统一路径写法：补前导斜杠、合并重复斜杠、去掉末尾斜杠。
     * WebDAV 返回的「目录自身」路径通常带尾斜杠，而前端导航传进来的路径不带，
     * 直接字符串比较会让当前目录混进文件列表。
     */
    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) return "/";
        String s = path.trim().replace('\\', '/');
        if (!s.startsWith("/")) s = "/" + s;
        s = s.replaceAll("/{2,}", "/");
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static boolean isSamePath(String a, String b) {
        return normalizePath(a).equals(normalizePath(b));
    }

    private ServerConfig getServer(Long serverId) {
        ServerConfig server = serverConfigRepository.findById(serverId)
                .orElseThrow(() -> new RuntimeException("服务器不存在"));
        
        if (server.getPassword() != null) {
            String decrypted = passwordEncryptor.decrypt(server.getPassword());
            if (decrypted != null) {
                server.setPassword(decrypted);
            }
        }
        
        return server;
    }
    
    private FileDTO toDTO(FileResource resource, Long serverId) {
        FileDTO dto = new FileDTO();
        dto.setServerId(serverId);
        dto.setPath(resource.getPath());
        dto.setName(resource.getName());
        dto.setIsDirectory(resource.isDirectory());
        dto.setSize(resource.getSize());
        dto.setContentType(resource.getContentType());
        dto.setLastModified(resource.getLastModified());
        
        setFileType(dto);
        return dto;
    }
    
    private FileDTO toDTO(FileMetadata metadata) {
        FileDTO dto = new FileDTO();
        dto.setId(metadata.getId());
        dto.setServerId(metadata.getServerId());
        dto.setPath(metadata.getPath());
        dto.setName(metadata.getName());
        dto.setIsDirectory(metadata.getIsDirectory());
        dto.setSize(metadata.getSize());
        dto.setContentType(metadata.getContentType());
        dto.setLastModified(metadata.getLastModified());
        setFileType(dto);
        return dto;
    }
    
    private void setFileType(FileDTO dto) {
        if (Boolean.TRUE.equals(dto.getIsDirectory())) {
            dto.setFileType("folder");
            dto.setIcon("folder");
            dto.setColor("#FFA726");
            return;
        }
        
        String filename = dto.getName();
        if (filename == null) return;
        
        int lastDot = filename.lastIndexOf('.');
        if (lastDot > 0) {
            String ext = filename.substring(lastDot + 1).toLowerCase();
            Map<String, String> typeInfo = FILE_TYPE_MAP.getOrDefault(ext, 
                    Map.of("icon", "file", "color", "#95A5A6", "type", "other"));
            dto.setFileType(typeInfo.get("type"));
            dto.setIcon(typeInfo.get("icon"));
            dto.setColor(typeInfo.get("color"));
        }
    }
}