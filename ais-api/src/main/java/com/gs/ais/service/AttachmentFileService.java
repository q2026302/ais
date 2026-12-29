package com.gs.ais.service;

import com.gs.ais.config.StoragePaths;
import com.gs.ais.model.entity.Attachment;
import com.gs.ais.model.entity.Message;
import com.gs.ais.repository.AttachmentRepository;
import com.gs.ais.repository.MessageRepository;
import com.gs.ais.util.ReferenceFileUrls;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class AttachmentFileService {

    private static final Logger log = LoggerFactory.getLogger(AttachmentFileService.class);
    private static final String ATTACHMENT_URL_PREFIX = "/api/attachments/";

    private final AttachmentRepository attachmentRepository;
    private final MessageRepository messageRepository;
    private final GeneratedImageFileService generatedImageFileService;
    private final Path attachmentDir;

    public AttachmentFileService(AttachmentRepository attachmentRepository,
                                 MessageRepository messageRepository,
                                 GeneratedImageFileService generatedImageFileService,
                                 StoragePaths storagePaths) {
        this.attachmentRepository = attachmentRepository;
        this.messageRepository = messageRepository;
        this.generatedImageFileService = generatedImageFileService;
        this.attachmentDir = storagePaths.attachmentDir().toAbsolutePath().normalize();
    }

    public void deleteAttachmentsForMessages(Collection<? extends Message> messages,
                                             Collection<Long> excludingMessageIds) {
        LinkedHashSet<String> filenames = new LinkedHashSet<>();
        for (Message message : messages) {
            if (message.getId() != null) {
                for (Attachment attachment : attachmentRepository.findByMessageId(message.getId())) {
                    addFilename(filenames, attachment.getFilename());
                }
            }
            addReferenceFilenames(filenames, message);
        }
        deleteIfUnreferenced(filenames, excludingMessageIds);
    }

    public void deleteAttachmentsForMessage(Message message,
                                            Collection<Attachment> attachments,
                                            Collection<Long> excludingMessageIds) {
        LinkedHashSet<String> filenames = new LinkedHashSet<>();
        for (Attachment attachment : attachments) {
            addFilename(filenames, attachment.getFilename());
        }
        addReferenceFilenames(filenames, message);
        deleteIfUnreferenced(filenames, excludingMessageIds);
    }

    public void deleteAttachmentsForMessage(Message message, Collection<Long> excludingMessageIds) {
        LinkedHashSet<String> filenames = new LinkedHashSet<>();
        if (message.getId() != null) {
            for (Attachment attachment : attachmentRepository.findByMessageId(message.getId())) {
                addFilename(filenames, attachment.getFilename());
            }
        }
        addReferenceFilenames(filenames, message);
        deleteIfUnreferenced(filenames, excludingMessageIds);
    }

    private void deleteIfUnreferenced(Collection<String> filenames, Collection<Long> excludingMessageIds) {
        if (filenames.isEmpty()) {
            return;
        }
        Set<Long> excludedIds = excludingMessageIds.stream().filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        List<String> survivingReferenceValues = messageRepository.findMessagesWithReferenceFileUrls().stream()
                .filter(message -> message.getId() == null || !excludedIds.contains(message.getId()))
                .map(Message::getReferenceFileUrls)
                .toList();

        for (String filename : filenames) {
            String fileUrl = ATTACHMENT_URL_PREFIX + filename;
            boolean referencedByAttachmentRecord = attachmentRepository.findByFilename(filename).stream()
                    .anyMatch(attachment -> attachment.getMessage() == null
                            || attachment.getMessage().getId() == null
                            || !excludedIds.contains(attachment.getMessage().getId()))
                    || attachmentRepository.findByFileUrl(fileUrl).stream()
                    .anyMatch(attachment -> attachment.getMessage() == null
                            || attachment.getMessage().getId() == null
                            || !excludedIds.contains(attachment.getMessage().getId()));
            if (referencedByAttachmentRecord
                    || ReferenceFileUrls.containsPath(survivingReferenceValues, fileUrl)
                    || generatedImageFileService.isReferencedByFavorites(fileUrl)) {
                continue;
            }

            Path file = attachmentDir.resolve(filename).normalize();
            if (!file.startsWith(attachmentDir)) {
                continue;
            }
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                log.warn("Failed to delete attachment file {}: {}", file, e.getMessage());
            }
        }
    }

    private static void addFilename(Collection<String> filenames, String filename) {
        if (filename != null && !filename.isBlank()) {
            filenames.add(filename);
        }
    }

    private static void addReferenceFilenames(Collection<String> filenames, Message message) {
        for (String reference : ReferenceFileUrls.split(message.getReferenceFileUrls())) {
            addFilename(filenames, attachmentFilename(reference));
        }
    }

    private static String attachmentFilename(String referenceFileUrl) {
        String path = ReferenceFileUrls.stripQuery(referenceFileUrl);
        if (path == null || !path.startsWith(ATTACHMENT_URL_PREFIX)) {
            return null;
        }
        String filename = path.substring(ATTACHMENT_URL_PREFIX.length());
        if (filename.isBlank() || filename.contains("/") || filename.contains("\\") || filename.contains("..")) {
            return null;
        }
        return filename;
    }
}
