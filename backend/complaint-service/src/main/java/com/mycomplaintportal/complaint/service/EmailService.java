package com.mycomplaintportal.complaint.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

@Service
public class EmailService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EmailService.class);
    private static final String BREVO_API_URL = "https://api.brevo.com/v3/smtp/email";

    private final JavaMailSender mailSender;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Value("${brevo.api.key:}")
    private String brevoApiKey;

    @Value("${brevo.sender.email:${spring.mail.username:alonewarrior123456@gmail.com}}")
    private String senderEmail;

    @Value("${brevo.sender.name:MyComplaintPortal}")
    private String senderName;

    @Value("${app.frontend.url:https://my-complaint-portal.vercel.app}")
    private String frontendUrl;

    @Value("${image.service.url:http://localhost:8087/api/images}")
    private String imageServiceUrl;

    @Autowired
    public EmailService(JavaMailSender mailSender) {
        this.mailSender = mailSender;
    }

    private boolean isBrevoConfigured() {
        return brevoApiKey != null && !brevoApiKey.isBlank();
    }

    private String cleanUrl(String url, String fallback) {
        String value = (url == null || url.isBlank()) ? fallback : url.trim();
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private String resolveImageServiceBaseUrl() {
        String base = cleanUrl(imageServiceUrl, "http://localhost:8087/api/images");
        if (base.endsWith("/api/images")) {
            return base;
        }
        if (base.endsWith("/api")) {
            return base + "/images";
        }
        return base + "/api/images";
    }

    private boolean sendViaBrevo(String toEmail, String subject, String htmlContent, List<InlineImageData> attachments) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sender", Map.of(
                    "name", (senderName != null && !senderName.isBlank()) ? senderName : "MyComplaintPortal",
                    "email", senderEmail.trim()
            ));
            payload.put("to", List.of(Map.of("email", toEmail.trim())));
            payload.put("subject", subject);
            payload.put("htmlContent", htmlContent);

            if (attachments != null && !attachments.isEmpty()) {
                List<Map<String, String>> attachmentList = new ArrayList<>();
                for (int i = 0; i < attachments.size(); i++) {
                    InlineImageData data = attachments.get(i);
                    String ext = data.contentType.contains("png") ? ".png" : ".jpg";
                    attachmentList.add(Map.of(
                            "name", "photo_evidence_" + (i + 1) + ext,
                            "content", Base64.getEncoder().encodeToString(data.bytes)
                    ));
                }
                payload.put("attachment", attachmentList);
            }

            String jsonBody = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(BREVO_API_URL))
                    .timeout(Duration.ofSeconds(15))
                    .header("api-key", brevoApiKey.trim())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                log.info("Email sent successfully via Brevo HTTPS API to {} (status {})", toEmail, response.statusCode());
                return true;
            }
            log.error("Brevo API returned HTTP {} for {}: {}", response.statusCode(), toEmail, response.body());
            return false;
        } catch (Exception e) {
            log.error("Failed to send email via Brevo HTTPS API to {}: {}", toEmail, e.getMessage());
            return false;
        }
    }

    private boolean sendViaSmtp(String toEmail, String subject, String htmlContent, List<InlineImageData> inlineImages) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(
                    message,
                    (inlineImages != null && !inlineImages.isEmpty()) ? MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED : MimeMessageHelper.MULTIPART_MODE_MIXED,
                    "UTF-8"
            );
            helper.setFrom(senderEmail.trim());
            helper.setTo(toEmail.trim());
            helper.setSubject(subject);
            helper.setText(htmlContent, true);

            if (inlineImages != null) {
                for (int i = 0; i < inlineImages.size(); i++) {
                    InlineImageData data = inlineImages.get(i);
                    helper.addInline("evidence_" + i, new ByteArrayResource(data.bytes), data.contentType);
                    String ext = data.contentType.contains("png") ? ".png" : ".jpg";
                    helper.addAttachment("photo_evidence_" + (i + 1) + ext, new ByteArrayResource(data.bytes), data.contentType);
                }
            }

            mailSender.send(message);
            log.info("Email sent successfully via SMTP JavaMailSender to: {}", toEmail);
            return true;
        } catch (Exception e) {
            log.error("SMTP Exception sending email to {}: {}", toEmail, e.getMessage());
            return false;
        }
    }

    private boolean dispatchEmail(String toEmail, String subject, String htmlContent, List<InlineImageData> attachments) {
        if (isBrevoConfigured()) {
            return sendViaBrevo(toEmail, subject, htmlContent, attachments);
        }
        log.warn("BREVO_API_KEY is not set; attempting SMTP fallback to {}. Note: Render Free Tier blocks outbound SMTP ports 25/465/587.", toEmail);
        return sendViaSmtp(toEmail, subject, htmlContent, attachments);
    }

    private static class InlineImageData {
        byte[] bytes;
        String contentType;

        public InlineImageData(byte[] bytes, String contentType) {
            this.bytes = bytes;
            this.contentType = contentType;
        }
    }

    private InlineImageData fetchImageData(String imgId) {
        try {
            if (imgId == null || imgId.trim().isEmpty()) return null;

            if (imgId.startsWith("data:image")) {
                int commaIdx = imgId.indexOf(",");
                if (commaIdx != -1) {
                    String header = imgId.substring(0, commaIdx);
                    String base64Data = imgId.substring(commaIdx + 1);
                    String mimeType = "image/jpeg";
                    if (header.contains("image/png")) mimeType = "image/png";
                    else if (header.contains("image/gif")) mimeType = "image/gif";
                    else if (header.contains("image/webp")) mimeType = "image/webp";

                    byte[] decoded = Base64.getDecoder().decode(base64Data);
                    return new InlineImageData(decoded, mimeType);
                }
            }

            String cleanId = imgId;
            if (cleanId.contains("/api/images/")) {
                cleanId = cleanId.substring(cleanId.lastIndexOf("/") + 1);
            }

            String baseImgUrl = resolveImageServiceBaseUrl();
            String fetchUrl = cleanId.startsWith("http") ? cleanId : baseImgUrl + "/" + cleanId;
            HttpURLConnection conn = (HttpURLConnection) new URL(fetchUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);

            if (conn.getResponseCode() == 200) {
                String contentType = conn.getContentType();
                if (contentType == null || !contentType.contains("image")) contentType = "image/jpeg";
                try (InputStream is = conn.getInputStream()) {
                    byte[] bytes = is.readAllBytes();
                    return new InlineImageData(bytes, contentType);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to fetch image inline attachment for {}: {}", imgId, e.getMessage());
        }
        return null;
    }

    public void sendOfficerNotificationEmail(String officerEmail, String complaintId, String title, String description, String location, String pincode, String deptName, String trackingToken, List<String> attachmentImageIds) {
        CompletableFuture.runAsync(() -> {
            String targetEmail = (officerEmail != null && officerEmail.contains("@") && !officerEmail.equalsIgnoreCase(senderEmail))
                    ? officerEmail.trim()
                    : "b.karthikeyan10000@gmail.com";
            String baseFrontend = cleanUrl(frontendUrl, "https://my-complaint-portal.vercel.app");
            String trackingLink = baseFrontend + "/track/" + (trackingToken != null ? trackingToken : complaintId);

            try {
                List<InlineImageData> inlineImages = new ArrayList<>();
                if (attachmentImageIds != null && !attachmentImageIds.isEmpty()) {
                    for (String imgId : attachmentImageIds) {
                        InlineImageData data = fetchImageData(imgId);
                        if (data != null && data.bytes != null && data.bytes.length > 0) {
                            inlineImages.add(data);
                        }
                    }
                }

                String subject = "🚨 New Grievance Assigned: #" + complaintId + " - " + title;
                StringBuilder imgHtml = new StringBuilder();
                String baseImgUrl = resolveImageServiceBaseUrl();
                boolean hasPublicImageBase = !baseImgUrl.contains("localhost");
                boolean hasDirectHttpsImage = attachmentImageIds != null && attachmentImageIds.stream()
                        .anyMatch(id -> id != null && id.trim().startsWith("https://"));
                if (isBrevoConfigured() && (hasPublicImageBase || hasDirectHttpsImage) && attachmentImageIds != null && !attachmentImageIds.isEmpty()) {
                    imgHtml.append("<div style='background: #ffffff; padding: 20px; border-radius: 12px; border: 1px solid #cbd5e1; margin-bottom: 20px;'>");
                    imgHtml.append("<h3 style='margin: 0 0 12px 0; font-size: 15px; color: #1e293b;'>📷 Attached Photo Evidence (")
                            .append(attachmentImageIds.size()).append(" Image").append(attachmentImageIds.size() > 1 ? "s" : "").append("):</h3>");
                    for (int i = 0; i < attachmentImageIds.size(); i++) {
                        String rawId = attachmentImageIds.get(i);
                        if (rawId == null || rawId.isBlank() || rawId.startsWith("data:")) continue;
                        String cleanId = rawId.contains("/api/images/") ? rawId.substring(rawId.lastIndexOf("/") + 1) : rawId.trim();
                        String imgUrl = cleanId.startsWith("http") ? cleanId : baseImgUrl + "/" + cleanId;
                        imgHtml.append("<div style='text-align: center; background: #f1f5f9; padding: 8px; border-radius: 8px; margin-bottom: 10px;'>");
                        imgHtml.append("<img src=\"").append(imgUrl).append("\" style=\"max-width: 100%; max-height: 400px; border-radius: 6px; border: 1px solid #cbd5e1; display: inline-block;\" alt=\"Evidence ").append(i + 1).append("\" />");
                        imgHtml.append("</div>");
                    }
                    if (!inlineImages.isEmpty()) {
                        imgHtml.append("<p style='margin: 4px 0 0 0; font-size: 12px; color: #64748b;'>Copies are also attached to this email.</p>");
                    }
                    imgHtml.append("</div>");
                } else if (!inlineImages.isEmpty()) {
                    imgHtml.append("<div style='background: #ffffff; padding: 20px; border-radius: 12px; border: 1px solid #cbd5e1; margin-bottom: 20px;'>");
                    imgHtml.append("<h3 style='margin: 0 0 12px 0; font-size: 15px; color: #1e293b;'>📷 Attached Photo Evidence (")
                            .append(inlineImages.size()).append(" Image").append(inlineImages.size() > 1 ? "s" : "").append("):</h3>");
                    if (!isBrevoConfigured()) {
                        imgHtml.append("<div style='display: flex; flex-direction: column; gap: 12px;'>");
                        for (int i = 0; i < inlineImages.size(); i++) {
                            imgHtml.append("<div style='text-align: center; background: #f1f5f9; padding: 8px; border-radius: 8px;'>");
                            imgHtml.append("<img src='cid:evidence_").append(i).append("' style='max-width: 100%; max-height: 400px; border-radius: 6px; border: 1px solid #cbd5e1; display: inline-block;' alt='Evidence ").append(i + 1).append("' />");
                            imgHtml.append("</div>");
                        }
                        imgHtml.append("</div>");
                    } else {
                        imgHtml.append("<p style='margin: 0; font-size: 13px; color: #475569;'>Please see the attached evidence image files on this email.</p>");
                    }
                    imgHtml.append("</div>");
                }

                String htmlBody = "<div style='font-family: Arial, sans-serif; padding: 24px; background-color: #f8fafc; border-radius: 16px; border: 1px solid #e2e8f0; max-width: 600px; margin: 0 auto;'>" +
                        "<div style='background: linear-gradient(135deg, #1e293b, #0f172a); padding: 16px 24px; border-radius: 12px; color: #ffffff; text-align: center; margin-bottom: 20px;'>" +
                        "<h2 style='margin: 0; font-size: 20px;'>🚨 New Civic Grievance Assignment</h2>" +
                        "<span style='font-size: 12px; color: #94a3b8;'>MyComplaintPortal Department Alert</span>" +
                        "</div>" +

                        "<div style='background: #ffffff; padding: 20px; border-radius: 12px; border: 1px solid #cbd5e1; margin-bottom: 20px;'>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Complaint ID:</strong> <span style='color: #2563eb; font-weight: bold;'>" + complaintId + "</span></p>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Title:</strong> " + title + "</p>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Assigned Department:</strong> " + deptName + "</p>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Location / Pincode:</strong> " + location + " (Pincode: " + pincode + ")</p>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Issue Description:</strong></p>" +
                        "<blockquote style='margin: 8px 0; padding: 12px; background: #f1f5f9; border-left: 4px solid #2563eb; font-style: italic; color: #334155;'>" + description + "</blockquote>" +
                        "</div>" +

                        imgHtml.toString() +

                        "<div style='text-align: center; margin-top: 24px; margin-bottom: 12px;'>" +
                        "<a href='" + trackingLink + "' style='background-color: #2563eb; color: #ffffff; padding: 14px 28px; font-weight: bold; text-decoration: none; border-radius: 30px; display: inline-block; box-shadow: 0 4px 12px rgba(37,99,235,0.3);'>Inspect Grievance & Track Status</a>" +
                        "</div>" +
                        "<p style='font-size: 12px; text-align: center; color: #475569; margin: 12px 0 4px 0;'>Officer Direct Access Link (if button times out, open or copy this direct URL):</p>" +
                        "<p style='font-size: 12px; text-align: center; color: #2563eb; margin: 0; word-break: break-all;'>" + trackingLink + "</p>" +
                        "</div>";

                dispatchEmail(targetEmail, subject, htmlBody, inlineImages);
            } catch (Exception e) {
                log.error("Exception sending officer notification email to {}: {}", targetEmail, e.getMessage());
            }
        });
    }

    public void sendCitizenProblemSolvedEmail(String citizenEmail, String complaintId, String title, String officerNotes) {
        CompletableFuture.runAsync(() -> {
            String targetEmail = (citizenEmail != null && citizenEmail.contains("@"))
                    ? citizenEmail.trim()
                    : "717824p120@kce.ac.in";
            String subject = "🎉 Problem Solved: Grievance #" + complaintId + " Resolved";
            String htmlBody = "<div style='font-family: Arial, sans-serif; padding: 24px; background-color: #f8fafc; border-radius: 16px; border: 1px solid #e2e8f0; max-width: 600px; margin: 0 auto;'>" +
                    "<div style='background: linear-gradient(135deg, #059669, #047857); padding: 16px 24px; border-radius: 12px; color: #ffffff; text-align: center; margin-bottom: 20px;'>" +
                    "<h2 style='margin: 0; font-size: 20px;'>🎉 Grievance Resolved & Verified</h2>" +
                    "<span style='font-size: 12px; color: #a7f3d0;'>MyComplaintPortal Resolution Notification</span>" +
                    "</div>" +

                    "<p style='color: #334155;'>Your reported issue <strong>#" + complaintId + " (" + title + ")</strong> has been successfully fixed by the department officer.</p>" +
                    "<p><strong>Officer Resolution Notes:</strong> " + (officerNotes != null ? officerNotes : "Issue resolved and verified on-site.") + "</p>" +
                    "<p style='color: #64748b; font-size: 13px; margin-top: 20px;'>Thank you for making our city better!</p>" +
                    "</div>";

            dispatchEmail(targetEmail, subject, htmlBody, null);
        });
    }

    public void sendReportAlertToAdmins(List<String> adminEmails, String complaintId, String reportDate, String reportReason, String postLink, String postOwnerEmail) {
        CompletableFuture.runAsync(() -> {
            try {
                List<String> validEmails = new ArrayList<>();
                if (adminEmails != null) {
                    for (String e : adminEmails) {
                        if (e != null && e.contains("@") && validEmails.stream().noneMatch(existing -> existing.equalsIgnoreCase(e.trim()))) {
                            validEmails.add(e.trim());
                        }
                    }
                }
                if (validEmails.stream().noneMatch(e -> e.equalsIgnoreCase("jaisurya7482@gmail.com"))) {
                    validEmails.add("jaisurya7482@gmail.com");
                }
                if (validEmails.stream().noneMatch(e -> e.equalsIgnoreCase("b.karthikeyan10000@gmail.com"))) {
                    validEmails.add("b.karthikeyan10000@gmail.com");
                }

                String baseFrontend = cleanUrl(frontendUrl, "https://my-complaint-portal.vercel.app");
                String cleanComplaintId = complaintId != null ? complaintId : "UNKNOWN";
                String cleanDate = reportDate != null ? reportDate : java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy hh:mm a 'IST'"));
                String cleanReason = (reportReason != null && !reportReason.isBlank()) ? reportReason : "Inappropriate content or inaccurate details reported by citizen.";
                String cleanOwnerEmail = (postOwnerEmail != null && postOwnerEmail.contains("@")) ? postOwnerEmail : "Anonymous Citizen";
                String cleanLink = (postLink != null && !postLink.isBlank()) ? postLink : baseFrontend + "/posts/" + cleanComplaintId;
                String subject = "🚨 REPORT ALERT: Post #" + cleanComplaintId + " Flagged by Citizen";

                String htmlBody = "<div style='font-family: Arial, sans-serif; padding: 24px; background-color: #f8fafc; border-radius: 16px; border: 1px solid #e2e8f0; max-width: 600px; margin: 0 auto;'>" +
                        "<div style='background: linear-gradient(135deg, #dc2626, #991b1b); padding: 16px 24px; border-radius: 12px; color: #ffffff; text-align: center; margin-bottom: 20px;'>" +
                        "<h2 style='margin: 0; font-size: 20px;'>🚨 Post Flagged & Reported</h2>" +
                        "<span style='font-size: 12px; color: #fecaca;'>MyComplaintPortal Admin Security Alert</span>" +
                        "</div>" +

                        "<div style='background: #ffffff; padding: 20px; border-radius: 12px; border: 1px solid #cbd5e1; margin-bottom: 20px;'>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Complaint ID:</strong> <span style='color: #dc2626; font-weight: bold;'>" + cleanComplaintId + "</span></p>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Date of Report:</strong> " + cleanDate + "</p>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Post Owner's Email:</strong> <a href='mailto:" + cleanOwnerEmail + "' style='color: #2563eb; font-weight: bold;'>" + cleanOwnerEmail + "</a></p>" +
                        "<p style='margin: 0 0 10px 0;'><strong>Report Description / Reason:</strong></p>" +
                        "<blockquote style='margin: 8px 0; padding: 12px; background: #fef2f2; border-left: 4px solid #dc2626; font-style: italic; color: #7f1d1d;'>" + cleanReason + "</blockquote>" +
                        "</div>" +

                        "<div style='text-align: center; margin-top: 24px; margin-bottom: 12px;'>" +
                        "<a href='" + cleanLink + "' style='background-color: #dc2626; color: #ffffff; padding: 14px 28px; font-weight: bold; text-decoration: none; border-radius: 30px; display: inline-block; box-shadow: 0 4px 12px rgba(220,38,38,0.3);'>View Reported Post Link</a>" +
                        "</div>" +
                        "<p style='font-size: 12px; text-align: center; color: #475569; margin: 12px 0 4px 0;'>Direct Post URL (if button times out, open or copy this direct URL):</p>" +
                        "<p style='font-size: 12px; text-align: center; color: #dc2626; margin: 0; word-break: break-all;'>" + cleanLink + "</p>" +
                        "</div>";

                for (String adminEmail : validEmails) {
                    try {
                        dispatchEmail(adminEmail, subject, htmlBody, null);
                    } catch (Throwable t) {
                        log.error("Failed sending report alert email to admin {}: {}", adminEmail, t.getMessage());
                    }
                }
            } catch (Throwable t) {
                log.error("Top-level exception in sendReportAlertToAdmins: {}", t.getMessage());
            }
        });
    }
}
