package com.gatar.recipedealer.capture;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.blob.BlobRef;
import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.capture.CaptureRepository.NewAttachment;
import com.gatar.recipedealer.capture.CaptureRepository.NewCapture;
import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.plan.Limits;
import com.gatar.recipedealer.processing.JobQueue;
import com.gatar.recipedealer.web.ApiException;

import jakarta.servlet.http.Part;
import tools.jackson.databind.JsonNode;

/**
 * Stores a capture: validate, write all blobs, then one transaction for the capture rows. A crash between the
 * two steps leaves only orphan blobs, never rows pointing to missing blobs. The same transaction enqueues processing.
 * A new capture is refused over the server's size limits (JSON part, pages) and over the household's captures per
 * day; an upload of a stored capture is accepted again without checks (the phone retries).
 */
@Service
public class CaptureIngestService {

    public static final String CAPTURE_PART = "capture";

    private static final Logger log = LoggerFactory.getLogger(CaptureIngestService.class);

    private final CaptureSchemaValidator validator;
    private final BlobStore blobs;
    private final CaptureRepository captures;
    private final JobQueue jobs;
    private final TransactionTemplate tx;
    private final Limits limits;
    private final JdbcClient jdbc;
    private final int maxBodyBytes;
    private final int maxPages;

    public CaptureIngestService(CaptureSchemaValidator validator, BlobStore blobs, CaptureRepository captures,
                                JobQueue jobs, TransactionTemplate tx, Limits limits, JdbcClient jdbc,
                                @Value("${recipedealer.captures.max-body-bytes:1048576}") int maxBodyBytes,
                                @Value("${recipedealer.captures.max-pages:10}") int maxPages) {
        this.limits = limits;
        this.jdbc = jdbc;
        this.maxBodyBytes = maxBodyBytes;
        this.maxPages = maxPages;
        this.validator = validator;
        this.blobs = blobs;
        this.captures = captures;
        this.jobs = jobs;
        this.tx = tx;
    }

    /** @return true if the capture was created, false if it already existed (the stored one wins) */
    /** @param translateTo ISO 639 code a new recipe from the capture is translated into, or null */
    public boolean ingest(UUID captureId, Collection<Part> parts, DevicePrincipal device, String translateTo)
            throws IOException {
        Map<String, Part> byName = new LinkedHashMap<>();
        for (Part part : parts) {
            if (byName.putIfAbsent(part.getName(), part) != null) {
                throw new InvalidCaptureException("duplicate part '" + part.getName() + "'");
            }
        }
        Part capturePart = byName.remove(CAPTURE_PART);
        if (capturePart == null) {
            throw new InvalidCaptureException("missing part '" + CAPTURE_PART + "'");
        }
        byte[] body;
        try (InputStream in = capturePart.getInputStream()) {
            body = in.readNBytes(maxBodyBytes + 1);
        }
        if (body.length > maxBodyBytes) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "capture_too_large",
                    "the capture part is larger than " + maxBodyBytes + " bytes");
        }

        if (alreadyStored(captureId, body, device.householdId())) {
            return false;
        }

        JsonNode json = validator.validate(body);
        if (!captureId.toString().equalsIgnoreCase(json.path("captureId").asString())) {
            throw new InvalidCaptureException("captureId in the body does not match the URL");
        }
        List<JsonNode> declared = declaredAttachments(json, byName);
        int pages = pages(declared, byName);
        if (pages > maxPages) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "too_many_pages", "the capture has " + pages
                    + " pages (PDF pages and photos together); at most " + maxPages + " per capture");
        }
        requireDailyRoom(device.householdId(), false);

        BlobRef bodyBlob = blobs.put(new ByteArrayInputStream(body));
        List<NewAttachment> attachments = new ArrayList<>();
        for (JsonNode attachment : declared) {
            Part part = byName.get(attachment.get("name").asString());
            BlobRef blob;
            try (InputStream in = part.getInputStream()) {
                blob = blobs.put(in);
            }
            attachments.add(new NewAttachment(part.getName(), attachment.get("role").asString(),
                    attachment.get("mimeType").asString(), part.getSubmittedFileName(), blob,
                    intOrNull(attachment.get("width")), intOrNull(attachment.get("height"))));
        }

        JsonNode source = json.get("source");
        var capture = new NewCapture(captureId, OffsetDateTime.parse(json.get("capturedAt").asString()),
                device.householdId(), device.personId(), device.deviceId(), json.get("schemaVersion").asInt(), bodyBlob, body,
                source.get("type").asString(), textOrNull(source.get("url")), attachments, translateTo);
        Boolean created = tx.execute(status -> {
            if (captures.findStored(captureId).isEmpty()) {
                requireDailyRoom(device.householdId(), true);
            }
            boolean inserted = captures.insert(capture);
            if (inserted) {
                jobs.enqueue(captureId);
            }
            return inserted;
        });
        if (!Boolean.TRUE.equals(created)) {
            // Lost a race with a concurrent upload of the same capture.
            alreadyStored(captureId, body, device.householdId());
            return false;
        }
        log.info("Accepted capture {} ({}, {} attachments) from device {}", captureId, capture.sourceType(),
                attachments.size(), device.deviceId());
        return true;
    }

    /**
     * 429 {@code too_many_captures} when the household received as many captures within 24 hours as its plan allows
     * (the phone retries later). With {@code lock} the household row is locked, so parallel uploads cannot overshoot.
     */
    private void requireDailyRoom(UUID householdId, boolean lock) {
        if (lock) {
            jdbc.sql("SELECT id FROM household WHERE id = :id FOR UPDATE").param("id", householdId).query().listOfRows();
        }
        Long max = limits.effective(householdId).count(Limit.CAPTURES_PER_DAY);
        if (max == null) {
            return;
        }
        int recent = jdbc.sql("SELECT count(*) FROM capture WHERE household_id = :id AND received_at > now() - interval '24 hours'")
                .param("id", householdId).query(Integer.class).single();
        if (recent >= max) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_captures",
                    "the household sent " + recent + " captures within 24 hours, at most " + max + "; try again later");
        }
    }

    /** Pages of the declared attachments: every page of a PDF, one per photo or screenshot. */
    private static int pages(List<JsonNode> declared, Map<String, Part> parts) throws IOException {
        int pages = 0;
        for (JsonNode attachment : declared) {
            Part part = parts.get(attachment.get("name").asString());
            pages += "pdf".equals(attachment.get("role").asString()) ? pdfPages(part) : 1;
        }
        return pages;
    }

    /** A PDF the server cannot open (damaged, password-protected) counts as one page; processing deals with it. */
    private static int pdfPages(Part part) throws IOException {
        try (InputStream in = part.getInputStream();
             PDDocument document = Loader.loadPDF(new RandomAccessReadBuffer(in))) {
            return document.getNumberOfPages();
        } catch (IOException e) {
            log.info("Could not count the pages of PDF attachment '{}': {}", part.getName(), e.getMessage());
            return 1;
        }
    }

    /** 409 {@code capture_id_taken} when another household already stored a capture with this id. */
    private boolean alreadyStored(UUID captureId, byte[] body, UUID householdId) {
        return captures.findStored(captureId).map(stored -> {
            if (!stored.householdId().equals(householdId)) {
                throw ApiException.conflict("capture_id_taken", "capture id " + captureId + " is already used");
            }
            String storedSha = stored.bodySha256();
            String newSha = Hashing.sha256Hex(body);
            if (!storedSha.equals(newSha)) {
                log.warn("Capture {} uploaded again with a different body (stored {}, new {}); keeping the stored one",
                        captureId, storedSha, newSha);
            }
            return true;
        }).orElse(false);
    }

    /** Every declared attachment needs exactly one part with its name, and every extra part must be declared. */
    private static List<JsonNode> declaredAttachments(JsonNode json, Map<String, Part> parts) {
        List<JsonNode> declared = new ArrayList<>();
        var names = new LinkedHashSet<String>();
        List<String> problems = new ArrayList<>();
        for (JsonNode attachment : json.get("attachments")) {
            String name = attachment.get("name").asString();
            if (!names.add(name)) {
                problems.add("attachment '" + name + "' is declared twice");
            } else if (!parts.containsKey(name)) {
                problems.add("attachment '" + name + "' has no matching part");
            } else {
                declared.add(attachment);
            }
        }
        for (String partName : parts.keySet()) {
            if (!names.contains(partName)) {
                problems.add("part '" + partName + "' is not declared in attachments");
            }
        }
        if (!problems.isEmpty()) {
            throw new InvalidCaptureException(problems);
        }
        return declared;
    }

    private static Integer intOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asInt();
    }

    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asString();
    }
}
