package com.mycomplaintportal.image.controller;

import com.mycomplaintportal.image.service.ImageStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/images")
public class ImageStorageController {

    private static final Logger log = LoggerFactory.getLogger(ImageStorageController.class);

    private final ImageStorageService imageStorageService;

    public ImageStorageController(ImageStorageService imageStorageService) {
        this.imageStorageService = imageStorageService;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        return ResponseEntity.ok(imageStorageService.getHealthStatus());
    }

    @PostMapping("/upload")
    public ResponseEntity<Map<String, String>> uploadImage(@RequestParam("file") MultipartFile file) {
        try {
            if (file == null || file.isEmpty()) {
                Map<String, String> err = new HashMap<>();
                err.put("error", "Multipart file is empty");
                return ResponseEntity.badRequest().body(err);
            }
            return ResponseEntity.ok(imageStorageService.storeImage(file));
        } catch (Exception e) {
            log.error("Image upload exception: ", e);
            Map<String, String> err = new HashMap<>();
            err.put("error", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(err);
        }
    }

    @GetMapping("/{imageId}")
    public ResponseEntity<?> getImage(@PathVariable("imageId") String imageId) {
        try {
            Resource resource = imageStorageService.getImageResource(imageId);
            String mediaType = imageStorageService.resolveMediaType(resource.getFilename());
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(mediaType))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + resource.getFilename() + "\"")
                    .body(new InputStreamResource(resource.getInputStream()));
        } catch (IllegalArgumentException notFoundLocal) {
            String redirectUrl = imageStorageService.getCloudinaryRedirectUrl(imageId);
            if (redirectUrl != null) {
                return ResponseEntity.status(HttpStatus.FOUND)
                        .location(URI.create(redirectUrl))
                        .build();
            }
            log.warn("Image not found for ID {}: {}", imageId, notFoundLocal.getMessage());
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Image not found: " + imageId);
        } catch (Exception e) {
            log.error("Error retrieving image {}: ", imageId, e);
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Image not found: " + e.getMessage());
        }
    }

    @DeleteMapping("/{imageId}")
    public ResponseEntity<Map<String, Object>> deleteImage(@PathVariable("imageId") String imageId) {
        boolean deleted = imageStorageService.deleteImage(imageId);
        Map<String, Object> result = new HashMap<>();
        result.put("success", deleted);
        result.put("imageId", imageId);
        return ResponseEntity.ok(result);
    }

    @DeleteMapping
    public ResponseEntity<Map<String, Object>> deleteImageByUrl(@RequestParam("url") String url) {
        boolean deleted = imageStorageService.deleteImage(url);
        Map<String, Object> result = new HashMap<>();
        result.put("success", deleted);
        result.put("url", url);
        return ResponseEntity.ok(result);
    }
}
