package com.gs.ais.integration;

import com.gs.ais.dto.response.SearchItem;
import com.gs.ais.dto.response.SearchResponse;
import com.gs.ais.model.entity.Favorite;
import com.gs.ais.model.entity.Message;
import com.gs.ais.model.entity.Session;
import com.gs.ais.model.enums.MessageRole;
import com.gs.ais.model.enums.MessageStatus;
import com.gs.ais.model.enums.MessageType;
import com.gs.ais.repository.FavoriteRepository;
import com.gs.ais.repository.MessageRepository;
import com.gs.ais.repository.SessionRepository;
import com.gs.ais.service.SearchService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "feishu.enabled=false")
@AutoConfigureMockMvc
@Transactional
class SearchIntegrationTests {

    @Autowired
    private SearchService searchService;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private FavoriteRepository favoriteRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private MockMvc mockMvc;

    private Session s1;
    private Session s2;
    private Message mPrompt;
    private Message mImage;
    private Message mFailed;
    private Message mChat;
    private Message mOther;
    private Message mDeleted;
    private Favorite favImage;

    @BeforeEach
    void setUp() {
        LocalDateTime now = LocalDateTime.now();

        s1 = new Session();
        s1.setTitle("旗袍街拍灵感");
        s1.setUserId(1L);
        s1.setCreatedAt(now.minusDays(10));
        s1.setUpdatedAt(now.minusDays(2));
        s1 = sessionRepository.saveAndFlush(s1);

        s2 = new Session();
        s2.setTitle("作诗会话");
        s2.setUserId(2L);
        s2.setCreatedAt(now.minusDays(5));
        s2.setUpdatedAt(now.minusDays(1));
        s2 = sessionRepository.saveAndFlush(s2);

        mPrompt = message(s1, MessageRole.USER, MessageType.DRAW_REQUEST,
                "绘画提示词：生成旗袍街拍照片", "生成旗袍街拍照片", null, MessageStatus.SUCCESS);
        mImage = message(s1, MessageRole.ASSISTANT, MessageType.DRAW_RESPONSE,
                "已根据提示词生成图片。", "生成旗袍街拍照片",
                "/api/images/generated/2026/12/29/qipao-shot.png", MessageStatus.SUCCESS);
        mImage.setDrawSize("1024x1024");
        mImage.setDrawFormat("png");
        mImage.setDrawQuality("high");
        mImage.setDrawProviderName("gpt-image-2");
        mImage = messageRepository.saveAndFlush(mImage);

        mFailed = message(s1, MessageRole.ASSISTANT, MessageType.DRAW_RESPONSE,
                "图片生成失败。请检查提示词、模型供应商或输出参数后重试。", "生成旗袍街拍照片",
                null, MessageStatus.FAILED);
        mChat = message(s1, MessageRole.USER, MessageType.CHAT,
                "帮我写一段关于旗袍的诗", null, null, MessageStatus.SUCCESS);
        mOther = message(s2, MessageRole.USER, MessageType.CHAT,
                "旗袍在别的会话里", null, null, MessageStatus.SUCCESS);
        mDeleted = message(s1, MessageRole.USER, MessageType.CHAT,
                "已删除的旗袍消息", null, null, MessageStatus.SUCCESS);
        mDeleted.setDeleted(true);
        mDeleted = messageRepository.saveAndFlush(mDeleted);

        favImage = new Favorite();
        favImage.setUserId(1L);
        favImage.setMessageId(mImage.getId());
        favImage.setSessionId(s1.getId());
        favImage.setImageUrl(mImage.getImageUrl());
        favImage.setDrawPrompt(mImage.getDrawPrompt());
        favImage = favoriteRepository.saveAndFlush(favImage);
        entityManager.flush();
    }

    private Message message(Session session, MessageRole role, MessageType type,
                            String content, String drawPrompt, String imageUrl,
                            MessageStatus status) {
        Message message = new Message();
        message.setSession(session);
        message.setRole(role);
        message.setMessageType(type);
        message.setContent(content);
        message.setDrawPrompt(drawPrompt);
        message.setImageUrl(imageUrl);
        message.setStatus(status);
        if (role == MessageRole.ASSISTANT) {
            message.setChatProviderName("deepseek-v4.1-flash");
        }
        return messageRepository.saveAndFlush(message);
    }

    private List<SearchItem> imageItems(String q) {
        return searchService.searchMessages(q, "image", null, null, null, null, null,
                null, 1L, "relevance", 50, 0).getItems();
    }

    private SearchResponse messageSearch(String q, Long sessionId, Long ownerId,
                                         MessageStatus status, Boolean favorite) {
        return searchService.searchMessages(q, "message", sessionId, ownerId, status,
                null, null, favorite, 1L, "relevance", 50, 0);
    }

    @Test
    void imageSearchMatchesOnlyImageMessagesAndBuildsItem() {
        SearchResponse response = searchService.searchMessages("旗袍", "image", null, null,
                null, null, null, null, 1L, "relevance", 20, 0);

        assertEquals(1, response.getTotal());
        assertEquals(1, response.getItems().size());
        SearchItem item = response.getItems().get(0);
        assertEquals("image", item.getKind());
        assertEquals(mImage.getId(), item.getMessageId());
        assertEquals(s1.getId(), item.getSessionId());
        assertEquals(s1.getTitle(), item.getSessionTitle());
        assertNotNull(item.getSnippet());
        assertTrue(item.getSnippet().contains("旗袍"));
        assertNotNull(item.getImageUrl());
        assertNotNull(item.getThumbnailUrl());
        assertEquals("gpt-image-2", item.getModel());
        assertEquals("1024x1024", item.getDrawSize());
    }

    @Test
    void messageSearchMatchesContentOrPromptAndExcludesImageMessages() {
        SearchResponse response = searchService.searchMessages("旗袍", "message", null, null,
                null, null, null, null, 1L, "relevance", 50, 0);

        // mPrompt + mFailed (draw_prompt), mChat (content), mOther (s2 content) = 4
        assertEquals(4, response.getTotal());
        List<Long> ids = response.getItems().stream().map(SearchItem::getMessageId).toList();
        assertTrue(ids.contains(mPrompt.getId()));
        assertTrue(ids.contains(mFailed.getId()));
        assertTrue(ids.contains(mChat.getId()));
        assertTrue(ids.contains(mOther.getId()));
        assertFalse(ids.contains(mImage.getId()), "image messages must not appear in message results");
        assertFalse(ids.contains(mDeleted.getId()), "soft-deleted messages must not appear");
    }

    @Test
    void sessionSearchMatchesTitleSubstringAndNumericId() {
        SearchResponse byTitle = searchService.searchSessions("街拍", null, null, null, null,
                "relevance", 50, 0);
        assertEquals(1, byTitle.getTotal());
        SearchItem item = byTitle.getItems().get(0);
        assertEquals("session", item.getKind());
        assertEquals(s1.getId(), item.getSessionId());
        assertEquals(s1.getTitle(), item.getTitle());
        assertTrue(item.getSnippet().contains("街拍"));

        SearchResponse byId = searchService.searchSessions(String.valueOf(s2.getId()), null, null,
                null, null, "relevance", 50, 0);
        assertEquals(1, byId.getTotal());
        assertEquals(s2.getId(), byId.getItems().get(0).getSessionId());
        assertEquals("", byId.getItems().get(0).getSnippet(), "numeric id match has no text snippet");
    }

    @Test
    void filtersBySessionStatusAndFavorite() {
        assertEquals(1, messageSearch("旗袍", s2.getId(), null, null, null).getTotal());

        SearchResponse failed = messageSearch("旗袍", null, null, MessageStatus.FAILED, null);
        assertEquals(1, failed.getTotal());
        assertEquals(mFailed.getId(), failed.getItems().get(0).getMessageId());

        SearchResponse favorited = searchService.searchMessages("旗袍", "image", null, null,
                null, null, null, true, 1L, "relevance", 20, 0);
        assertEquals(1, favorited.getTotal());
        SearchItem item = favorited.getItems().get(0);
        assertEquals(mImage.getId(), item.getMessageId());
        assertEquals(Boolean.TRUE, item.getFavorited());
        assertEquals(favImage.getId(), item.getFavoriteId());

        SearchResponse notFavorited = searchService.searchMessages("旗袍", "image", null, null,
                null, null, null, false, 1L, "relevance", 20, 0);
        assertEquals(0, notFavorited.getTotal());
    }

    @Test
    void timeRangeFiltersOnMessageCreatedAt() {
        LocalDateTime old = LocalDateTime.of(2020, 1, 1, 0, 0);
        entityManager.createNativeQuery("update messages set created_at = :ts where id = :id")
                .setParameter("ts", old)
                .setParameter("id", mChat.getId())
                .executeUpdate();
        entityManager.flush();

        // from=2024 excludes the 2020 message; the other three matches remain.
        SearchResponse recent = searchService.searchMessages("旗袍", "message", null, null, null,
                LocalDateTime.of(2024, 1, 1, 0, 0), null, null, 1L, "relevance", 50, 0);
        assertEquals(3, recent.getTotal());
        List<Long> recentIds = recent.getItems().stream().map(SearchItem::getMessageId).toList();
        assertFalse(recentIds.contains(mChat.getId()));

        // to=2021 keeps only the 2020 message.
        SearchResponse toOld = searchService.searchMessages("旗袍", "message", null, null, null,
                null, LocalDateTime.of(2021, 1, 1, 0, 0), null, 1L, "relevance", 50, 0);
        assertEquals(1, toOld.getTotal());
        assertEquals(mChat.getId(), toOld.getItems().get(0).getMessageId());
    }

    @Test
    void wildcardCharactersAreMatchedLiterally() {
        assertEquals(0, messageSearch("%", null, null, null, null).getTotal());
        assertEquals(0, messageSearch("_", null, null, null, null).getTotal());
        assertEquals(0, messageSearch("旗袍%", null, null, null, null).getTotal());
    }

    @Test
    void paginationKeepsTotalAndSlicesItems() {
        SearchResponse page1 = searchService.searchMessages("旗袍", "message", null, null, null,
                null, null, null, 1L, "newest", 1, 0);
        SearchResponse page2 = searchService.searchMessages("旗袍", "message", null, null, null,
                null, null, null, 1L, "newest", 1, 1);
        SearchResponse beyond = searchService.searchMessages("旗袍", "message", null, null, null,
                null, null, null, 1L, "newest", 1, 99);

        assertEquals(4, page1.getTotal());
        assertEquals(1, page1.getItems().size());
        assertEquals(4, page2.getTotal());
        assertEquals(1, page2.getItems().size());
        assertEquals(4, beyond.getTotal());
        assertTrue(beyond.getItems().isEmpty());
        assertFalse(page1.getItems().get(0).getMessageId().equals(page2.getItems().get(0).getMessageId()));
    }

    @Test
    void ownerFilterIsolatesNonAdminResultsAndNullSeesAll() {
        assertEquals(3, messageSearch("旗袍", null, 1L, null, null).getTotal());
        assertEquals(1, messageSearch("旗袍", null, 2L, null, null).getTotal());
        assertEquals(4, messageSearch("旗袍", null, null, null, null).getTotal());
    }

    @Test
    void relevancePutsPromptMatchesBeforeContentOnlyAndNewestSortsByTime() {
        SearchResponse relevance = searchService.searchMessages("旗袍", "message", null, null,
                null, null, null, null, 1L, "relevance", 50, 0);
        assertEquals(4, relevance.getTotal());
        SearchItem first = relevance.getItems().get(0);
        assertNotNull(first.getDrawPrompt());
        assertTrue(first.getDrawPrompt().contains("旗袍"),
                "relevance must rank draw_prompt matches first, got " + first.getMessageId());

        SearchResponse newest = searchService.searchMessages("旗袍", "message", null, null,
                null, null, null, null, 1L, "newest", 50, 0);
        assertEquals(mOther.getId(), newest.getItems().get(0).getMessageId(),
                "newest must put the highest id/latest row first");
    }

    @Test
    void controllerRejectsInvalidParametersWith400() throws Exception {
        mockMvc.perform(get("/api/search").param("type", "image"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "  ").param("type", "image"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "旗袍"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "foo"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "image").param("limit", "0"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "image").param("offset", "-1"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "image").param("sort", "bad"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "image")
                        .param("from", "2026-01-02T00:00:00").param("to", "2026-01-01T00:00:00"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "image").param("limit", "100"))
                .andExpect(status().isOk());
    }

    @Test
    void controllerReturnsSignedSearchResponseAndAdminSeesAllUsers() throws Exception {
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "image"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].kind").value("image"))
                .andExpect(jsonPath("$.items[0].messageId").value(mImage.getId()))
                .andExpect(jsonPath("$.items[0].sessionTitle").value(s1.getTitle()))
                .andExpect(jsonPath("$.items[0].imageUrl").isNotEmpty())
                .andExpect(jsonPath("$.items[0].thumbnailUrl").isNotEmpty());

        // security disabled in the test profile = synthetic admin: sees both users' rows
        mockMvc.perform(get("/api/search").param("q", "旗袍").param("type", "message"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(4));
    }
}
