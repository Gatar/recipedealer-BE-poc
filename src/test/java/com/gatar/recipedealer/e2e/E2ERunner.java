package com.gatar.recipedealer.e2e;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.imageio.ImageIO;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Black-box API checks against a running server: the release test campaign's server part (meta-repo
 * {@code docs/release-tests.md}, §5). Each check has the id of the plan's catalogue (B0-xx = P0, B1-xx = P1, …) and
 * runs on its own: a failed check is recorded and the next one goes on; a check whose prerequisite failed is
 * skipped. Everything happens in fresh households named {@code e2e <time> <label>}, purged at the end (and at the
 * start of the next run).
 *
 * <p>Used by {@link StageE2ETest} (stage, opt-in) and {@link E2ESelfTest} (the local Testcontainers app, so the
 * suite itself is checked in every build). Never point it at production: it creates and deletes households.
 *
 * <p>It never sends wrong admin credentials (the admin rate limit is global: five failures lock every admin call for
 * an hour, the regression job included) and makes at most one failed attempt per login kind (pairing code, e-mail
 * code, restore key, deletion link), well below the per-address limits.
 */
public final class E2ERunner {

    static final String HOUSEHOLD_PREFIX = "e2e ";
    private static final Path FIXTURE = Path.of("regression/cases/web-jsonld-szarlotka/capture.json");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Titles far apart, so parallel captures do not find each other as similar recipes. */
    private static final List<String> DISHES = List.of("Bigos myśliwski", "Pierogi ruskie", "Gulasz węgierski",
            "Sernik krakowski", "Rosół z kury", "Kotlet schabowy", "Placki ziemniaczane", "Barszcz czerwony",
            "Gołąbki w sosie", "Kopytka z masłem");

    /**
     * Run options. {@code processJobs} runs queued jobs where the server has no worker, {@code decideNew} decides NEW
     * where the server does not do it by itself (both: the local app, whose integration tests switch auto-NEW off).
     */
    public record Options(String label, Runnable processJobs, boolean decideNew, String reviewEmail,
            String reviewCode, Duration captureTimeout) {
    }

    /** One check's outcome. */
    public record Result(String id, String priority, String title, String status, String detail, long millis) {
    }

    private final String base;
    private final String adminAuth;
    private final Options options;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final List<Result> results = new ArrayList<>();
    private final Set<String> failed = new HashSet<>();
    private final String run = UUID.randomUUID().toString().substring(0, 8);

    // shared state between checks
    private final List<String> households = new ArrayList<>();
    private Account a1;
    private Account a2;
    private Account b1;
    private String emailA;
    private UUID captureA;
    private String recipeA;
    private String blobA;
    private String householdA;

    public E2ERunner(String base, String adminUser, String adminPassword, Options options) {
        this.base = base.replaceAll("/+$", "");
        this.adminAuth = "Basic " + Base64.getEncoder()
                .encodeToString((adminUser + ":" + adminPassword).getBytes(StandardCharsets.UTF_8));
        this.options = options;
    }

    record Account(String auth, String personId, String deviceId, String householdId) {
    }

    record Resp(int status, byte[] bytes, HttpResponse<byte[]> raw) {
        String text() {
            return new String(bytes, StandardCharsets.UTF_8);
        }

        JsonNode json() {
            return bytes.length == 0 ? JSON.createObjectNode() : JSON.readTree(bytes);
        }

        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        String error() {
            try {
                return json().path("error").asString("");
            } catch (RuntimeException e) {
                return "";
            }
        }

        @Override
        public String toString() {
            String body = text();
            return "HTTP " + status + " " + (body.length() > 300 ? body.substring(0, 300) + "…" : body);
        }
    }

    // --- the run ---

    public List<Result> run() {
        check("B0-00", "P0", "Cleanup of earlier e2e households", List.of(), this::purgeOldHouseholds);
        check("B0-01", "P0", "Client config without token, health", List.of(), this::clientConfigAndHealth);
        check("B0-02", "P0", "Authentication required (no / bad / revoked token, admin without credentials)",
                List.of(), this::authenticationRequired);
        check("B0-03", "P0", "Login: e-mail code start / wrong code, ticket, new household with samples", List.of(),
                this::loginAndFound);
        check("B0-04", "P0", "Google Play reviewers' login (switch off / on)", List.of(), this::reviewLogin);
        check("B0-06", "P0", "Capture upload → done → recipe; idempotent re-upload", List.of("B0-03"),
                this::captureToRecipe);
        check("B1-08", "P1", "Pairing code, preview, join, rename household / device, persons", List.of("B0-03"),
                this::pairing);
        check("B0-05", "P0", "Household isolation: another household's ids are 404 / taken", List.of("B0-06"),
                this::isolation);
        check("B0-07", "P0", "Sync feed paging, bad cursor, incremental cursor", List.of("B0-06"), this::syncFeed);
        check("B1-04", "P1", "Blobs: upload photo, get, 304, invalid image", List.of("B0-06"), this::blobs);
        check("B0-08", "P0", "Edit: lock, If-Match (weak ETag), 412 / 428 / 409, conflict between devices, 304",
                List.of("B0-06", "B1-08", "B1-04"), this::editWithLock);
        check("B1-01", "P1", "Captures: inbox, extracted, decision UPDATE via candidates, retry / delete refused",
                List.of("B0-08"), this::capturesAndDecision);
        check("B1-02", "P1", "Recipes: search with a typo, candidates, revisions, extraction stats",
                List.of("B0-06"), this::recipeQueries);
        check("B1-03", "P1", "Tags: catalog CRUD, recipe tags, unknown tag, rename and delete in use",
                List.of("B0-06"), this::tags);
        check("B1-06", "P1", "Transcription request validation, dish image report on a photo recipe",
                List.of("B1-04"), this::transcriptionAndDishReport);
        check("B1-07", "P1", "Crash reports: anonymous, with token, bad token, invalid, too large, admin list",
                List.of("B0-03"), this::crashReports);
        check("B1-09", "P1", "Rights: member vs owner, owner confirmation, handover, backup login",
                List.of("B1-08"), this::rights);
        check("B1-10", "P1", "Restore keys: options, bad credential", List.of("B0-03"), this::restoreKeys);
        check("B1-11", "P1", "Limits: recipe limit waits and continues, capture part over 1 MiB",
                List.of("B0-06"), this::limits);
        check("B0-09", "P0", "Deletion: leave, disconnect, delete device, admin revoke, delete household + restore, website link",
                List.of("B1-08"), this::deletion);
        check("B0-10", "P0", "Household export ZIP, second export refused", List.of("B0-06"), this::export);
        check("B2-01", "P2", "Admin endpoints: 401 without credentials, 200 with", List.of(), this::adminEndpoints);
        check("B2-04", "P2", "Error format on bad input, never 5xx", List.of("B0-03"), this::errorFormat);
        check("B2-05", "P2", "Unknown route: 404 without not_found", List.of("B0-03"), this::unknownRoute);
        check("B2-06", "P2", "Client switch socialVideoMedia off / on", List.of(), this::clientSwitch);
        check("B3-01", "P3", "10 parallel captures in one household all end done", List.of("B0-05"),
                this::parallelCaptures);
        check("B9-99", "P0", "Purge of this run's households", List.of(), this::purgeOwnHouseholds);
        return results;
    }

    @FunctionalInterface
    interface Check {
        String run() throws Exception;
    }

    private void check(String id, String priority, String title, List<String> needs, Check check) {
        long start = System.nanoTime();
        List<String> blocked = needs.stream().filter(failed::contains).toList();
        if (!blocked.isEmpty()) {
            failed.add(id);
            results.add(new Result(id, priority, title, "SKIP", "blocked by " + String.join(", ", blocked), 0));
            return;
        }
        try {
            String note = check.run();
            boolean skipped = note != null && note.startsWith("SKIP:");
            results.add(new Result(id, priority, title, skipped ? "SKIP" : "PASS",
                    skipped ? note.substring(5).trim() : (note == null ? "" : note), elapsed(start)));
        } catch (Throwable e) {
            failed.add(id);
            String detail = e.getMessage() == null ? e.toString() : e.getMessage();
            results.add(new Result(id, priority, title, "FAIL", detail, elapsed(start)));
        }
    }

    private static long elapsed(long start) {
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    // --- checks ---

    private String purgeOldHouseholds() throws Exception {
        int purged = 0;
        for (JsonNode h : ok(admin("GET", "/v1/admin/households", null), 200).json()) {
            if (h.path("name").asString("").startsWith(HOUSEHOLD_PREFIX)) {
                status(admin("POST", "/v1/admin/households/" + h.path("householdId").asString() + "/purge", null),
                        204, 404);
                purged++;
            }
        }
        return purged + " purged";
    }

    private String clientConfigAndHealth() throws Exception {
        JsonNode config = ok(send("GET", "/v1/client-config", null, null, null), 200).json();
        expect(config.path("socialVideoMedia").isBoolean() && config.path("crashReports").isBoolean()
                        && config.path("feedback").isBoolean(),
                "client-config booleans: " + config);
        ok(send("GET", "/v1/client-config", "Bearer rd_invalid", null, null), 200);
        Resp health = send("GET", "/v1/health", null, null, null);
        error(health, 401, "unauthorized");
        return "socialVideoMedia=" + config.path("socialVideoMedia") + ", crashReports=" + config.path("crashReports");
    }

    private String authenticationRequired() throws Exception {
        List<String> paths = List.of("/v1/me", "/v1/recipes", "/v1/captures", "/v1/tags", "/v1/household/persons",
                "/v1/recipes/search?q=x", "/v1/health");
        for (String path : paths) {
            error(send("GET", path, null, null, null), 401, "unauthorized");
            error(send("GET", path, "Bearer rd_invalid", null, null), 401, "unauthorized");
        }
        error(send("POST", "/v1/household/export", null, null, null), 401, "unauthorized");
        // admin without any Authorization header: 401, and it does not count against the admin limit
        error(send("GET", "/v1/admin/overview", null, null, null), 401, "unauthorized");
        return paths.size() + " endpoints, admin (a revoked device: B0-09)";
    }

    private String loginAndFound() throws Exception {
        emailA = address("a");
        status(send("POST", "/v1/auth/email/start", null, json("email", emailA), null), 202);
        error(send("POST", "/v1/auth/email/verify", null, json("email", emailA, "code", "000000"), null), 403,
                "invalid_code");
        error(send("POST", "/v1/auth/email/start", null, json("email", "not-an-address"), null), 400,
                "invalid_request");
        a1 = found("a", "Owner A");
        householdA = a1.householdId;
        JsonNode me = ok(send("GET", "/v1/me", a1.auth, null, null), 200).json();
        expect(me.path("owner").asBoolean(), "founder is owner: " + me);
        expect(me.path("ownerConfirmedUntil").isString(), "owner session is confirmed: " + me);
        JsonNode health = ok(send("GET", "/v1/health", a1.auth, null, null), 200).json();
        expect("ok".equals(health.path("status").asString()), "health body: " + health);
        int samples = 0;
        for (JsonNode item : ok(send("GET", "/v1/recipes?limit=500", a1.auth, null, null), 200).json().path("items")) {
            samples += item.path("sample").asBoolean(false) ? 1 : 0;
        }
        expect(samples > 0, "new household has sample recipes");
        return samples + " sample recipes";
    }

    private String reviewLogin() throws Exception {
        JsonNode settings = ok(admin("GET", "/v1/admin/login-settings", null), 200).json();
        if (options.reviewEmail == null || options.reviewCode == null) {
            return "SKIP: reviewer address / code not given to the test (configured on server: "
                    + settings.path("reviewLoginConfigured") + ")";
        }
        expect(settings.path("reviewLoginConfigured").asBoolean(), "server has the reviewers' login configured");
        boolean before = settings.path("reviewLoginEnabled").asBoolean();
        try {
            ok(admin("PATCH", "/v1/admin/login-settings", json("reviewLoginEnabled", false)), 200);
            status(send("POST", "/v1/auth/email/start", null, json("email", options.reviewEmail), null), 202);
            error(send("POST", "/v1/auth/email/verify", null,
                    json("email", options.reviewEmail, "code", options.reviewCode), null), 403, "invalid_code");
            ok(admin("PATCH", "/v1/admin/login-settings", json("reviewLoginEnabled", true)), 200);
            JsonNode ticket = ok(send("POST", "/v1/auth/email/verify", null,
                    json("email", options.reviewEmail, "code", options.reviewCode), null), 200).json();
            expect(ticket.path("ticket").asString("").startsWith("rt_"), "reviewer ticket: " + ticket);
        } finally {
            admin("PATCH", "/v1/admin/login-settings", json("reviewLoginEnabled", before));
        }
        return "switch restored to " + before;
    }

    private String captureToRecipe() throws Exception {
        removeSamples(a1);
        captureA = UUID.randomUUID();
        Resp created = upload(a1, capture(captureA, "https://www.kwestiasmaku.com/przepis/szarlotka", "Szarlotka"));
        status(created, 201);
        JsonNode view = waitForCapture(a1, captureA, "done");
        recipeA = view.path("recipes").path(0).path("recipeId").asString(null);
        expect(recipeA != null, "capture names its recipe: " + view);
        Resp recipe = ok(send("GET", "/v1/recipes/" + recipeA, a1.auth, null, null), 200);
        expect(recipe.header("ETag") != null, "recipe has an ETag");
        String title = recipe.json().path("recipe").path("title").asString("");
        expect(title.toLowerCase(Locale.ROOT).contains("szarlotka"), "recipe title: " + title);
        Resp again = upload(a1, capture(captureA, "https://www.kwestiasmaku.com/przepis/szarlotka", "Szarlotka"));
        status(again, 200);
        return "recipe " + recipeA;
    }

    private String pairing() throws Exception {
        JsonNode code = ok(send("POST", "/v1/household/pairing-codes", a1.auth, null, null), 201).json();
        String value = code.path("code").asString("");
        expect(value.matches("[A-Z2-9]{5}-[A-Z2-9]{5}"), "pairing code format: " + value);
        expect(code.path("url").asString("").contains("/j#"), "pairing url: " + code);
        JsonNode preview = ok(send("POST", "/v1/auth/pair/preview", null, json("code", value.toLowerCase(Locale.ROOT)),
                null), 200).json();
        expect(preview.path("household").path("householdId").asString("").equals(householdA),
                "preview names household A: " + preview);
        error(send("POST", "/v1/auth/pair/preview", null, json("code", "AAAAA-BBBBB"), null), 403,
                "invalid_pairing_code");
        error(send("POST", "/v1/auth/pair", null, json("code", value, "personId", a1.personId, "deviceName", "x"),
                null), 403, "owner_identity_required");
        JsonNode session = ok(send("POST", "/v1/auth/pair", null,
                json("code", value, "personName", "Member", "deviceName", "e2e member phone"), null), 201).json();
        a2 = account(session);
        expect(a2.householdId.equals(householdA), "member joined household A");
        ok(send("PATCH", "/v1/household", a2.auth, json("name", HOUSEHOLD_PREFIX + "A renamed " + run), null), 200);
        JsonNode me = ok(send("PATCH", "/v1/me/device", a2.auth, json("deviceName", "e2e member renamed"), null), 200)
                .json();
        expect("e2e member renamed".equals(me.path("deviceName").asString()), "device renamed: " + me);
        JsonNode persons = ok(send("GET", "/v1/household/persons", a1.auth, null, null), 200).json();
        expect(persons.size() == 2, "two persons: " + persons);
        error(send("PATCH", "/v1/household/devices/" + a1.deviceId, a2.auth, json("name", "nope"), null), 403,
                "owner_confirmation_required");
        return "member " + a2.personId;
    }

    private String isolation() throws Exception {
        b1 = found("b", "Owner B");
        String[] paths = {"/v1/captures/" + captureA, "/v1/captures/" + captureA + "/extracted/0",
                "/v1/recipes/" + recipeA, "/v1/recipes/" + recipeA + "/revisions",
                "/v1/recipes/" + recipeA + "/extraction-stats"};
        for (String path : paths) {
            error(send("GET", path, b1.auth, null, null), 404, "not_found");
        }
        error(send("POST", "/v1/recipes/" + recipeA + "/lock", b1.auth, null, null), 404, "not_found");
        error(send("PUT", "/v1/recipes/" + recipeA + "/tags", b1.auth, json("tags", List.of()), null), 404,
                "not_found");
        error(send("POST", "/v1/recipes/" + recipeA + "/dish-image/report", b1.auth, null, null), 404, "not_found");
        error(send("DELETE", "/v1/captures/" + captureA, b1.auth, null, null), 404, "not_found");
        error(send("DELETE", "/v1/household/persons/" + a1.personId, b1.auth, null, null), 404, "not_found");
        error(send("DELETE", "/v1/household/devices/" + a1.deviceId, b1.auth, null, null), 404, "not_found");
        JsonNode recipeView = ok(send("GET", "/v1/recipes/" + recipeA, a1.auth, null, null), 200).json();
        String thumbnail = recipeView.path("thumbnailBlob").asString(null);
        if (thumbnail != null) {
            error(send("GET", "/v1/blobs/" + thumbnail, b1.auth, null, null), 404, "not_found");
        }
        for (JsonNode item : ok(send("GET", "/v1/recipes?limit=500", b1.auth, null, null), 200).json().path("items")) {
            expect(!recipeA.equals(item.path("recipeId").asString()), "B's sync feed lists A's recipe");
        }
        for (JsonNode hit : ok(send("GET", "/v1/recipes/search?q=szarlotka", b1.auth, null, null), 200).json()) {
            expect(!recipeA.equals(hit.path("recipeId").asString()), "B's search finds A's recipe");
        }
        for (JsonNode hit : ok(send("GET", "/v1/recipes/candidates?url="
                + enc("https://www.kwestiasmaku.com/przepis/szarlotka"), b1.auth, null, null), 200).json()) {
            expect(!recipeA.equals(hit.path("recipeId").asString()), "B's candidates list A's recipe");
        }
        error(upload(b1, capture(captureA, "https://example.org/e2e/" + run, "E2E taken id")), 409,
                "capture_id_taken");
        JsonNode persons = ok(send("GET", "/v1/household/persons", b1.auth, null, null), 200).json();
        expect(persons.size() == 1, "B sees only its own person: " + persons);
        return paths.length + 9 + " checks" + (thumbnail == null ? " (no thumbnail yet: blob not checked)" : "");
    }

    private String syncFeed() throws Exception {
        Set<String> all = new HashSet<>();
        for (JsonNode item : ok(send("GET", "/v1/recipes?limit=500", a1.auth, null, null), 200).json().path("items")) {
            all.add(item.path("recipeId").asString());
        }
        Set<String> paged = new HashSet<>();
        String cursor = null;
        int pages = 0;
        while (true) {
            JsonNode page = ok(send("GET", "/v1/recipes?limit=1" + (cursor == null ? "" : "&cursor=" + enc(cursor)),
                    a1.auth, null, null), 200).json();
            for (JsonNode item : page.path("items")) {
                expect(paged.add(item.path("recipeId").asString()), "duplicate in paged sync: " + item);
            }
            cursor = page.path("nextCursor").asString(cursor);
            if (!page.path("hasMore").asBoolean() || ++pages > 50) {
                break;
            }
        }
        expect(paged.equals(all), "paged sync " + paged + " equals full sync " + all);
        error(send("GET", "/v1/recipes?cursor=garbage", a1.auth, null, null), 400, "invalid_request");
        JsonNode empty = ok(send("GET", "/v1/recipes?cursor=" + enc(cursor), a1.auth, null, null), 200).json();
        expect(empty.path("items").isEmpty(), "nothing new after the last cursor: " + empty);
        ok(send("POST", "/v1/tags/categories", a1.auth, json("name", "e2e-sync", "title", "E2E sync"), null), 200);
        ok(send("POST", "/v1/tags/categories/e2e-sync/tags", a1.auth, json("name", "one", "title", "One"), null), 200);
        ok(send("PUT", "/v1/recipes/" + recipeA + "/tags", a1.auth, json("tags", List.of("e2e-sync:one")), null), 200);
        JsonNode changed = waitForSync(a1, cursor, recipeA);
        expect(changed != null, "tag change of the recipe comes in the incremental sync");
        ok(send("DELETE", "/v1/tags/categories/e2e-sync", a1.auth, null, null), 200);
        return all.size() + " recipes, " + pages + " pages";
    }

    private String blobs() throws Exception {
        Resp uploaded = multipart("POST", "/v1/blobs", a1.auth, List.of(new Part("image", "photo.png", "image/png",
                png(64, 48))), Map.of());
        JsonNode blob = ok(uploaded, 201).json();
        blobA = blob.path("blob").asString();
        expect(("blob:" + blobA).equals(blob.path("ref").asString()), "ref: " + blob);
        expect(blob.path("width").asInt() == 64 && blob.path("height").asInt() == 48, "size kept: " + blob);
        Resp got = ok(send("GET", "/v1/blobs/" + blobA, a1.auth, null, null), 200);
        expect("image/webp".equals(got.header("Content-Type")), "stored as WebP: " + got.header("Content-Type"));
        expect(String.valueOf(got.header("Cache-Control")).contains("immutable"), "immutable cache");
        status(send("GET", "/v1/blobs/" + blobA, a1.auth, null, null, Map.of("If-None-Match", "\"" + blobA + "\"")),
                304);
        error(multipart("POST", "/v1/blobs", a1.auth, List.of(new Part("image", "x.png", "image/png",
                "not an image".getBytes(StandardCharsets.UTF_8))), Map.of()), 400, "invalid_image");
        error(multipart("POST", "/v1/blobs", a1.auth, List.of(new Part("other", "x.png", "image/png", png(8, 8))),
                Map.of()), 400, "invalid_request");
        return "blob " + blobA.substring(0, 12);
    }

    private String editWithLock() throws Exception {
        JsonNode view = ok(send("GET", "/v1/recipes/" + recipeA, a1.auth, null, null), 200).json();
        String head = view.path("headRevisionId").asString();
        status(send("GET", "/v1/recipes/" + recipeA, a1.auth, null, null, Map.of("If-None-Match", "\"" + head + "\"")),
                304);
        ObjectNode recipe = (ObjectNode) view.path("recipe").deepCopy();
        recipe.put("title", "Szarlotka E2E " + run);
        recipe.putArray("images").add("blob:" + blobA);

        JsonNode lock = ok(send("POST", "/v1/recipes/" + recipeA + "/lock", a1.auth, null, null), 201).json();
        String lockId = lock.path("lockId").asString();
        JsonNode conflict = error(send("POST", "/v1/recipes/" + recipeA + "/lock", a2.auth, null, null), 409, "locked")
                .json();
        expect(conflict.path("lockedBy").isString(), "locked names the holder: " + conflict);
        ok(send("PUT", "/v1/recipes/" + recipeA + "/lock/" + lockId, a1.auth, null, null), 200);
        error(send("POST", "/v1/recipes/" + recipeA + "/revisions", a1.auth, recipe, null,
                Map.of("If-Match", "\"" + head + "\"")), 409, "lock_required");
        error(send("POST", "/v1/recipes/" + recipeA + "/revisions", a1.auth, recipe, null,
                Map.of("Lock-Id", lockId)), 428, "if_match_required");
        Resp saved = send("POST", "/v1/recipes/" + recipeA + "/revisions", a1.auth, recipe, null,
                Map.of("Lock-Id", lockId, "If-Match", "W/\"" + head + "\""));
        JsonNode savedView = ok(saved, 201).json();
        String newHead = savedView.path("headRevisionId").asString();
        expect(!newHead.equals(head), "new head");
        expect(blobA.equals(savedView.path("thumbnailBlob").asString(null)), "uploaded photo becomes the thumbnail: "
                + savedView.path("thumbnailBlob"));
        expect("photo".equals(savedView.path("thumbnailKind").asString(null)), "thumbnailKind photo");

        JsonNode lock2 = ok(send("POST", "/v1/recipes/" + recipeA + "/lock", a2.auth, null, null), 201).json();
        error(send("POST", "/v1/recipes/" + recipeA + "/revisions", a2.auth, recipe, null,
                Map.of("Lock-Id", lock2.path("lockId").asString(), "If-Match", "\"" + head + "\"")), 412,
                "head_changed");
        status(send("DELETE", "/v1/recipes/" + recipeA + "/lock/" + lock2.path("lockId").asString(), a2.auth, null,
                null), 204);
        JsonNode lock3 = ok(send("POST", "/v1/recipes/" + recipeA + "/lock", a1.auth, null, null), 201).json();
        status(send("DELETE", "/v1/recipes/" + recipeA + "/lock/" + lock3.path("lockId").asString(), a1.auth, null,
                null), 204);
        return "head " + newHead;
    }

    private String capturesAndDecision() throws Exception {
        ok(send("GET", "/v1/captures", a1.auth, null, null), 200);
        error(send("GET", "/v1/captures?status=bogus", a1.auth, null, null), 400, "invalid_request");
        JsonNode extracted = ok(send("GET", "/v1/captures/" + captureA + "/extracted/0", a1.auth, null, null), 200)
                .json();
        expect(extracted.path("recipe").path("title").isString() && extracted.path("provenance").isObject(),
                "extracted recipe with provenance: " + extracted);
        Resp retry = send("POST", "/v1/captures/" + captureA + "/llm-extraction", a1.auth, null, null);
        if (!(options.decideNew && retry.status == 503)) { // the local app has no Claude key: llm_unavailable first
            error(retry, 409, "not_retryable");
        }
        error(send("DELETE", "/v1/captures/" + captureA, a1.auth, null, null), 409, "capture_applied");
        error(send("DELETE", "/v1/captures/" + UUID.randomUUID(), a1.auth, null, null), 404, "not_found");

        // the same page again: its URL matches the recipe, so the capture waits for the user's decision
        JsonNode candidates = ok(send("GET", "/v1/recipes/candidates?url="
                + enc("https://www.kwestiasmaku.com/przepis/szarlotka"), a1.auth, null, null), 200).json();
        expect(candidates.size() > 0 && recipeA.equals(candidates.path(0).path("recipeId").asString())
                && "URL".equals(candidates.path(0).path("matchReason").asString()), "URL candidate: " + candidates);
        int revisionsBefore = ok(send("GET", "/v1/recipes/" + recipeA + "/revisions", a1.auth, null, null), 200)
                .json().size();
        UUID second = UUID.randomUUID();
        status(upload(a1, capture(second, "https://www.kwestiasmaku.com/przepis/szarlotka", "Szarlotka")), 201);
        JsonNode waiting = waitForCapture(a1, second, "needs_decision");
        boolean inInbox = false;
        for (JsonNode c : ok(send("GET", "/v1/captures", a1.auth, null, null), 200).json()) {
            inInbox |= second.toString().equals(c.path("captureId").asString());
        }
        expect(inInbox, "waiting capture is in the inbox");
        JsonNode decided = ok(send("PUT", "/v1/captures/" + second + "/extracted/0/resolution", a1.auth,
                json("action", "UPDATE", "recipeId", recipeA), null), 200).json();
        if (!"done".equals(decided.path("status").asString())) {
            decided = waitForCapture(a1, second, "done");
        }
        error(send("PUT", "/v1/captures/" + second + "/extracted/0/resolution", a1.auth, json("action", "NEW"), null),
                409, "already_resolved");
        int revisionsAfter = ok(send("GET", "/v1/recipes/" + recipeA + "/revisions", a1.auth, null, null), 200)
                .json().size();
        expect(revisionsAfter == revisionsBefore + 1, "UPDATE adds a revision (" + revisionsBefore + " → "
                + revisionsAfter + ")");
        JsonNode head = ok(send("GET", "/v1/recipes/" + recipeA, a1.auth, null, null), 200).json();
        // the user's own UPDATE decision is an explicit action: it moves the head even over a USER edit
        // (RevisionService); only automatic changes stay proposals
        expect(second.toString().equals(lastCapture(recipeA)), "the decided capture's revision is the head (origin "
                + head.path("origin").asString() + ")");
        return "needs_decision → UPDATE, candidates " + waiting.path("candidates").size();
    }

    private String recipeQueries() throws Exception {
        JsonNode hits = ok(send("GET", "/v1/recipes/search?q=szarltka", a1.auth, null, null), 200).json();
        boolean found = false;
        for (JsonNode hit : hits) {
            found |= recipeA.equals(hit.path("recipeId").asString());
        }
        expect(found, "search with a typo finds the recipe: " + hits);
        JsonNode byTitle = ok(send("GET", "/v1/recipes/candidates?title=Szarlotka", a1.auth, null, null), 200).json();
        expect(byTitle.size() > 0, "title candidates");
        JsonNode revisions = ok(send("GET", "/v1/recipes/" + recipeA + "/revisions", a1.auth, null, null), 200).json();
        boolean oneHead = false;
        for (JsonNode r : revisions) {
            oneHead ^= r.path("head").asBoolean(false);
        }
        expect(oneHead, "exactly one head revision");
        JsonNode stats = ok(send("GET", "/v1/recipes/" + recipeA + "/extraction-stats", a1.auth, null, null), 200)
                .json();
        expect(stats.path("runs").size() > 0, "stats list runs: " + stats.path("totals"));
        error(send("GET", "/v1/recipes/" + UUID.randomUUID(), a1.auth, null, null), 404, "not_found");
        return revisions.size() + " revisions, " + stats.path("runs").size() + " runs";
    }

    private String tags() throws Exception {
        ok(send("POST", "/v1/tags/categories", a1.auth, json("name", "e2e-cat", "title", "E2E kategoria"), null), 200);
        error(send("POST", "/v1/tags/categories", a1.auth, json("name", "e2e-cat", "title", "Again"), null), 409,
                "tag_exists");
        ok(send("POST", "/v1/tags/categories/e2e-cat/tags", a1.auth, json("name", "first", "title", "Pierwszy"), null),
                200);
        error(send("POST", "/v1/tags/categories/missing-cat/tags", a1.auth, json("title", "X"), null), 404,
                "not_found");
        JsonNode tags = ok(send("PUT", "/v1/recipes/" + recipeA + "/tags", a1.auth, json("tags",
                List.of("e2e-cat:first")), null), 200).json();
        expect(tags.path("tags").size() == 1, "recipe tagged: " + tags);
        error(send("PUT", "/v1/recipes/" + recipeA + "/tags", a1.auth, json("tags", List.of("e2e-cat:nope")), null),
                400, "unknown_tag");
        JsonNode catalog = ok(send("GET", "/v1/tags", a1.auth, null, null), 200).json();
        expect(tagCount(catalog, "e2e-cat:first") == 1, "recipeCount 1: " + catalog);
        ok(send("PATCH", "/v1/tags/categories/e2e-cat/tags/first", a1.auth, json("name", "renamed"), null), 200);
        JsonNode renamed = ok(send("GET", "/v1/recipes/" + recipeA, a1.auth, null, null), 200).json().path("tags");
        expect(renamed.toString().contains("e2e-cat:renamed"), "rename follows to the recipe: " + renamed);
        ok(send("DELETE", "/v1/tags/categories/e2e-cat", a1.auth, null, null), 200);
        JsonNode cleared = ok(send("GET", "/v1/recipes/" + recipeA, a1.auth, null, null), 200).json().path("tags");
        expect(!cleared.toString().contains("e2e-cat"), "deleted category leaves the recipe: " + cleared);
        return "catalog CRUD + recipe tags";
    }

    private String transcriptionAndDishReport() throws Exception {
        error(multipart("POST", "/v1/transcriptions", a1.auth, List.of(new Part("other", "a.txt", "text/plain",
                "x".getBytes(StandardCharsets.UTF_8))), Map.of()), 400, "invalid_request");
        error(send("POST", "/v1/recipes/" + recipeA + "/dish-image/report", a1.auth, json("comment", "e2e"), null),
                409, "no_dish_image");
        error(send("POST", "/v1/recipes/" + UUID.randomUUID() + "/dish-image/report", a1.auth, null, null), 404,
                "not_found");
        return "no audio part → 400, photo recipe → no_dish_image";
    }

    private String crashReports() throws Exception {
        status(send("POST", "/v1/diagnostics/crash-reports", null, crashReport("anonymous"), null), 202);
        status(send("POST", "/v1/diagnostics/crash-reports", a1.auth, crashReport("device"), null), 202);
        status(send("POST", "/v1/diagnostics/crash-reports", "Bearer rd_invalid", crashReport("bad-token"), null), 202);
        ObjectNode missing = crashReport("missing");
        missing.remove("appVersion");
        error(send("POST", "/v1/diagnostics/crash-reports", null, missing, null), 400, "invalid_request");
        byte[] huge = ("{\"kind\":\"crash\",\"stackTrace\":\"" + "x".repeat(1_600_000) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        error(sendBytes("POST", "/v1/diagnostics/crash-reports", null, huge, "application/json", Map.of()), 413,
                "crash_report_too_large");
        JsonNode reports = ok(admin("GET", "/v1/admin/crash-reports?householdId=" + householdA, null), 200).json();
        expect(reports.size() == 1, "one report of household A: " + reports);
        return "4 reports sent, 1 in household A";
    }

    private String rights() throws Exception {
        error(send("DELETE", "/v1/household", a2.auth, null, null), 403, null);
        error(send("PATCH", "/v1/household/persons/" + a1.personId, a2.auth, json("name", "nope"), null), 403,
                "owner_confirmation_required");
        error(send("POST", "/v1/household/owner-transfer", a2.auth, json("personId", a2.personId), null), 403, null);
        ok(send("GET", "/v1/household/logins", a2.auth, null, null), 200);
        error(send("DELETE", "/v1/me/person", a1.auth, null, null), 409, "owner_cannot_leave");

        confirmOwner();
        JsonNode transfer = ok(send("POST", "/v1/household/owner-transfer", a1.auth, json("personId", a2.personId),
                null), 200).json();
        expect(a2.personId.equals(transfer.path("ownerTransfer").path("toPersonId").asString()),
                "open handover: " + transfer.path("ownerTransfer"));
        status(send("DELETE", "/v1/household/owner-transfer", a1.auth, null, null), 204);

        // the handover used the confirmation up: an identity change needs a fresh one
        String backup = address("a-backup");
        error(send("POST", "/v1/household/logins", a1.auth, json("ticket", ticket(backup), "role", "backup"), null),
                403, "owner_confirmation_required");
        confirmOwner();
        JsonNode logins = ok(send("POST", "/v1/household/logins", a1.auth,
                json("ticket", ticket(backup), "role", "backup"), null), 200).json();
        expect(logins.size() == 2, "primary + backup: " + logins);
        String backupId = null;
        for (JsonNode login : logins) {
            if ("backup".equals(login.path("role").asString())) {
                backupId = login.path("loginId").asString();
            }
        }
        confirmOwner();
        status(send("DELETE", "/v1/household/logins/" + backupId, a1.auth, null, null), 204);
        error(send("POST", "/v1/household/owner-confirmation", a2.auth, json("ticket", ticket(address("stranger"))),
                null), 403, "owner_identity_required");
        return "member refused, handover open / withdrawn, backup login added / removed";
    }

    private String restoreKeys() throws Exception {
        JsonNode options = ok(send("POST", "/v1/me/restore-key/options", a1.auth, null, null), 200).json();
        expect(options.path("requestJson").asString("").contains("recipedealer.com"), "creation options: " + options);
        JsonNode get = ok(send("POST", "/v1/auth/restore/options", null, null, null), 200).json();
        expect(get.path("requestJson").asString("").contains("challenge"), "request options: " + get);
        error(send("PUT", "/v1/me/restore-key", a1.auth, json("credential", "{}"), null), 400, "invalid_restore_key");
        error(send("POST", "/v1/auth/restore", null, json("credential", "{}"), null), 403, "invalid_restore_key");
        return "options + bad credentials refused";
    }

    private String limits() throws Exception {
        JsonNode me = ok(send("GET", "/v1/me", a1.auth, null, null), 200).json();
        int live = me.path("household").path("usage").path("recipes").asInt();
        ObjectNode limit = JSON.createObjectNode();
        limit.putObject("recipes").put("value", live).putNull("until");
        ok(admin("PATCH", "/v1/admin/households/" + householdA + "/limits", limit), 200);
        UUID waiting = UUID.randomUUID();
        try {
            status(upload(a1, capture(waiting, "https://example.org/e2e/limit/" + run, "Placek limitowy " + run)), 201);
            try {
                JsonNode view = waitForCapture(a1, waiting, "needs_attention");
                expect("RECIPE_LIMIT_REACHED".equals(view.path("reason").asString()), "reason: " + view);
            } catch (LimitOnDecision e) {
                expect(options.decideNew, "unexpected " + e.getMessage());
            }
        } finally {
            ObjectNode remove = JSON.createObjectNode();
            remove.putNull("recipes");
            admin("PATCH", "/v1/admin/households/" + householdA + "/limits", remove);
        }
        waitForCapture(a1, waiting, "done");

        ObjectNode big = capture(UUID.randomUUID(), "https://example.org/e2e/big/" + run, "Za duży " + run);
        ((ObjectNode) big.path("raw").path("web")).put("readableText", "x".repeat(1_100_000));
        error(upload(a1, big), 413, "capture_too_large");
        return "limit " + live + ": waited, continued after the limit was lifted";
    }

    private String deletion() throws Exception {
        // a person leaves
        Account leaver = pair(a1, json("personName", "Leaver", "deviceName", "e2e leaver"));
        status(send("DELETE", "/v1/me/person", leaver.auth, null, null), 204);
        JsonNode gone = error(send("GET", "/v1/me", leaver.auth, null, null), 401, "device_revoked").json();
        expect("person_removed".equals(gone.path("reason").asString()), "reason person_removed: " + gone);
        // "Odłącz to urządzenie" and a disconnect of a member's extra devices
        Account extra = pair(a1, json("personId", a2.personId, "deviceName", "e2e extra"));
        status(send("DELETE", "/v1/me/device", extra.auth, null, null), 204);
        error(send("GET", "/v1/me", extra.auth, null, null), 401, "device_revoked");
        Account extra2 = pair(a1, json("personId", a2.personId, "deviceName", "e2e extra 2"));
        status(send("POST", "/v1/devices/disconnect", extra2.auth, null, null), 204);
        error(send("GET", "/v1/me", extra2.auth, null, null), 401, "device_revoked");

        // a device revoked by the admin
        Account revoked = pair(a1, json("personId", a2.personId, "deviceName", "e2e revoked"));
        ok(send("GET", "/v1/me", revoked.auth, null, null), 200);
        status(admin("DELETE", "/v1/admin/devices/" + revoked.deviceId, null), 204);
        error(send("GET", "/v1/me", revoked.auth, null, null), 401, "device_revoked");

        // a household with a recipe is deleted, paused and restored by its owner
        String emailC = address("c");
        Account c1 = found("c", "Owner C");
        UUID captureC = UUID.randomUUID();
        status(upload(c1, capture(captureC, "https://example.org/e2e/c/" + run, "Placek C " + run)), 201);
        waitForCapture(c1, captureC, "done");
        status(send("DELETE", "/v1/household", c1.auth, null, null), 204);
        JsonNode paused = error(send("GET", "/v1/me", c1.auth, null, null), 403, "household_deleted").json();
        expect(paused.path("restorableUntil").isString(), "restorableUntil: " + paused);
        JsonNode ticket = ok(admin("POST", "/v1/admin/test-tickets", json("email", emailC)), 200).json();
        expect(ticket.path("household").isNull() && ticket.path("deletedHousehold").isObject(),
                "ticket names the deleted household: " + ticket);
        JsonNode restored = ok(send("POST", "/v1/auth/household/restore", c1.auth,
                json("ticket", ticket.path("ticket").asString(), "freshStart", false), null), 200).json();
        expect(restored.path("token").isNull(), "paused device keeps its token: " + restored);
        ok(send("GET", "/v1/me", c1.auth, null, null), 200);

        // the website's deletion link: start answers 202 for anyone, a wrong link is refused
        status(send("POST", "/v1/auth/deletion/start", null, json("email", emailC), null), 202);
        error(send("POST", "/v1/auth/deletion/preview", null, json("token", "wrong-" + run), null), 403,
                "invalid_deletion_link");
        return "leave, delete device, disconnect, admin revoke, delete + restore, website link";
    }

    private String export() throws Exception {
        Resp zip = ok(send("POST", "/v1/household/export", a1.auth, null, null), 200);
        expect(String.valueOf(zip.header("Content-Type")).startsWith("application/zip"), "zip: "
                + zip.header("Content-Type"));
        expect(String.valueOf(zip.header("Content-Disposition")).contains("recipedealer-export-"), "file name");
        JsonNode export = null;
        int photos = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip.bytes))) {
            for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                if (entry.getName().equals("export.json")) {
                    export = JSON.readTree(in.readAllBytes());
                } else if (entry.getName().startsWith("photos/")) {
                    photos++;
                }
            }
        }
        expect(export != null, "export.json in the ZIP");
        boolean hasRecipe = false;
        for (JsonNode r : export.path("recipes")) {
            hasRecipe |= recipeA.equals(r.path("recipeId").asString());
        }
        expect(hasRecipe, "export contains recipe A");
        int uploaded = 0;
        for (JsonNode r : export.path("recipes")) {
            uploaded += r.path("recipe").path("images").path(0).asString("").startsWith("blob:") ? 1 : 0;
        }
        expect(photos == uploaded, "one photo per recipe head showing an uploaded photo (" + photos + " / "
                + uploaded + ")");
        JsonNode again = error(send("POST", "/v1/household/export", a2.auth, null, null), 429, "export_limit_reached")
                .json();
        expect(again.path("nextExportAt").isString(), "nextExportAt: " + again);
        return export.path("recipes").size() + " recipes, " + photos + " photos";
    }

    private String adminEndpoints() throws Exception {
        List<String> paths = List.of("/v1/admin/overview", "/v1/admin/households", "/v1/admin/plans",
                "/v1/admin/alarms", "/v1/admin/devices", "/v1/admin/persons", "/v1/admin/crash-reports/groups",
                "/v1/admin/llm-costs", "/v1/admin/dish-images", "/v1/admin/backups", "/v1/admin/login-settings",
                "/v1/admin/client-settings", "/v1/admin/captures", "/v1/admin/recipes");
        for (String path : paths) {
            error(send("GET", path, null, null, null), 401, "unauthorized");
            ok(admin("GET", path, null), 200).json();
        }
        return paths.size() + " endpoints";
    }

    private String errorFormat() throws Exception {
        List<Resp> bad = List.of(
                sendBytes("PATCH", "/v1/household", a1.auth, "{".getBytes(StandardCharsets.UTF_8), "application/json",
                        Map.of()),
                send("POST", "/v1/tags/categories", a1.auth, JSON.createObjectNode(), null),
                send("PATCH", "/v1/household", a1.auth, json("name", ""), null),
                sendBytes("PUT", "/v1/captures/" + UUID.randomUUID(), a1.auth, "junk".getBytes(StandardCharsets.UTF_8),
                        "multipart/form-data; boundary=x", Map.of()),
                send("GET", "/v1/recipes/not-a-uuid", a1.auth, null, null),
                send("GET", "/v1/recipes?limit=abc", a1.auth, null, null),
                send("PUT", "/v1/recipes/" + recipeOrRandom() + "/tags", a1.auth, json("tags", "nope"), null));
        for (Resp r : bad) {
            expect(r.status >= 400 && r.status < 500, "4xx expected: " + r);
            JsonNode body = r.json();
            expect(body.path("error").isString() && body.path("details").isArray(), "error format: " + r);
        }
        return bad.size() + " bad requests";
    }

    private String unknownRoute() throws Exception {
        Resp r = send("GET", "/v1/no-such-route-" + run, a1.auth, null, null);
        expect(r.status == 404, "404 expected: " + r);
        expect(!r.text().contains("not_found"), "a missing route has no not_found code: " + r);
        return "404 without not_found";
    }

    private String clientSwitch() throws Exception {
        boolean before = ok(admin("GET", "/v1/admin/client-settings", null), 200).json()
                .path("socialVideoMediaDisabled").asBoolean();
        try {
            ok(admin("PATCH", "/v1/admin/client-settings", json("socialVideoMediaDisabled", true)), 200);
            expect(!ok(send("GET", "/v1/client-config", null, null, null), 200).json().path("socialVideoMedia")
                    .asBoolean(true), "socialVideoMedia false while disabled");
            ok(admin("PATCH", "/v1/admin/client-settings", json("socialVideoMediaDisabled", false)), 200);
            expect(ok(send("GET", "/v1/client-config", null, null, null), 200).json().path("socialVideoMedia")
                    .asBoolean(false), "socialVideoMedia true while enabled");
        } finally {
            admin("PATCH", "/v1/admin/client-settings", json("socialVideoMediaDisabled", before));
        }
        return "restored to disabled=" + before;
    }

    private String parallelCaptures() throws Exception {
        removeSamples(b1);
        List<UUID> ids = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            List<Future<Resp>> uploads = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                UUID id = UUID.randomUUID();
                ids.add(id);
                ObjectNode body = capture(id, "https://example.org/e2e/parallel/" + run + "/" + i, DISHES.get(i));
                Callable<Resp> call = () -> upload(b1, body);
                uploads.add(pool.submit(call));
            }
            for (Future<Resp> f : uploads) {
                status(f.get(), 201);
            }
        } finally {
            pool.shutdown();
        }
        for (UUID id : ids) {
            waitForCapture(b1, id, "done");
        }
        return ids.size() + " captures done";
    }

    private String purgeOwnHouseholds() throws Exception {
        for (String id : households) {
            status(admin("POST", "/v1/admin/households/" + id + "/purge", null), 204, 404);
        }
        return households.size() + " purged";
    }

    // --- helpers: accounts and captures ---

    private String address(String who) {
        return "e2e-" + run + "-" + who + "@test.recipedealer.com";
    }

    private String ticket(String email) throws Exception {
        return ok(admin("POST", "/v1/admin/test-tickets", json("email", email)), 200).json().path("ticket").asString();
    }

    private Account found(String who, String personName) throws Exception {
        String stamp = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        JsonNode session = ok(send("POST", "/v1/auth/sessions", null, json("ticket", ticket(address(who)),
                "personName", personName, "householdName", HOUSEHOLD_PREFIX + who + " " + stamp + " " + options.label,
                "deviceName", "e2e " + who, "deviceModel", "E2E runner"), null), 201).json();
        Account account = account(session);
        households.add(account.householdId);
        return account;
    }

    private Account pair(Account inviter, ObjectNode body) throws Exception {
        String code = ok(send("POST", "/v1/household/pairing-codes", inviter.auth, null, null), 201).json()
                .path("code").asString();
        body.put("code", code);
        return account(ok(send("POST", "/v1/auth/pair", null, body, null), 201).json());
    }

    private static Account account(JsonNode session) {
        JsonNode me = session.path("me");
        return new Account("Bearer " + session.path("token").asString(), me.path("personId").asString(),
                me.path("deviceId").asString(), me.path("household").path("householdId").asString());
    }

    private void confirmOwner() throws Exception {
        ok(send("POST", "/v1/household/owner-confirmation", a1.auth, json("ticket", ticket(emailA)), null), 200);
    }

    /** Sample recipes look like the fixture's szarlotka; removing them keeps decisions predictable. */
    private void removeSamples(Account account) throws Exception {
        for (JsonNode item : ok(send("GET", "/v1/recipes?limit=500", account.auth, null, null), 200).json()
                .path("items")) {
            if (item.path("sample").asBoolean(false)) {
                String id = item.path("recipeId").asString();
                String lockId = ok(send("POST", "/v1/recipes/" + id + "/lock", account.auth, null, null), 201).json()
                        .path("lockId").asString();
                status(send("DELETE", "/v1/recipes/" + id, account.auth, null, null, Map.of("Lock-Id", lockId)), 204);
            }
        }
    }

    private static ObjectNode capture(UUID id, String url, String title) throws IOException {
        ObjectNode capture = (ObjectNode) JSON.readTree(Files.readAllBytes(FIXTURE));
        capture.put("captureId", id.toString());
        capture.put("capturedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        ((ObjectNode) capture.path("source")).put("url", url);
        ((ObjectNode) capture.path("recipe")).put("title", title);
        ObjectNode web = (ObjectNode) capture.path("raw").path("web");
        web.put("finalUrl", url);
        web.put("canonicalUrl", url);
        web.put("title", title);
        web.put("jsonLdRecipeId", url + "#recipe");
        return capture;
    }

    private Resp upload(Account account, ObjectNode capture) throws Exception {
        return multipart("PUT", "/v1/captures/" + capture.path("captureId").asString(), account.auth,
                List.of(new Part("capture", null, "application/json", JSON.writeValueAsBytes(capture))), Map.of());
    }

    private JsonNode waitForCapture(Account account, UUID id, String expected) throws Exception {
        Instant deadline = Instant.now().plus(options.captureTimeout);
        JsonNode view;
        while (true) {
            if (options.processJobs != null) {
                options.processJobs.run();
            }
            view = ok(send("GET", "/v1/captures/" + id, account.auth, null, null), 200).json();
            String status = view.path("status").asString();
            if (status.equals(expected)) {
                return view;
            }
            if (status.equals("needs_decision") && options.decideNew) {
                for (JsonNode candidate : view.path("candidates")) {
                    if (!candidate.has("resolution")) {
                        Resp decided = send("PUT", "/v1/captures/" + id + "/extracted/"
                                + candidate.path("index").asInt() + "/resolution", account.auth, json("action", "NEW"),
                                null);
                        if (decided.status == 409 && "recipe_limit_reached".equals(decided.error())) {
                            throw new LimitOnDecision(decided.toString());
                        }
                        ok(decided, 200);
                    }
                }
                continue;
            }
            // the server moves waiting captures on by itself too (a lifted limit, AI allowed again): only "done"
            // is final; anything else is polled until the timeout
            boolean moving = !status.equals("done");
            if (!moving || Instant.now().isAfter(deadline)) {
                throw new AssertionError("capture " + id + ": expected " + expected + ", got " + status + " "
                        + view.path("reason").asString("") + (moving ? " after " + options.captureTimeout : "")
                        + " candidates " + view.path("candidates") + " live recipes "
                        + ok(send("GET", "/v1/recipes/candidates?title=" + enc(view.path("title").asString("")),
                                account.auth, null, null), 200).text());
            }
            Thread.sleep(options.processJobs != null ? 200 : 3000);
        }
    }

    /** A NEW decision the runner made itself (local app) hit the recipe limit: the local form of a waiting NEW. */
    static final class LimitOnDecision extends RuntimeException {
        LimitOnDecision(String message) {
            super(message);
        }
    }

    private JsonNode waitForSync(Account account, String cursor, String recipeId) throws Exception {
        Instant deadline = Instant.now().plusSeconds(30);
        while (Instant.now().isBefore(deadline)) {
            for (JsonNode item : ok(send("GET", "/v1/recipes?cursor=" + enc(cursor), account.auth, null, null), 200)
                    .json().path("items")) {
                if (recipeId.equals(item.path("recipeId").asString())) {
                    return item;
                }
            }
            Thread.sleep(1000);
        }
        return null;
    }

    private String lastCapture(String recipeId) throws Exception {
        for (JsonNode r : ok(send("GET", "/v1/recipes/" + recipeId + "/revisions", a1.auth, null, null), 200).json()) {
            if (r.path("head").asBoolean(false)) {
                return r.path("captureId").asString("");
            }
        }
        return "";
    }

    private String recipeOrRandom() {
        return recipeA != null ? recipeA : UUID.randomUUID().toString();
    }

    private static int tagCount(JsonNode catalog, String id) {
        for (JsonNode category : catalog.path("categories")) {
            for (JsonNode tag : category.path("tags")) {
                if (id.equals(tag.path("id").asString())) {
                    return tag.path("recipeCount").asInt();
                }
            }
        }
        return -1;
    }

    private static ObjectNode crashReport(String note) {
        ObjectNode r = JSON.createObjectNode();
        r.put("kind", "crash").put("occurredAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())
                .put("appVersion", "0.0.0-e2e").put("versionCode", 0).put("buildType", "e2e").put("androidSdk", 37)
                .put("deviceManufacturer", "E2E").put("deviceModel", "runner")
                .put("exceptionClass", "java.lang.IllegalStateException")
                .put("stackTrace", "java.lang.IllegalStateException: e2e " + note + "\n\tat e2e.Runner.run(Runner.java:1)");
        return r;
    }

    private static byte[] png(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) {
                image.setRGB(x, y, new Color((x * 4) % 256, (y * 5) % 256, 120).getRGB());
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    // --- helpers: HTTP ---

    record Part(String name, String fileName, String type, byte[] content) {
    }

    private Resp admin(String method, String path, ObjectNode body) throws Exception {
        return send(method, path, adminAuth, body, null);
    }

    private Resp send(String method, String path, String auth, Object body, String unused) throws Exception {
        return send(method, path, auth, body, unused, Map.of());
    }

    private Resp send(String method, String path, String auth, Object body, String unused, Map<String, String> headers)
            throws Exception {
        byte[] bytes = body == null ? null : JSON.writeValueAsBytes(body);
        return sendBytes(method, path, auth, bytes, bytes == null ? null : "application/json", headers);
    }

    private Resp multipart(String method, String path, String auth, List<Part> parts, Map<String, String> headers)
            throws Exception {
        String boundary = "e2e-" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Part p : parts) {
            String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + p.name + "\""
                    + (p.fileName == null ? "" : "; filename=\"" + p.fileName + "\"") + "\r\nContent-Type: " + p.type
                    + "\r\n\r\n";
            body.write(header.getBytes(StandardCharsets.UTF_8));
            body.write(p.content);
            body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return sendBytes(method, path, auth, body.toByteArray(), "multipart/form-data; boundary=" + boundary, headers);
    }

    private Resp sendBytes(String method, String path, String auth, byte[] body, String contentType,
            Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMinutes(2))
                .header("Accept", "application/json");
        if (auth != null) {
            request.header("Authorization", auth);
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        headers.forEach(request::header);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new Resp(response.statusCode(), response.body(), response);
    }

    private static ObjectNode json(Object... pairs) {
        ObjectNode node = JSON.createObjectNode();
        for (int i = 0; i < pairs.length; i += 2) {
            node.set((String) pairs[i], JSON.valueToTree(pairs[i + 1]));
        }
        return node;
    }

    private static String enc(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    // --- helpers: expectations ---

    private static void expect(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static Resp ok(Resp r, int status) {
        return status(r, status);
    }

    private static Resp status(Resp r, int... statuses) {
        for (int s : statuses) {
            if (r.status == s) {
                return r;
            }
        }
        throw new AssertionError("expected HTTP " + java.util.Arrays.toString(statuses) + ", got " + r
                + " (" + r.raw.request().method() + " " + r.raw.request().uri().getPath() + ")");
    }

    /** Status and, when given, the error code; the body must have the error format. */
    private static Resp error(Resp r, int status, String code) {
        status(r, status);
        JsonNode body;
        try {
            body = r.json();
        } catch (RuntimeException e) {
            throw new AssertionError("error body is not JSON: " + r);
        }
        // "locked" is documented as {error, lockedBy, expiresAt} without details
        boolean detailsOptional = "locked".equals(code);
        if (!body.path("error").isString() || !(body.path("details").isArray() || detailsOptional)) {
            throw new AssertionError("error format {error, details} expected: " + r);
        }
        if (code != null && !code.equals(body.path("error").asString())) {
            throw new AssertionError("error " + code + " expected, got " + r + " (" + r.raw.request().method() + " "
                    + r.raw.request().uri().getPath() + ")");
        }
        return r;
    }

    // --- report ---

    /** Markdown report: summary per priority, then one row per check. */
    public static String report(List<Result> results, String target) {
        Map<String, int[]> byPriority = new LinkedHashMap<>();
        for (String p : List.of("P0", "P1", "P2", "P3")) {
            byPriority.put(p, new int[3]);
        }
        for (Result r : results) {
            int[] counts = byPriority.computeIfAbsent(r.priority, k -> new int[3]);
            counts[switch (r.status) { case "PASS" -> 0; case "FAIL" -> 1; default -> 2; }]++;
        }
        StringBuilder md = new StringBuilder("# API E2E on " + target + "\n\n| Priority | PASS | FAIL | SKIP |\n|---|---|---|---|\n");
        byPriority.forEach((p, c) -> md.append("| ").append(p).append(" | ").append(c[0]).append(" | ").append(c[1])
                .append(" | ").append(c[2]).append(" |\n"));
        md.append("\n| Id | Priority | Check | Result | Time | Detail |\n|---|---|---|---|---|---|\n");
        for (Result r : results) {
            String icon = switch (r.status) { case "PASS" -> "✅"; case "FAIL" -> "❌"; default -> "⏭️"; };
            md.append("| ").append(r.id).append(" | ").append(r.priority).append(" | ").append(r.title).append(" | ")
                    .append(icon).append(' ').append(r.status).append(" | ")
                    .append(String.format(Locale.ROOT, "%.1f s", r.millis / 1000.0)).append(" | ")
                    .append(r.detail.replace("|", "\\|").replace("\n", " ")).append(" |\n");
        }
        return md.toString();
    }

    public static String toJson(List<Result> results) {
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(results);
    }
}
