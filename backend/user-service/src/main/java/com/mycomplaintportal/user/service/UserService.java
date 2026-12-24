package com.mycomplaintportal.user.service;

import com.mycomplaintportal.user.entity.UserProfile;
import com.mycomplaintportal.user.repository.UserProfileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    private final UserProfileRepository userRepository;
    private final JdbcTemplate jdbcTemplate;

    public UserService(UserProfileRepository userRepository, JdbcTemplate jdbcTemplate) {
        this.userRepository = userRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    public UserProfile getUserProfile(String userIdOrEmail) {
        return userRepository.findById(userIdOrEmail)
                .orElseGet(() -> userRepository.findByEmailIgnoreCase(userIdOrEmail)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "User profile not found for ID or Email: " + userIdOrEmail)));
    }

    @Transactional
    public UserProfile updateProfile(String userIdOrEmail, UserProfile updatedData) {
        UserProfile existing = userRepository.findById(userIdOrEmail)
                .orElseGet(() -> userRepository.findByEmailIgnoreCase(userIdOrEmail).orElseGet(() -> {
                    String email = (updatedData.getEmail() != null && !updatedData.getEmail().isBlank())
                            ? updatedData.getEmail().toLowerCase()
                            : userIdOrEmail.toLowerCase();
                    return UserProfile.builder().userId(userIdOrEmail).email(email)
                            .name(updatedData.getName() != null ? updatedData.getName() : "Citizen User")
                            .role("CITIZEN").blocked(false).emailVerified(true).build();
                }));

        if (updatedData.getName() != null && !updatedData.getName().isBlank()) {
            existing.setName(updatedData.getName());
        }
        if (updatedData.getPhone() != null && !updatedData.getPhone().isBlank()) {
            existing.setPhone(updatedData.getPhone());
        }
        if (updatedData.getLocation() != null && !updatedData.getLocation().isBlank()) {
            existing.setLocation(updatedData.getLocation());
        }
        if (updatedData.getProfileImageUrl() != null) {
            existing.setProfileImageUrl(updatedData.getProfileImageUrl());
        }

        return userRepository.save(existing);
    }

    @Transactional
    public UserProfile updateEmailWithReverification(String userId, String newEmail) {
        UserProfile existing = getUserProfile(userId);

        if (!existing.getEmail().equalsIgnoreCase(newEmail)) {
            existing.setEmail(newEmail.toLowerCase());
            existing.setEmailVerified(false);
        }

        return userRepository.save(existing);
    }

    @Transactional
    public UserProfile toggleUserBlocked(String userIdOrEmail) {
        UserProfile existing = findOrLoadFromAuth(userIdOrEmail);

        if (existing == null) {
            existing = UserProfile.builder()
                    .userId(userIdOrEmail)
                    .email(userIdOrEmail.contains("@") ? userIdOrEmail : userIdOrEmail + "@citizen.portal")
                    .name("Citizen User")
                    .role("CITIZEN")
                    .blocked(true)
                    .emailVerified(true)
                    .build();
        } else {
            existing.setBlocked(!existing.isBlocked());
        }

        UserProfile saved = userRepository.save(existing);

        // Sync directly with shared USERS_AUTH table (avoids hardcoded localhost HTTP call on Render)
        try {
            jdbcTemplate.update(
                    "UPDATE USERS_AUTH SET IS_BLOCKED = ? WHERE LOWER(EMAIL) = LOWER(?) OR USER_ID = ?",
                    saved.isBlocked(), saved.getEmail(), saved.getUserId()
            );
        } catch (Exception e) {
            log.warn("USERS_AUTH sync warning on toggleUserBlocked for {}: {}", saved.getEmail(), e.getMessage());
        }

        return saved;
    }

    @Transactional
    public void deleteUser(String userIdOrEmail) {
        String emailToDelete = userIdOrEmail;
        String idToDelete = userIdOrEmail;

        try {
            Optional<UserProfile> userOpt = userRepository.findById(userIdOrEmail);
            if (userOpt.isEmpty()) {
                userOpt = userRepository.findByEmailIgnoreCase(userIdOrEmail);
            }
            if (userOpt.isPresent()) {
                UserProfile profile = userOpt.get();
                emailToDelete = profile.getEmail();
                idToDelete = profile.getUserId();
                userRepository.delete(profile);
            }
        } catch (Exception e) {
            log.warn("Delete user profile database warning: {}", e.getMessage());
        }

        // Sync directly with shared USERS_AUTH table (avoids hardcoded localhost HTTP call on Render)
        try {
            jdbcTemplate.update(
                    "DELETE FROM USERS_AUTH WHERE LOWER(EMAIL) = LOWER(?) OR USER_ID = ?",
                    emailToDelete, idToDelete
            );
        } catch (Exception e) {
            log.warn("USERS_AUTH sync warning on deleteUser for {}: {}", userIdOrEmail, e.getMessage());
        }
    }

    public List<UserProfile> getAllUsers() {
        List<UserProfile> localUsers = userRepository.findAll();
        Set<String> existingEmails = localUsers.stream()
                .map(u -> u.getEmail() != null ? u.getEmail().toLowerCase() : "")
                .collect(Collectors.toSet());
        Set<String> existingIds = localUsers.stream()
                .map(u -> u.getUserId() != null ? u.getUserId() : "")
                .collect(Collectors.toSet());

        // Sync missing citizen accounts directly from shared USERS_AUTH table so users who have
        // signed up (even before editing their profile) always appear in Admin Users Management.
        try {
            List<Map<String, Object>> authUsers = jdbcTemplate.queryForList(
                    "SELECT USER_ID, NAME, EMAIL, PHONE, LOCATION, ROLE, IS_BLOCKED, EMAIL_VERIFIED, PROFILE_IMAGE_URL, CREATED_AT FROM USERS_AUTH"
            );
            for (Map<String, Object> au : authUsers) {
                String email = asString(au.get("EMAIL"));
                String role = asString(au.get("ROLE"));
                if (email == null || email.isBlank()) {
                    continue;
                }
                if ("SUPER_ADMIN".equalsIgnoreCase(role) || "DEPARTMENT_ADMIN".equalsIgnoreCase(role)) {
                    continue;
                }
                String lowerEmail = email.toLowerCase();
                String userId = asString(au.get("USER_ID"));
                if (userId == null || userId.isBlank()) {
                    userId = "usr-" + UUID.randomUUID().toString().substring(0, 8);
                }
                if (existingEmails.contains(lowerEmail) || existingIds.contains(userId)) {
                    continue;
                }

                UserProfile synced = UserProfile.builder()
                        .userId(userId)
                        .name(defaultIfBlank(asString(au.get("NAME")), "Citizen User"))
                        .email(email)
                        .phone(defaultIfBlank(asString(au.get("PHONE")), ""))
                        .location(defaultIfBlank(asString(au.get("LOCATION")), ""))
                        .profileImageUrl(defaultIfBlank(asString(au.get("PROFILE_IMAGE_URL")), ""))
                        .role(defaultIfBlank(role, "CITIZEN"))
                        .blocked(asBoolean(au.get("IS_BLOCKED")))
                        .emailVerified(asBoolean(au.get("EMAIL_VERIFIED")))
                        .createdAt(asLocalDateTime(au.get("CREATED_AT")))
                        .build();
                try {
                    userRepository.save(synced);
                } catch (Exception ex) {
                    log.warn("Could not persist synced user profile for {}: {}", email, ex.getMessage());
                }
                localUsers.add(synced);
                existingEmails.add(lowerEmail);
                existingIds.add(userId);
            }
        } catch (Exception e) {
            log.warn("Could not sync users directly from USERS_AUTH table: {}", e.getMessage());
        }

        return localUsers.stream()
                .filter(u -> u.getRole() == null || "CITIZEN".equalsIgnoreCase(u.getRole()))
                .filter(u -> u.getEmail() == null || !u.getEmail().toLowerCase().contains("@citizen.portal"))
                .filter(u -> u.getEmail() == null || !u.getEmail().equalsIgnoreCase("jaisurya7482@gmail.com"))
                .collect(Collectors.toList());
    }

    private UserProfile findOrLoadFromAuth(String userIdOrEmail) {
        Optional<UserProfile> local = userRepository.findById(userIdOrEmail);
        if (local.isPresent()) {
            return local.get();
        }
        local = userRepository.findByEmailIgnoreCase(userIdOrEmail);
        if (local.isPresent()) {
            return local.get();
        }
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT USER_ID, NAME, EMAIL, PHONE, LOCATION, ROLE, IS_BLOCKED, EMAIL_VERIFIED, PROFILE_IMAGE_URL, CREATED_AT FROM USERS_AUTH WHERE LOWER(EMAIL) = LOWER(?) OR USER_ID = ?",
                    userIdOrEmail, userIdOrEmail
            );
            if (!rows.isEmpty()) {
                Map<String, Object> au = rows.get(0);
                return UserProfile.builder()
                        .userId(defaultIfBlank(asString(au.get("USER_ID")), userIdOrEmail))
                        .name(defaultIfBlank(asString(au.get("NAME")), "Citizen User"))
                        .email(defaultIfBlank(asString(au.get("EMAIL")), userIdOrEmail))
                        .phone(defaultIfBlank(asString(au.get("PHONE")), ""))
                        .location(defaultIfBlank(asString(au.get("LOCATION")), ""))
                        .profileImageUrl(defaultIfBlank(asString(au.get("PROFILE_IMAGE_URL")), ""))
                        .role(defaultIfBlank(asString(au.get("ROLE")), "CITIZEN"))
                        .blocked(asBoolean(au.get("IS_BLOCKED")))
                        .emailVerified(asBoolean(au.get("EMAIL_VERIFIED")))
                        .createdAt(asLocalDateTime(au.get("CREATED_AT")))
                        .build();
            }
        } catch (Exception e) {
            log.warn("Could not load user {} from USERS_AUTH: {}", userIdOrEmail, e.getMessage());
        }
        return null;
    }

    private String asString(Object val) {
        return val == null ? null : String.valueOf(val);
    }

    private String defaultIfBlank(String val, String fallback) {
        return (val == null || val.isBlank()) ? fallback : val;
    }

    private boolean asBoolean(Object val) {
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.intValue() != 0;
        if (val instanceof String s) return "true".equalsIgnoreCase(s) || "1".equals(s);
        return false;
    }

    private LocalDateTime asLocalDateTime(Object val) {
        if (val instanceof LocalDateTime ldt) return ldt;
        if (val instanceof Timestamp ts) return ts.toLocalDateTime();
        if (val instanceof String s && !s.isBlank()) {
            try {
                return LocalDateTime.parse(s.replace(" ", "T"));
            } catch (Exception ignored) {
            }
        }
        return LocalDateTime.now();
    }
}
