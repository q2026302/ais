package com.gs.ais.controller;

import com.gs.ais.dto.response.SearchResponse;
import com.gs.ais.model.entity.AppUser;
import com.gs.ais.model.enums.MessageStatus;
import com.gs.ais.repository.AppUserRepository;
import com.gs.ais.security.AuthContext;
import com.gs.ais.security.AuthRole;
import com.gs.ais.service.SearchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Locale;

@RestController
@RequestMapping("/api/search")
@Tag(name = "全局搜索", description = "搜索图片、消息和会话")
public class SearchController {

    private final SearchService searchService;
    private final AppUserRepository appUserRepository;

    public SearchController(SearchService searchService, AppUserRepository appUserRepository) {
        this.searchService = searchService;
        this.appUserRepository = appUserRepository;
    }

    @GetMapping
    @Operation(summary = "全局搜索")
    public ResponseEntity<SearchResponse> search(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) Long sessionId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Boolean favorite,
            @RequestParam(required = false, defaultValue = "relevance") String sort,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Long offset) {
        String query = normalizeQuery(q);
        String kind = normalizeType(type);
        MessageStatus messageStatus = parseStatus(status);
        if (!"relevance".equals(sort) && !"newest".equals(sort)) {
            throw new IllegalArgumentException("sort must be relevance or newest");
        }
        int normalizedLimit = searchService.normalizeLimit(limit);
        long normalizedOffset = searchService.normalizeOffset(offset);
        searchService.validateRange(from, to);

        Long ownerId = isAdmin() ? null : currentUserId();
        Long favoriteUserId = favoriteOwnerUserId();
        SearchResponse response = "session".equals(kind)
                ? searchService.searchSessions(
                        query, sessionId, ownerId, from, to, sort, normalizedLimit, normalizedOffset)
                : searchService.searchMessages(
                        query, kind, sessionId, ownerId, messageStatus, from, to,
                        favorite, favoriteUserId, sort, normalizedLimit, normalizedOffset);
        return ResponseEntity.ok(response);
    }

    private static String normalizeQuery(String q) {
        if (q == null) {
            throw new IllegalArgumentException("q is required");
        }
        String query = q.trim();
        if (query.isEmpty()) {
            throw new IllegalArgumentException("q must not be blank");
        }
        if (query.length() > 100) {
            throw new IllegalArgumentException("q must not exceed 100 characters");
        }
        return query;
    }

    private static String normalizeType(String type) {
        if (type == null) {
            throw new IllegalArgumentException("type is required");
        }
        String normalized = type.toLowerCase(Locale.ROOT);
        if (!normalized.equals("image") && !normalized.equals("message") && !normalized.equals("session")) {
            throw new IllegalArgumentException("type must be image, message, or session");
        }
        return normalized;
    }

    private static MessageStatus parseStatus(String status) {
        if (status == null) {
            return null;
        }
        try {
            return MessageStatus.valueOf(status);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("status must be SUCCESS, FAILED, or PENDING");
        }
    }

    private static boolean isAdmin() {
        var principal = AuthContext.get();
        if (principal != null) {
            return principal.role() == AuthRole.ADMIN;
        }
        return AuthContext.isAdmin();
    }

    private Long currentUserId() {
        var principal = AuthContext.get();
        if (principal == null || principal.subject() == null) {
            return null;
        }
        return appUserRepository.findByUsernameIgnoreCase(principal.subject())
                .map(AppUser::getId)
                .orElse(null);
    }

    private Long favoriteOwnerUserId() {
        var principal = AuthContext.get();
        if (principal == null || principal.subject() == null || principal.subject().isBlank()) {
            return null;
        }
        if ("security-disabled".equals(principal.subject())) {
            return appUserRepository.findFirstByRoleOrderByIdAsc(AuthRole.ADMIN)
                    .map(AppUser::getId)
                    .orElse(null);
        }
        return appUserRepository.findByUsernameIgnoreCase(principal.subject())
                .map(AppUser::getId)
                .orElse(null);
    }
}
