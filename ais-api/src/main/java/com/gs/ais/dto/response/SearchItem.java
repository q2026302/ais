package com.gs.ais.dto.response;

import com.gs.ais.model.enums.MessageRole;
import com.gs.ais.model.enums.MessageStatus;
import com.gs.ais.model.enums.MessageType;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.annotation.JsonSerialize;

import java.time.LocalDateTime;

@Schema(description = "全局搜索结果项")
public class SearchItem {

    private String kind;
    private String snippet;

    private Long messageId;
    private Long sessionId;
    private String sessionTitle;
    private MessageRole role;
    private MessageType messageType;
    private MessageStatus status;
    private String content;
    private String drawPrompt;

    @JsonSerialize(using = SignedUrlSerializer.class)
    private String imageUrl;

    @JsonSerialize(using = SignedUrlSerializer.class)
    private String thumbnailUrl;

    private String drawSize;
    private String drawFormat;
    private String drawQuality;
    private String model;
    private LocalDateTime createdAt;
    private Boolean favorited;
    private Long favoriteId;

    private String title;
    private LocalDateTime updatedAt;

    public static SearchItem message(String kind,
                                     String snippet,
                                     Long messageId,
                                     Long sessionId,
                                     String sessionTitle,
                                     MessageRole role,
                                     MessageType messageType,
                                     MessageStatus status,
                                     String content,
                                     String drawPrompt,
                                     String imageUrl,
                                     String thumbnailUrl,
                                     String drawSize,
                                     String drawFormat,
                                     String drawQuality,
                                     String model,
                                     LocalDateTime createdAt,
                                     Long favoriteId) {
        SearchItem item = new SearchItem();
        item.kind = kind;
        item.snippet = snippet;
        item.messageId = messageId;
        item.sessionId = sessionId;
        item.sessionTitle = sessionTitle;
        item.role = role;
        item.messageType = messageType;
        item.status = status;
        item.content = content;
        item.drawPrompt = drawPrompt;
        item.imageUrl = imageUrl;
        item.thumbnailUrl = thumbnailUrl;
        item.drawSize = drawSize;
        item.drawFormat = drawFormat;
        item.drawQuality = drawQuality;
        item.model = model;
        item.createdAt = createdAt;
        item.favoriteId = favoriteId;
        item.favorited = favoriteId != null;
        return item;
    }

    public static SearchItem session(String snippet,
                                     Long sessionId,
                                     String title,
                                     LocalDateTime createdAt,
                                     LocalDateTime updatedAt) {
        SearchItem item = new SearchItem();
        item.kind = "session";
        item.snippet = snippet;
        item.sessionId = sessionId;
        item.title = title;
        item.createdAt = createdAt;
        item.updatedAt = updatedAt;
        return item;
    }

    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }
    public String getSnippet() { return snippet; }
    public void setSnippet(String snippet) { this.snippet = snippet; }
    public Long getMessageId() { return messageId; }
    public void setMessageId(Long messageId) { this.messageId = messageId; }
    public Long getSessionId() { return sessionId; }
    public void setSessionId(Long sessionId) { this.sessionId = sessionId; }
    public String getSessionTitle() { return sessionTitle; }
    public void setSessionTitle(String sessionTitle) { this.sessionTitle = sessionTitle; }
    public MessageRole getRole() { return role; }
    public void setRole(MessageRole role) { this.role = role; }
    public MessageType getMessageType() { return messageType; }
    public void setMessageType(MessageType messageType) { this.messageType = messageType; }
    public MessageStatus getStatus() { return status; }
    public void setStatus(MessageStatus status) { this.status = status; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getDrawPrompt() { return drawPrompt; }
    public void setDrawPrompt(String drawPrompt) { this.drawPrompt = drawPrompt; }
    public String getImageUrl() { return imageUrl; }
    public void setImageUrl(String imageUrl) { this.imageUrl = imageUrl; }
    public String getThumbnailUrl() { return thumbnailUrl; }
    public void setThumbnailUrl(String thumbnailUrl) { this.thumbnailUrl = thumbnailUrl; }
    public String getDrawSize() { return drawSize; }
    public void setDrawSize(String drawSize) { this.drawSize = drawSize; }
    public String getDrawFormat() { return drawFormat; }
    public void setDrawFormat(String drawFormat) { this.drawFormat = drawFormat; }
    public String getDrawQuality() { return drawQuality; }
    public void setDrawQuality(String drawQuality) { this.drawQuality = drawQuality; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public Boolean getFavorited() { return favorited; }
    public void setFavorited(Boolean favorited) { this.favorited = favorited; }
    public Long getFavoriteId() { return favoriteId; }
    public void setFavoriteId(Long favoriteId) { this.favoriteId = favoriteId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
