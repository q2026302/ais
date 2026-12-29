package com.gs.ais.service;

import com.gs.ais.client.LlmClient;
import com.gs.ais.config.StoragePaths;
import com.gs.ais.model.entity.Attachment;
import com.gs.ais.model.entity.Message;
import com.gs.ais.model.entity.Session;
import com.gs.ais.model.enums.MessageRole;
import com.gs.ais.model.enums.MessageType;
import com.gs.ais.repository.AppUserRepository;
import com.gs.ais.repository.AttachmentRepository;
import com.gs.ais.repository.FavoriteRepository;
import com.gs.ais.repository.MessageRepository;
import com.gs.ais.repository.SessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AttachmentFileServiceTests {

    @TempDir
    Path tempDir;

    private SessionRepository sessionRepository;
    private MessageRepository messageRepository;
    private AttachmentRepository attachmentRepository;
    private FavoriteRepository favoriteRepository;
    private StoragePaths storagePaths;
    private List<Message> liveMessages;
    private List<Attachment> attachments;
    private AttachmentFileService attachmentFileService;
    private SessionService sessionService;
    private ImageGenerationService imageGenerationService;

    @BeforeEach
    void setUp() {
        storagePaths = new StoragePaths(new MockEnvironment()
                .withProperty("app.base-dir", tempDir.toString())
                .withProperty("app.upload-dir", "uploads"));
        sessionRepository = mock(SessionRepository.class);
        messageRepository = mock(MessageRepository.class);
        attachmentRepository = mock(AttachmentRepository.class);
        favoriteRepository = mock(FavoriteRepository.class);
        liveMessages = new ArrayList<>();
        attachments = new ArrayList<>();

        doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            liveMessages.removeIf(existing -> existing.getId().equals(message.getId()));
            liveMessages.add(message);
            return message;
        }).when(messageRepository).save(any(Message.class));
        when(messageRepository.findMessagesWithReferenceFileUrls()).thenAnswer(invocation -> liveMessages);
        when(sessionRepository.findById(any())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            Session session = new Session();
            session.setId(id);
            return Optional.of(session);
        });
        when(attachmentRepository.findByMessageId(any())).thenAnswer(invocation -> {
            Long messageId = invocation.getArgument(0);
            return attachments.stream()
                    .filter(attachment -> attachment.getMessage() != null
                            && messageId.equals(attachment.getMessage().getId()))
                    .toList();
        });
        when(attachmentRepository.findByFilename(anyString())).thenAnswer(invocation -> {
            String filename = invocation.getArgument(0);
            return attachments.stream().filter(attachment -> filename.equals(attachment.getFilename())).toList();
        });
        when(attachmentRepository.findByFileUrl(anyString())).thenAnswer(invocation -> {
            String fileUrl = invocation.getArgument(0);
            return attachments.stream().filter(attachment -> fileUrl.equals(attachment.getFileUrl())).toList();
        });
        when(favoriteRepository.findAllReferenceFileUrls()).thenReturn(List.of());
        when(favoriteRepository.existsByImageUrl(anyString())).thenReturn(false);

        GeneratedImageFileService generatedImageFileService = new GeneratedImageFileService(
                messageRepository, attachmentRepository, favoriteRepository, storagePaths);
        attachmentFileService = new AttachmentFileService(
                attachmentRepository, messageRepository, generatedImageFileService, storagePaths);
        sessionService = new SessionService(
                sessionRepository, messageRepository, mock(AppUserRepository.class),
                generatedImageFileService, attachmentFileService);
        imageGenerationService = imageGenerationService(generatedImageFileService);
    }

    @Test
    void deleteSessionRemovesAttachmentReferencedOnlyByDeletedMessages() throws Exception {
        Path attachmentFile = writeAttachment("only-session.png");
        Message message = message(10L, "/api/attachments/only-session.png");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(20L)).thenReturn(List.of(message));

        sessionService.deleteSession(20L);

        assertFalse(Files.exists(attachmentFile));
    }

    @Test
    void deleteSessionKeepsAttachmentReferencedByAnotherMessage() throws Exception {
        Path attachmentFile = writeAttachment("shared.png");
        Message deletedMessage = message(10L, "/api/attachments/shared.png");
        Message survivingMessage = message(11L, "/api/attachments/shared.png");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(20L)).thenReturn(List.of(deletedMessage));
        messageRepository.save(survivingMessage);

        sessionService.deleteSession(20L);

        assertTrue(Files.exists(attachmentFile));
    }

    @Test
    void deleteSessionKeepsDeduplicatedAttachmentRecordReferencedByFileUrl() throws Exception {
        Path attachmentFile = writeAttachment("deduplicated.png");
        Message deletedMessage = message(10L, "/api/attachments/deduplicated.png");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(20L)).thenReturn(List.of(deletedMessage));
        attachments.add(attachment(null, "different-name.png", "/api/attachments/deduplicated.png"));

        sessionService.deleteSession(20L);

        assertTrue(Files.exists(attachmentFile));
    }

    @Test
    void deleteSessionKeepsAttachmentReferencedByFavorite() throws Exception {
        Path attachmentFile = writeAttachment("favorite.png");
        Message message = message(10L, "/api/attachments/favorite.png");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(20L)).thenReturn(List.of(message));
        when(favoriteRepository.findAllReferenceFileUrls()).thenReturn(List.of("/api/attachments/favorite.png"));

        sessionService.deleteSession(20L);

        assertTrue(Files.exists(attachmentFile));
    }

    @Test
    void deleteMessageRemovesReferenceFileAttachmentWhenMessageRecordHasNullMessageId() throws Exception {
        Path attachmentFile = writeAttachment("unlinked.png");
        Message message = message(10L, "/api/attachments/unlinked.png");
        when(messageRepository.findById(10L)).thenReturn(Optional.of(message));

        imageGenerationService.deleteMessage(20L, 10L);

        assertFalse(Files.exists(attachmentFile));
        assertTrue(message.isDeleted());
    }

    @Test
    void deleteMessageKeepsAttachmentReferencedByFavorite() throws Exception {
        Path attachmentFile = writeAttachment("message-favorite.png");
        Message message = message(10L, "/api/attachments/message-favorite.png");
        when(messageRepository.findById(10L)).thenReturn(Optional.of(message));
        when(favoriteRepository.findAllReferenceFileUrls()).thenReturn(List.of("/api/attachments/message-favorite.png"));

        imageGenerationService.deleteMessage(20L, 10L);

        assertTrue(Files.exists(attachmentFile));
    }

    @Test
    void deleteMessageRemovesAttachmentLinkedOnlyByMessageId() throws Exception {
        Path attachmentFile = writeAttachment("linked-by-id.png");
        Message message = message(10L, null);
        attachment(message, "linked-by-id.png", "/api/attachments/linked-by-id.png");
        when(messageRepository.findById(10L)).thenReturn(Optional.of(message));
        doAnswer(invocation -> {
            attachments.remove(invocation.getArgument(0));
            return null;
        }).when(attachmentRepository).delete(any(Attachment.class));

        imageGenerationService.deleteMessage(20L, 10L);

        assertFalse(Files.exists(attachmentFile));
    }

    @Test
    void deleteMessageSilentlyIgnoresMissingAttachmentFile() {
        Message message = message(10L, "/api/attachments/already-gone.png");
        when(messageRepository.findById(10L)).thenReturn(Optional.of(message));

        assertDoesNotThrow(() -> imageGenerationService.deleteMessage(20L, 10L));
        assertTrue(message.isDeleted());
    }

    private ImageGenerationService imageGenerationService(GeneratedImageFileService generatedImageFileService) {
        return new ImageGenerationService(
                mock(LlmClient.class),
                mock(ModelProviderService.class),
                sessionService,
                messageRepository,
                attachmentRepository,
                mock(ChatService.class),
                mock(ConversationTitleService.class),
                mock(BillingService.class),
                mock(ImageGenerationQueueService.class),
                mock(AppUserRepository.class),
                generatedImageFileService,
                attachmentFileService,
                mock(SessionProviderResolver.class),
                storagePaths);
    }

    private Message message(Long id, String referenceFileUrls) {
        Session session = new Session();
        session.setId(20L);
        Message message = new Message();
        message.setId(id);
        message.setSession(session);
        message.setRole(MessageRole.USER);
        message.setMessageType(MessageType.DRAW_REQUEST);
        message.setReferenceFileUrls(referenceFileUrls);
        return message;
    }

    private Attachment attachment(Message message, String filename, String fileUrl) {
        Attachment attachment = new Attachment();
        attachment.setMessage(message);
        attachment.setFilename(filename);
        attachment.setFileUrl(fileUrl);
        attachments.add(attachment);
        return attachment;
    }

    private Path writeAttachment(String filename) throws Exception {
        Path file = storagePaths.attachmentDir().resolve(filename);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[]{1, 2, 3});
        return file;
    }
}
