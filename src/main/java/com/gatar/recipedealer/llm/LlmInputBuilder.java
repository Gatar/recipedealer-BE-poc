package com.gatar.recipedealer.llm;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.gatar.recipedealer.blob.BlobStore;
import com.gatar.recipedealer.common.Images;
import com.gatar.recipedealer.processing.Capture;
import com.gatar.recipedealer.recipe.RecipeContent;

import tools.jackson.databind.JsonNode;

/**
 * What the LLM sees of a capture: its attachments as native content blocks (images, PDFs) followed by the text the
 * phone already read and a little source metadata. Images larger than {@code maxImageEdge} are downscaled; tall
 * screenshots (up to 20,000 px) are cut into overlapping tiles, because the API would shrink them to an unreadable
 * width. Parts that would push the request over {@code maxRequestBytes} are left out. Images are numbered in their
 * labels, so the model can point at one (the dish photo).
 */
@Component
public class LlmInputBuilder {

    static final Set<String> IMAGE_TYPES = Set.of("image/jpeg", "image/png", "image/gif", "image/webp");
    /** Per image the API takes 10 MB of base64; stay well below. */
    static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    static final int MAX_IMAGES = 100;
    static final int TILE_OVERLAP = 100;

    private static final Logger log = LoggerFactory.getLogger(LlmInputBuilder.class);

    private final BlobStore blobs;
    private final LlmProperties properties;

    /** What is sent for a capture, and where each numbered image comes from. */
    public record Input(List<ClaudeClient.Part> parts, List<SentImage> images) {
    }

    /**
     * Image {@code number} as the model sees it: {@code region} is the part of the original attachment it shows, in
     * the original's pixels; null when the original cannot be decoded (sent as it is).
     */
    public record SentImage(int number, Capture.Attachment attachment, Region region) {
    }

    public record Region(int x, int y, int width, int height) {
    }

    record Prepared(ClaudeClient.Image image, Region region) {
    }

    public LlmInputBuilder(BlobStore blobs, LlmProperties properties) {
        this.blobs = blobs;
        this.properties = properties;
    }

    /** Cheap check without reading blobs: is there anything an LLM could read? */
    public boolean hasInput(Capture capture) {
        return capture.attachments().stream().anyMatch(this::usable) || !texts(capture).isEmpty();
    }

    private boolean usable(Capture.Attachment attachment) {
        return isPdf(attachment) ? base64Size(attachment.sizeBytes()) <= properties.maxRequestBytes() : isImage(attachment);
    }

    public Input build(Capture capture) throws IOException {
        return build(capture, false);
    }

    /** @param withSourceKind name the source kind in the metadata ({@link RecipePrompt.Variant#sourceKind()}) */
    public Input build(Capture capture, boolean withSourceKind) throws IOException {
        List<ClaudeClient.Part> parts = new ArrayList<>();
        List<SentImage> sent = new ArrayList<>();
        long budget = properties.maxRequestBytes() - 200_000;
        int imageCount = 0;
        for (Capture.Attachment attachment : capture.attachments()) {
            byte[] bytes;
            if (isPdf(attachment)) {
                if (base64Size(attachment.sizeBytes()) > budget) {
                    log.info("Capture {}: PDF {} ({} bytes) does not fit into one request, left out", capture.id(),
                            attachment.name(), attachment.sizeBytes());
                    continue;
                }
                bytes = read(attachment);
                parts.add(new ClaudeClient.Text("Document " + attachment.name() + ":"));
                parts.add(new ClaudeClient.Pdf(bytes));
                budget -= base64Size(bytes.length);
            } else if (isImage(attachment)) {
                List<Prepared> images = images(capture, attachment, read(attachment));
                for (int i = 0; i < images.size(); i++) {
                    ClaudeClient.Image image = images.get(i).image();
                    long size = base64Size(image.data().length);
                    if (size > budget || imageCount >= MAX_IMAGES) {
                        log.info("Capture {}: image {} left out (request size or image count limit)", capture.id(),
                                attachment.name());
                        break;
                    }
                    imageCount++;
                    String label = images.size() == 1 ? "Image " + imageCount + ", " + attachment.name() + ":"
                            : "Image " + imageCount + ", " + attachment.name() + ", part " + (i + 1) + " of "
                              + images.size() + " (top to bottom, parts overlap slightly):";
                    parts.add(new ClaudeClient.Text(label));
                    parts.add(image);
                    sent.add(new SentImage(imageCount, attachment, images.get(i).region()));
                    budget -= size;
                }
            }
        }
        StringBuilder text = new StringBuilder();
        for (String section : texts(capture)) {
            text.append(section).append("\n\n");
        }
        if (text.length() > properties.maxTextChars()) {
            text.setLength(properties.maxTextChars());
            text.append("\n[text truncated]\n\n");
        }
        text.append("Extract the recipe from the source above.");
        parts.add(new ClaudeClient.Text(metadata(capture, withSourceKind) + text));
        return new Input(parts, sent);
    }

    private static String metadata(Capture capture, boolean withSourceKind) {
        JsonNode source = capture.body().path("source");
        StringBuilder metadata = new StringBuilder("Source type: ").append(source.path("type").asString("unknown")).append('\n');
        if (withSourceKind) {
            metadata.append("Source kind: ").append(sourceKind(capture)).append('\n');
        }
        appendIfPresent(metadata, "URL", source.path("url"));
        appendIfPresent(metadata, "Site", source.path("siteName"));
        appendIfPresent(metadata, "Page title", capture.body().path("raw").path("web").path("title"));
        return metadata.append('\n').toString();
    }

    private static final java.util.regex.Pattern HOST = java.util.regex.Pattern.compile("^https?://([^/:?#]+)",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final List<String> SOCIAL_HOSTS = List.of("instagram.com", "facebook.com", "fb.watch", "fb.com",
            "tiktok.com", "youtu.be");
    private static final List<String> AI_CHAT_HOSTS = List.of("chatgpt.com", "chat.openai.com", "gemini.google.com",
            "g.co", "claude.ai", "perplexity.ai", "copilot.microsoft.com", "grok.com", "chat.deepseek.com",
            "chat.mistral.ai");

    /** A shared AI-chat conversation (ChatGPT, Gemini, Claude, …). */
    public static boolean aiChat(Capture capture) {
        return "AI chat".equals(sourceKind(capture));
    }

    /** The kind the prompt's source rules name, from the source type and the address's host. */
    static String sourceKind(Capture capture) {
        JsonNode source = capture.body().path("source");
        String type = source.path("type").asString("");
        String url = source.path("url").asString("");
        var matcher = HOST.matcher(url);
        String host = matcher.find() ? matcher.group(1).toLowerCase(java.util.Locale.ROOT) : "";
        if (on(host, SOCIAL_HOSTS)
                || on(host, List.of("youtube.com")) && url.matches("(?i).*youtube\\.com/(shorts/|watch\\?|live/).*")) {
            return "Social video";
        }
        if (on(host, AI_CHAT_HOSTS) && !"g.co".equals(host) || "g.co".equals(host) && url.contains("/gemini/")) {
            return "AI chat";
        }
        return switch (type) {
            case "WEB" -> "Web page";
            case "TEXT" -> "Shared text";
            case "IMAGE" -> "Photos or screenshots";
            case "PDF" -> "PDF document";
            case "MANUAL" -> "Typed in by the user";
            default -> "Other";
        };
    }

    private static boolean on(String host, List<String> domains) {
        return domains.stream().anyMatch(domain -> host.equals(domain) || host.endsWith("." + domain));
    }

    private static void appendIfPresent(StringBuilder target, String label, JsonNode value) {
        if (value.isString() && !value.asString().isBlank()) {
            target.append(label).append(": ").append(value.asString().strip()).append('\n');
        }
    }

    /** Text the phone read from the source, each with what it is. */
    static List<String> texts(Capture capture) {
        JsonNode raw = capture.body().path("raw");
        List<String> sections = new ArrayList<>();
        addSection(sections, "Text shared to the app", raw.path("text"));
        addSection(sections, "Text layer of the PDF", raw.path("pdfText"));
        addSection(sections, "Text recognized by the phone (OCR, may contain errors)", raw.path("ocr").path("text"));
        addSection(sections, "Readable text of the web page", raw.path("web").path("readableText"));
        // the page's structured data (JSON-LD, microdata, recipe plugins): readable text often leaves the recipe card out
        String found = phoneRecipe(capture.recipe());
        if (!found.isEmpty()) {
            sections.add("Recipe fields the phone extracted from the page (structured data or its own heuristics; may be "
                    + "incomplete):\n" + found);
        }
        return sections;
    }

    /** The phone's recipe as text; empty without ingredients and steps (e.g. a photo the phone did not structure). */
    static String phoneRecipe(JsonNode recipe) {
        List<String> ingredients = RecipeContent.ingredientLines(recipe);
        List<String> steps = RecipeContent.stepLines(recipe);
        if (ingredients.isEmpty() && steps.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        String title = RecipeContent.title(recipe);
        if (title != null) {
            text.append("Title: ").append(title).append('\n');
        }
        appendIfPresent(text, "Servings", recipe.path("servings").path("text"));
        appendLines(text, "Ingredients", ingredients);
        appendLines(text, "Steps", steps);
        List<String> notes = new ArrayList<>();
        recipe.path("notes").forEach(note -> {
            if (note.isString() && !note.asString().isBlank()) {
                notes.add(note.asString().strip());
            }
        });
        appendLines(text, "Notes", notes);
        return text.toString().strip();
    }

    private static void appendLines(StringBuilder text, String heading, List<String> lines) {
        if (!lines.isEmpty()) {
            text.append(heading).append(":\n");
            lines.forEach(line -> text.append("- ").append(line).append('\n'));
        }
    }

    private static void addSection(List<String> sections, String label, JsonNode value) {
        if (value.isString() && !value.asString().isBlank()) {
            sections.add(label + ":\n" + value.asString().strip());
        }
    }

    byte[] read(Capture.Attachment attachment) throws IOException {
        try (InputStream in = blobs.open(attachment.blobSha256())) {
            return in.readAllBytes();
        }
    }

    /** The original when it is within the limits, else a downscaled JPEG or JPEG tiles; none if it cannot be used. */
    List<Prepared> images(Capture capture, Capture.Attachment attachment, byte[] bytes) throws IOException {
        String mediaType = attachment.mediaType().toLowerCase(java.util.Locale.ROOT);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
        if (image == null) {
            // ImageIO cannot decode it (e.g. WebP): send it as it is if the API takes it.
            if (IMAGE_TYPES.contains(mediaType) && bytes.length <= MAX_IMAGE_BYTES) {
                return List.of(new Prepared(new ClaudeClient.Image(mediaType, bytes), null));
            }
            log.info("Capture {}: image {} ({}) cannot be decoded, left out", capture.id(), attachment.name(), mediaType);
            return List.of();
        }
        int max = properties.maxImageEdge();
        int width = image.getWidth();
        int height = image.getHeight();
        Region whole = new Region(0, 0, width, height);
        if (width <= max && height <= max && bytes.length <= MAX_IMAGE_BYTES && IMAGE_TYPES.contains(mediaType)) {
            return List.of(new Prepared(new ClaudeClient.Image(mediaType, bytes), whole));
        }
        if (height > 2L * width && height > max) {
            double factor = Math.min(1.0, (double) max / width);
            BufferedImage scaled = Images.scale(image, factor);
            List<Prepared> tiles = new ArrayList<>();
            int tileHeight = max;
            for (int top = 0; ; top += tileHeight - TILE_OVERLAP) {
                int bottom = Math.min(scaled.getHeight(), top + tileHeight);
                int originalTop = (int) Math.round(top / factor);
                int originalBottom = Math.min(height, (int) Math.round(bottom / factor));
                tiles.add(new Prepared(new ClaudeClient.Image("image/jpeg",
                        Images.jpeg(scaled.getSubimage(0, top, scaled.getWidth(), bottom - top))),
                        new Region(0, originalTop, width, originalBottom - originalTop)));
                if (bottom >= scaled.getHeight()) {
                    break;
                }
            }
            return tiles;
        }
        return List.of(new Prepared(new ClaudeClient.Image("image/jpeg", Images.jpeg(Images.fit(image, max))), whole));
    }

    private static boolean isPdf(Capture.Attachment attachment) {
        return "pdf".equals(attachment.role()) || "application/pdf".equalsIgnoreCase(attachment.mediaType());
    }

    private static boolean isImage(Capture.Attachment attachment) {
        return ("image".equals(attachment.role()) || "screenshot".equals(attachment.role()))
                && attachment.mediaType() != null && attachment.mediaType().toLowerCase(java.util.Locale.ROOT).startsWith("image/");
    }

    static long base64Size(long bytes) {
        return (bytes + 2) / 3 * 4;
    }
}
