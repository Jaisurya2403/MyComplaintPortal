package com.mycomplaintportal.image.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class ImageStorageService {

    private static final Logger log = LoggerFactory.getLogger(ImageStorageService.class);
    private static final String CLOUDINARY_API_BASE = "https://api.cloudinary.com/v1_1";
    private static final String CLOUDINARY_DELIVERY_BASE = "https://res.cloudinary.com";

    @Value("${cloudinary.cloud-name:}")
    private String cloudName;

    @Value("${cloudinary.api-key:}")
    private String apiKey;

    @Value("${cloudinary.api-secret:}")
    private String apiSecret;

    @Value("${cloudinary.url:}")
    private String cloudinaryUrl;

    @Value("${cloudinary.upload-preset:}")
    private String uploadPreset;

    @Value("${cloudinary.folder:mcp}")
    private String folder;

    @Value("${app.image.public-url:http://localhost:9999}")
    private String publicBaseUrl;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    private final Path storageFolder = Paths.get("uploads").toAbsolutePath().normalize();

    public ImageStorageService() {
        try {
            Files.createDirectories(storageFolder);
            log.info("Local fallback storage directory initialized at: {}", storageFolder);
        } catch (Exception e) {
            log.error("Failed to initialize local fallback directory: {}", e.getMessage());
        }
    }

    @PostConstruct
    public void initCloudinary() {
        if (isBlank(cloudName) || isBlank(apiKey) || isBlank(apiSecret)) {
            parseCloudinaryUrl();
        }
        cloudName = trimToEmpty(cloudName);
        apiKey = trimToEmpty(apiKey);
        apiSecret = trimToEmpty(apiSecret);
        uploadPreset = trimToEmpty(uploadPreset);
        folder = trimToEmpty(folder);
        if (folder.startsWith("/")) {
            folder = folder.substring(1);
        }
        if (folder.endsWith("/")) {
            folder = folder.substring(0, folder.length() - 1);
        }

        if (isSignedCloudinaryConfigured()) {
            log.info("Cloudinary image storage initialized in SIGNED mode (cloudName='{}', folder='{}').", cloudName, folder);
        } else if (isUnsignedCloudinaryConfigured()) {
            log.info("Cloudinary image storage initialized in UNSIGNED mode (cloudName='{}', folder='{}', preset='{}').", cloudName, folder, uploadPreset);
        } else {
            log.warn("Cloudinary is NOT configured yet. Set CLOUDINARY_CLOUD_NAME, CLOUDINARY_API_KEY, and CLOUDINARY_API_SECRET (or CLOUDINARY_URL). Using temporary local disk fallback until configured.");
        }
    }

    private void parseCloudinaryUrl() {
        if (isBlank(cloudinaryUrl)) {
            return;
        }
        try {
            URI uri = URI.create(cloudinaryUrl.trim());
            if (!"cloudinary".equalsIgnoreCase(uri.getScheme())) {
                log.warn("Invalid CLOUDINARY_URL scheme '{}'. Expected 'cloudinary://'.", uri.getScheme());
                return;
            }
            if (isBlank(cloudName) && uri.getHost() != null) {
                cloudName = uri.getHost();
            }
            String userInfo = uri.getRawUserInfo();
            if (userInfo != null && userInfo.contains(":")) {
                int idx = userInfo.indexOf(':');
                String parsedKey = URLDecoder.decode(userInfo.substring(0, idx), StandardCharsets.UTF_8);
                String parsedSecret = URLDecoder.decode(userInfo.substring(idx + 1), StandardCharsets.UTF_8);
                if (isBlank(apiKey)) {
                    apiKey = parsedKey;
                }
                if (isBlank(apiSecret)) {
                    apiSecret = parsedSecret;
                }
            }
        } catch (Exception e) {
            log.error("Failed to parse CLOUDINARY_URL: {}", e.getMessage());
        }
    }

    public boolean isSignedCloudinaryConfigured() {
        return !isBlank(cloudName) && !isBlank(apiKey) && !isBlank(apiSecret);
    }

    public boolean isUnsignedCloudinaryConfigured() {
        return !isBlank(cloudName) && !isBlank(uploadPreset);
    }

    public boolean isCloudinaryConfigured() {
        return isSignedCloudinaryConfigured() || isUnsignedCloudinaryConfigured();
    }

    public Map<String, Object> getHealthStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("status", "UP");
        status.put("storage", isCloudinaryConfigured() ? "cloudinary" : "local");
        status.put("configured", isCloudinaryConfigured());
        status.put("mode", isSignedCloudinaryConfigured() ? "signed" : (isUnsignedCloudinaryConfigured() ? "unsigned" : "local-fallback"));
        if (!isBlank(cloudName)) {
            status.put("cloudName", cloudName);
        }
        if (!isBlank(folder)) {
            status.put("folder", folder);
        }
        return status;
    }

    public Map<String, String> storeImage(MultipartFile file) throws IOException {
        String originalFileName = sanitizeFileName(file.getOriginalFilename());
        String contentType = resolveContentType(file.getContentType(), originalFileName);

        if (isCloudinaryConfigured()) {
            return uploadToCloudinary(file, originalFileName, contentType);
        }

        log.warn("Cloudinary credentials missing; saving '{}' to temporary local disk storage.", originalFileName);
        String localId = saveToDisk(file, originalFileName);
        String cleanBase = cleanTrailingSlash(publicBaseUrl, "http://localhost:9999");
        String streamUrl = cleanBase.endsWith("/api/images")
                ? cleanBase + "/" + localId
                : cleanBase + "/api/images/" + localId;

        Map<String, String> response = new LinkedHashMap<>();
        response.put("imageId", localId);
        response.put("fileName", originalFileName);
        response.put("contentType", contentType);
        response.put("imageUrl", streamUrl);
        response.put("storage", "local");
        response.put("message", "Image uploaded to local fallback storage (configure Cloudinary env vars for permanent cloud storage).");
        return response;
    }

    private Map<String, String> uploadToCloudinary(MultipartFile file, String originalFileName, String contentType) throws IOException {
        byte[] fileBytes = file.getBytes();
        String shortId = generateShortId();
        String endpoint = CLOUDINARY_API_BASE + "/" + URLEncoder.encode(cloudName, StandardCharsets.UTF_8) + "/image/upload";
        String boundary = "----MCPBoundary" + UUID.randomUUID().toString().replace("-", "");

        Map<String, String> formFields = new LinkedHashMap<>();
        if (isSignedCloudinaryConfigured()) {
            String timestamp = String.valueOf(Instant.now().getEpochSecond());
            TreeMap<String, String> paramsToSign = new TreeMap<>();
            if (!isBlank(folder)) {
                paramsToSign.put("folder", folder);
            }
            paramsToSign.put("public_id", shortId);
            paramsToSign.put("timestamp", timestamp);

            String signature = generateSignature(paramsToSign, apiSecret);

            formFields.put("api_key", apiKey);
            formFields.put("timestamp", timestamp);
            formFields.put("public_id", shortId);
            if (!isBlank(folder)) {
                formFields.put("folder", folder);
            }
            formFields.put("signature", signature);
        } else {
            formFields.put("upload_preset", uploadPreset);
            formFields.put("public_id", shortId);
            if (!isBlank(folder)) {
                formFields.put("folder", folder);
            }
        }

        byte[] multipartBody = buildMultipartBody(boundary, formFields, "file", originalFileName, contentType, fileBytes);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody))
                .build();

        try {
            HttpResponse<String> httpResponse = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int statusCode = httpResponse.statusCode();
            String responseBody = httpResponse.body();

            if (statusCode < 200 || statusCode >= 300) {
                String errorMessage = extractCloudinaryError(responseBody);
                log.error("Cloudinary upload failed (HTTP {}): {}", statusCode, errorMessage);
                throw new IOException("Cloudinary upload failed (HTTP " + statusCode + "): " + errorMessage);
            }

            JsonNode json = objectMapper.readTree(responseBody);
            String secureUrl = json.path("secure_url").asText("");
            String publicId = json.path("public_id").asText(isBlank(folder) ? shortId : folder + "/" + shortId);
            if (isBlank(secureUrl)) {
                throw new IOException("Cloudinary upload succeeded but did not return secure_url.");
            }

            log.info("Image uploaded successfully to Cloudinary: publicId='{}', url='{}'", publicId, secureUrl);

            Map<String, String> response = new LinkedHashMap<>();
            // Returning secure_url as both imageId and imageUrl ensures instant CDN delivery
            // across existing frontend and email flows without hitting backend cold starts.
            response.put("imageId", secureUrl);
            response.put("publicId", publicId);
            response.put("fileName", originalFileName);
            response.put("contentType", contentType);
            response.put("imageUrl", secureUrl);
            response.put("storage", "cloudinary");
            response.put("message", "Image uploaded successfully to Cloudinary.");
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Cloudinary upload interrupted", e);
        }
    }

    public boolean deleteImage(String imageIdOrUrl) {
        if (isBlank(imageIdOrUrl)) {
            return false;
        }
        String trimmed = imageIdOrUrl.trim();

        if (trimmed.startsWith("img-") && !trimmed.contains("/")) {
            return deleteLocalResource(trimmed);
        }

        if (!isSignedCloudinaryConfigured()) {
            log.warn("Cannot delete Cloudinary image '{}' because signed credentials are not configured.", trimmed);
            return false;
        }

        String publicId = extractCloudinaryPublicId(trimmed);
        if (isBlank(publicId)) {
            return false;
        }

        try {
            String timestamp = String.valueOf(Instant.now().getEpochSecond());
            TreeMap<String, String> paramsToSign = new TreeMap<>();
            paramsToSign.put("public_id", publicId);
            paramsToSign.put("timestamp", timestamp);
            String signature = generateSignature(paramsToSign, apiSecret);

            String formBody = "public_id=" + urlEncode(publicId)
                    + "&timestamp=" + urlEncode(timestamp)
                    + "&api_key=" + urlEncode(apiKey)
                    + "&signature=" + urlEncode(signature);

            String endpoint = CLOUDINARY_API_BASE + "/" + URLEncoder.encode(cloudName, StandardCharsets.UTF_8) + "/image/destroy";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonNode json = objectMapper.readTree(response.body());
                String result = json.path("result").asText("");
                log.info("Cloudinary destroy for '{}' returned: {}", publicId, result);
                return "ok".equalsIgnoreCase(result) || "not found".equalsIgnoreCase(result);
            }
            log.warn("Cloudinary destroy failed for '{}' (HTTP {}): {}", publicId, response.statusCode(), response.body());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Cloudinary destroy interrupted for '{}'", publicId);
            return false;
        } catch (Exception e) {
            log.error("Cloudinary destroy exception for '{}': {}", publicId, e.getMessage());
            return false;
        }
    }

    public Resource getImageResource(String imageId) {
        if (isBlank(imageId)) {
            throw new IllegalArgumentException("Image ID is required");
        }
        Resource localResource = findLocalResource(imageId);
        if (localResource != null) {
            return localResource;
        }
        throw new IllegalArgumentException("Image file not found with ID: " + imageId);
    }

    public String getCloudinaryRedirectUrl(String imageId) {
        if (!isCloudinaryConfigured() || isBlank(imageId)) {
            return null;
        }
        String cleanId = imageId.trim();
        if (cleanId.startsWith("http://") || cleanId.startsWith("https://")) {
            return null;
        }
        // Restrict to safe Cloudinary public_id characters to prevent redirect injection
        if (!cleanId.matches("[A-Za-z0-9_./-]+") || cleanId.contains("..")) {
            return null;
        }
        String fullPath = (!isBlank(folder) && !cleanId.startsWith(folder + "/"))
                ? folder + "/" + cleanId
                : cleanId;
        return CLOUDINARY_DELIVERY_BASE + "/" + cloudName + "/image/upload/" + fullPath;
    }

    public String resolveMediaType(String filename) {
        if (filename == null) {
            return "image/jpeg";
        }
        String lower = filename.toLowerCase();
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    private String saveToDisk(MultipartFile file, String originalFileName) throws IOException {
        String uniqueId = generateShortId();
        String extension = getExtension(originalFileName);
        String targetFilename = uniqueId + extension;
        Path targetPath = storageFolder.resolve(targetFilename);
        Files.copy(file.getInputStream(), targetPath, StandardCopyOption.REPLACE_EXISTING);
        log.info("Image saved to local disk storage: {}", targetPath);
        return uniqueId;
    }

    private Resource findLocalResource(String imageId) {
        File directory = storageFolder.toFile();
        if (!directory.exists() || !directory.isDirectory()) {
            return null;
        }
        File[] matches = directory.listFiles((dir, name) -> name.startsWith(imageId));
        if (matches != null && matches.length > 0) {
            return new FileSystemResource(matches[0]);
        }
        return null;
    }

    private boolean deleteLocalResource(String imageId) {
        File directory = storageFolder.toFile();
        if (!directory.exists() || !directory.isDirectory()) {
            return false;
        }
        File[] matches = directory.listFiles((dir, name) -> name.startsWith(imageId));
        if (matches == null || matches.length == 0) {
            return false;
        }
        boolean deletedAny = false;
        for (File match : matches) {
            if (match.delete()) {
                deletedAny = true;
            }
        }
        return deletedAny;
    }

    private String extractCloudinaryPublicId(String imageIdOrUrl) {
        if (!imageIdOrUrl.contains("/upload/")) {
            return imageIdOrUrl;
        }
        int uploadIdx = imageIdOrUrl.indexOf("/upload/");
        String afterUpload = imageIdOrUrl.substring(uploadIdx + "/upload/".length());
        int queryIdx = afterUpload.indexOf('?');
        if (queryIdx >= 0) {
            afterUpload = afterUpload.substring(0, queryIdx);
        }
        // Strip optional version prefix like v1735000000/
        if (afterUpload.matches("^v\\d+/.+")) {
            afterUpload = afterUpload.substring(afterUpload.indexOf('/') + 1);
        }
        // Strip file extension
        int dotIdx = afterUpload.lastIndexOf('.');
        int slashIdx = afterUpload.lastIndexOf('/');
        if (dotIdx > slashIdx) {
            afterUpload = afterUpload.substring(0, dotIdx);
        }
        return afterUpload;
    }

    private String generateSignature(TreeMap<String, String> sortedParams, String secret) {
        StringBuilder toSign = new StringBuilder();
        for (Map.Entry<String, String> entry : sortedParams.entrySet()) {
            if (!isBlank(entry.getValue())) {
                if (toSign.length() > 0) {
                    toSign.append('&');
                }
                toSign.append(entry.getKey()).append('=').append(entry.getValue());
            }
        }
        toSign.append(secret);

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(toSign.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 algorithm unavailable", e);
        }
    }

    private byte[] buildMultipartBody(
            String boundary,
            Map<String, String> fields,
            String fileFieldName,
            String filename,
            String contentType,
            byte[] fileBytes
    ) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String lineBreak = "\r\n";

        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (isBlank(entry.getValue())) continue;
            String partHeader = "--" + boundary + lineBreak
                    + "Content-Disposition: form-data; name=\"" + entry.getKey() + "\"" + lineBreak
                    + lineBreak
                    + entry.getValue() + lineBreak;
            out.write(partHeader.getBytes(StandardCharsets.UTF_8));
        }

        String fileHeader = "--" + boundary + lineBreak
                + "Content-Disposition: form-data; name=\"" + fileFieldName + "\"; filename=\"" + filename + "\"" + lineBreak
                + "Content-Type: " + contentType + lineBreak
                + lineBreak;
        out.write(fileHeader.getBytes(StandardCharsets.UTF_8));
        out.write(fileBytes);
        out.write(lineBreak.getBytes(StandardCharsets.UTF_8));
        out.write(("--" + boundary + "--" + lineBreak).getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private String extractCloudinaryError(String responseBody) {
        if (isBlank(responseBody)) {
            return "Empty error response from Cloudinary";
        }
        try {
            JsonNode json = objectMapper.readTree(responseBody);
            String msg = json.path("error").path("message").asText("");
            if (!isBlank(msg)) {
                return msg;
            }
        } catch (Exception ignored) {
            // Fall through to raw response body
        }
        return responseBody;
    }

    private String generateShortId() {
        return "img-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private String sanitizeFileName(String originalFilename) {
        if (isBlank(originalFilename)) {
            return "evidence.jpg";
        }
        String base = originalFilename.replace("\\", "/");
        if (base.contains("/")) {
            base = base.substring(base.lastIndexOf('/') + 1);
        }
        base = base.replaceAll("[\"\\r\\n]", "_").trim();
        return base.isEmpty() ? "evidence.jpg" : base;
    }

    private String resolveContentType(String contentType, String filename) {
        if (!isBlank(contentType) && contentType.contains("/")) {
            return contentType.trim();
        }
        return resolveMediaType(filename);
    }

    private String getExtension(String originalFilename) {
        if (!isBlank(originalFilename) && originalFilename.contains(".")) {
            String ext = originalFilename.substring(originalFilename.lastIndexOf(".")).toLowerCase();
            if (ext.matches("^\\.[a-z0-9]{2,5}$")) {
                return ext;
            }
        }
        return ".jpg";
    }

    private String cleanTrailingSlash(String url, String fallback) {
        String value = isBlank(url) ? fallback : url.trim();
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
