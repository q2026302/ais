package com.gs.ais.service;

import com.gs.ais.dto.response.SearchItem;
import com.gs.ais.dto.response.SearchResponse;
import com.gs.ais.model.entity.Message;
import com.gs.ais.model.entity.Session;
import com.gs.ais.model.enums.MessageStatus;
import com.gs.ais.repository.MessageRepository;
import com.gs.ais.repository.SessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
@Transactional(readOnly = true)
public class SearchService {

    private static final int MAX_LIMIT = 50;
    private static final int SNIPPET_CONTEXT_BEFORE = 30;
    private static final int SNIPPET_CONTEXT_AFTER = 80;

    private final MessageRepository messageRepository;
    private final SessionRepository sessionRepository;
    private final FavoriteService favoriteService;

    public SearchService(MessageRepository messageRepository,
                         SessionRepository sessionRepository,
                         FavoriteService favoriteService) {
        this.messageRepository = messageRepository;
        this.sessionRepository = sessionRepository;
        this.favoriteService = favoriteService;
    }

    public SearchResponse searchMessages(String query,
                                         String kind,
                                         Long sessionId,
                                         Long ownerId,
                                         MessageStatus status,
                                         LocalDateTime from,
                                         LocalDateTime to,
                                         Boolean favorite,
                                         Long favoriteUserId,
                                         String sort,
                                         int limit,
                                         long offset) {
        Boolean effectiveFavorite = "image".equals(kind) ? favorite : null;
        String statusName = status == null ? null : status.name();
        String normalizedSort = normalizeSort(sort);
        long total = messageRepository.countSearchMessages(
                kind, query, sessionId, ownerId, statusName, from, to,
                effectiveFavorite, favoriteUserId);
        if (total == 0 || offset >= total) {
            return new SearchResponse(total, List.of());
        }

        List<Long> ids = messageRepository.searchMessageIds(
                kind, query, sessionId, ownerId, statusName, from, to,
                effectiveFavorite, favoriteUserId, normalizedSort, limit, offset);
        if (ids.isEmpty()) {
            return new SearchResponse(total, List.of());
        }

        Map<Long, Message> messagesById = new LinkedHashMap<>();
        for (Message message : messageRepository.findAllByIdIn(ids)) {
            messagesById.put(message.getId(), message);
        }
        Map<Long, Long> favoriteIds = favoriteService.favoriteIdsByMessageId(favoriteUserId, ids);
        List<SearchItem> items = new ArrayList<>(ids.size());
        for (Long id : ids) {
            Message message = messagesById.get(id);
            if (message != null) {
                items.add(toMessageItem(kind, message, query, favoriteIds.get(id)));
            }
        }
        return new SearchResponse(total, items);
    }

    public SearchResponse searchSessions(String query,
                                         Long sessionId,
                                         Long ownerId,
                                         LocalDateTime from,
                                         LocalDateTime to,
                                         String sort,
                                         int limit,
                                         long offset) {
        Long numericId = parseNumericId(query);
        String normalizedSort = normalizeSort(sort);
        long total = sessionRepository.countSearchSessions(
                query, numericId, sessionId, ownerId, from, to);
        if (total == 0 || offset >= total) {
            return new SearchResponse(total, List.of());
        }

        List<Long> ids = sessionRepository.searchSessionIds(
                query, numericId, sessionId, ownerId, from, to, normalizedSort, limit, offset);
        if (ids.isEmpty()) {
            return new SearchResponse(total, List.of());
        }
        Map<Long, Session> sessionsById = new LinkedHashMap<>();
        for (Session session : sessionRepository.findAllByIdIn(ids)) {
            sessionsById.put(session.getId(), session);
        }
        List<SearchItem> items = new ArrayList<>(ids.size());
        for (Long id : ids) {
            Session session = sessionsById.get(id);
            if (session != null) {
                String title = session.getTitle();
                String snippet = containsIgnoreCase(title, query)
                        ? snippet(title, query)
                        : "";
                items.add(SearchItem.session(
                        snippet, session.getId(), title, session.getCreatedAt(), session.getUpdatedAt()));
            }
        }
        return new SearchResponse(total, items);
    }

    public int normalizeLimit(Integer limit) {
        if (limit == null) {
            return 20;
        }
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be greater than 0");
        }
        return Math.min(limit, MAX_LIMIT);
    }

    public long normalizeOffset(Long offset) {
        if (offset == null) {
            return 0;
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset must not be negative");
        }
        return offset;
    }

    public void validateRange(LocalDateTime from, LocalDateTime to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("from must not be later than to");
        }
    }

    private SearchItem toMessageItem(String kind, Message message, String query, Long favoriteId) {
        String prompt = message.getDrawPrompt();
        String content = message.getContent();
        String snippetSource;
        if (containsIgnoreCase(prompt, query)) {
            snippetSource = prompt;
        } else if (containsIgnoreCase(content, query)) {
            snippetSource = content;
        } else {
            snippetSource = prompt != null ? prompt : content;
        }
        String imageUrl = StringUtils.hasText(message.getImageUrl()) ? message.getImageUrl() : null;
        String thumbnailUrl = imageUrl == null ? null : "/api/images/" + message.getId() + "/thumbnail";
        String model = "image".equals(kind)
                ? message.getDrawProviderName()
                : firstNonBlank(message.getChatProviderName(), message.getDrawProviderName());
        return SearchItem.message(
                kind,
                snippet(snippetSource, query),
                message.getId(),
                message.getSession().getId(),
                message.getSession().getTitle(),
                message.getRole(),
                message.getMessageType(),
                message.getStatus(),
                content,
                prompt,
                imageUrl,
                thumbnailUrl,
                message.getDrawSize(),
                message.getDrawFormat(),
                message.getDrawQuality(),
                model,
                message.getCreatedAt(),
                favoriteId);
    }

    private static String normalizeSort(String sort) {
        return "newest".equals(sort) ? "newest" : "relevance";
    }

    private static Long parseNumericId(String query) {
        if (!query.chars().allMatch(character -> character >= '0' && character <= '9')) {
            return null;
        }
        try {
            return Long.valueOf(query);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String firstNonBlank(String first, String second) {
        return StringUtils.hasText(first) ? first : second;
    }

    private static boolean containsIgnoreCase(String value, String query) {
        if (value == null || query == null) {
            return false;
        }
        return value.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
    }

    private static String snippet(String value, String query) {
        if (!StringUtils.hasText(value)) {
            return "";
        }
        int match = value.toLowerCase(Locale.ROOT).indexOf(query.toLowerCase(Locale.ROOT));
        if (match < 0) {
            return abbreviate(value, 0, value.length());
        }
        int start = Math.max(0, match - SNIPPET_CONTEXT_BEFORE);
        int end = Math.min(value.length(), match + SNIPPET_CONTEXT_AFTER);
        String excerpt = abbreviate(value, start, end);
        if (start > 0) {
            excerpt = "…" + excerpt;
        }
        if (end < value.length()) {
            excerpt = excerpt + "…";
        }
        return excerpt;
    }

    private static String abbreviate(String value, int start, int end) {
        int safeStart = start > 0 && value.charAt(start - 1) == '\uD800'
                ? start - 1 : start;
        int safeEnd = end > safeStart && end < value.length() && value.charAt(end) == '\uDC00'
                ? end + 1 : end;
        return value.substring(safeStart, safeEnd);
    }
}
