package com.gatar.recipedealer.household;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gatar.recipedealer.auth.AuthProperties;
import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.auth.DeviceTokenService;
import com.gatar.recipedealer.auth.LoginIdentities;
import com.gatar.recipedealer.auth.Tickets;
import com.gatar.recipedealer.auth.VerifiedIdentity;
import com.gatar.recipedealer.common.Hashing;
import com.gatar.recipedealer.common.Ids;
import com.gatar.recipedealer.common.Jdbc;
import com.gatar.recipedealer.dishimage.DishImageService;
import com.gatar.recipedealer.plan.AiLedger;
import com.gatar.recipedealer.purge.HouseholdSources;
import com.gatar.recipedealer.plan.FreeAiTrace;
import com.gatar.recipedealer.plan.Limit;
import com.gatar.recipedealer.plan.Limits;
import com.gatar.recipedealer.recipe.SamplePack;
import com.gatar.recipedealer.tag.StarterTags;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

import io.github.bucket4j.Bucket;

/**
 * Households after the accounts rebuild (docs/accounts-simplification.md §1, §5, §7): one owner with its logins;
 * persons are names; any device of the household lets another one join with a pairing code. Everyone may change the
 * household's name, their own name and device, and leave; the owner (confirmed on the calling device, {@link
 * OwnerGuard}) manages other persons and devices, its logins, hands the household over and deletes it. Membership
 * changes run under the household row lock.
 */
@Service
public class HouseholdService {

    /** The name of a new household (§2: only a title, every member may change it). */
    public static final String DEFAULT_NAME = "Dom";
    /** No 0/O, 1/I/L: codes are read aloud and typed by hand. */
    static final String CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    static final int CODE_LENGTH = 10;

    private final JdbcClient jdbc;
    private final DeviceTokenService tokens;
    private final Tickets tickets;
    private final LoginIdentities identities;
    private final OwnerGuard guard;
    private final IdentityChanges changes;
    private final AuthProperties auth;
    private final HouseholdProperties properties;
    private final Limits limits;
    private final AiLedger ledger;
    private final FreeAiTrace trace;
    private final DeviceSlots slots;
    private final SamplePack samples;
    private final StarterTags starterTags;
    private final DishImageService dishImages;
    private final HouseholdSources sources;
    private static final java.time.format.DateTimeFormatter DATE = java.time.format.DateTimeFormatter
            .ofPattern("d.MM.yyyy").withZone(java.time.ZoneId.of("Europe/Warsaw"));
    private final SecureRandom random = new SecureRandom();
    private final Bucket creations;

    public HouseholdService(JdbcClient jdbc, DeviceTokenService tokens, Tickets tickets, LoginIdentities identities,
                            OwnerGuard guard, IdentityChanges changes, AuthProperties auth,
                            HouseholdProperties properties, Limits limits, AiLedger ledger, FreeAiTrace trace,
                            DeviceSlots slots, SamplePack samples, StarterTags starterTags,
                            DishImageService dishImages,
                            HouseholdSources sources) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.tickets = tickets;
        this.identities = identities;
        this.guard = guard;
        this.changes = changes;
        this.auth = auth;
        this.properties = properties;
        this.limits = limits;
        this.ledger = ledger;
        this.trace = trace;
        this.slots = slots;
        this.samples = samples;
        this.starterTags = starterTags;
        this.dishImages = dishImages;
        this.sources = sources;
        this.creations = Bucket.builder()
                .addLimit(limit -> limit.capacity(properties.maxNewPerHour())
                        .refillGreedy(properties.maxNewPerHour(), Duration.ofHours(1)))
                .build();
    }

    // --- views ---

    /**
     * The calling device and its household. {@code owner}: this device's person is the owner;
     * {@code ownerConfirmedUntil}: the owner's confirmation on this device (null: none); {@code canClaimOwner}: the household has no owner and this person was an owner before the rebuild;
     * {@code restoreKey}: the server holds this device's restore key (false: none yet, or another phone used it up,
     * so the app registers a new one).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record MeView(UUID personId, String personName, UUID deviceId, String deviceName, String deviceModel,
                         boolean owner, Instant ownerConfirmedUntil, boolean canClaimOwner,
                         HouseholdView household, boolean environmentSwitch, boolean restoreKey) {
    }

    /**
     * {@code ownerLogins}: the owner's addresses, visible to every member (§10); {@code ownerTransfer}: an open
     * handover; {@code premiumPaidBy}: who pays premium (Google Play, stage 9; null today). Limits are effective
     * values, null = no limit.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record HouseholdView(UUID householdId, String name, Instant createdAt, UUID ownerPersonId, String ownerName,
                                List<LoginIdentities.LoginView> ownerLogins, TransferView ownerTransfer, String plan,
                                Instant premiumUntil, String premiumPaidBy, PlanLimits limits, PlanUsage usage) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TransferView(UUID fromPersonId, UUID toPersonId, String toName, Instant expiresAt) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PlanLimits(Long recipes, Long aiTotal, Long aiMonthly, Long aiMissesPerDay, Long devices) {
    }

    /**
     * {@code aiTotal}: AI recipes of the household (in progress included); {@code aiCarried}: free AI recipes the
     * owner's logins used in earlier households, counted against {@code limits.aiTotal}; {@code aiThisMonth}: since the
     * 1st (Polish time); {@code aiCredits}: extra AI recipes left; {@code aiMissesToday}: last 24 h.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PlanUsage(int recipes, int aiTotal, int aiCarried, int aiThisMonth, int aiCredits, int aiMissesToday,
                            int devices, List<AiLedger.PersonUsage> aiByPerson) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DeviceView(UUID deviceId, String deviceName, String deviceModel, Instant createdAt,
                             Instant lastUsedAt, boolean current) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PersonView(UUID personId, String name, boolean owner, Instant createdAt, List<DeviceView> devices) {
    }

    /** {@code code} as shown ({@code ABCDE-FGHJK}); {@code url}: the QR content (code in the fragment). */
    public record PairingCodeView(String code, String url, Instant expiresAt) {
    }

    public record ConfirmationView(Instant confirmedUntil) {
    }

    @Transactional(readOnly = true)
    public MeView me(DevicePrincipal caller) {
        record Device(String model, Instant confirmedUntil, boolean formerOwner, boolean restoreKey) {
        }
        Device device = jdbc.sql("""
                        SELECT d.device_model, d.owner_confirmed_until, p.former_owner, EXISTS (SELECT 1 FROM restore_key k WHERE k.device_id = d.id) AS restore_key
                        FROM device_token d JOIN person p ON p.id = d.user_id WHERE d.id = :id""")
                .param("id", caller.deviceId())
                .query((rs, n) -> new Device(rs.getString("device_model"), Jdbc.instant(rs, "owner_confirmed_until"),
                        rs.getBoolean("former_owner"), rs.getBoolean("restore_key")))
                .single();
        HouseholdView household = household(caller.householdId());
        boolean owner = caller.personId().equals(household.ownerPersonId());
        Instant confirmed = device.confirmedUntil() != null && device.confirmedUntil().isAfter(Instant.now())
                ? device.confirmedUntil() : null;
        return new MeView(caller.personId(), caller.personName(), caller.deviceId(), caller.deviceName(),
                device.model(), owner, confirmed,
                household.ownerPersonId() == null && device.formerOwner(), household,
                Households.DEFAULT_ID.equals(caller.householdId()), device.restoreKey());
    }

    @Transactional(readOnly = true)
    public HouseholdView household(UUID householdId) {
        var effective = limits.effective(householdId);
        var usage = ledger.usage(householdId);
        record Row(String name, Instant createdAt, UUID owner, String ownerName, int recipes, int carried) {
        }
        Row row = jdbc.sql("""
                        SELECT h.name, h.created_at, h.owner_person_id, o.name AS owner_name, h.free_ai_carried,
                               (SELECT count(*) FROM recipe r WHERE r.household_id = h.id AND r.sample_pack IS NULL
                                  AND r.deleted_at IS NULL AND r.merged_into IS NULL) AS recipes
                        FROM household h LEFT JOIN person o ON o.id = h.owner_person_id WHERE h.id = :id""")
                .param("id", householdId)
                .query((rs, n) -> new Row(rs.getString("name"), Jdbc.instant(rs, "created_at"),
                        Jdbc.uuid(rs, "owner_person_id"), rs.getString("owner_name"), rs.getInt("recipes"),
                        rs.getInt("free_ai_carried")))
                .single();
        TransferView transfer = jdbc.sql("""
                        SELECT t.from_person_id, t.to_person_id, p.name, t.expires_at
                        FROM owner_transfer t JOIN person p ON p.id = t.to_person_id
                        WHERE t.household_id = :id AND t.accepted_at IS NULL AND t.cancelled_at IS NULL
                          AND t.expires_at > now()""")
                .param("id", householdId)
                .query((rs, n) -> new TransferView(Jdbc.uuid(rs, "from_person_id"), Jdbc.uuid(rs, "to_person_id"),
                        rs.getString("name"), Jdbc.instant(rs, "expires_at")))
                .optional().orElse(null);
        var devices = slots.state(householdId);
        return new HouseholdView(householdId, row.name(), row.createdAt(), row.owner(), row.ownerName(),
                identities.views(householdId), transfer, effective.plan().plan(), effective.plan().premiumUntil(), null,
                new PlanLimits(effective.count(Limit.RECIPES), effective.count(Limit.AI_TOTAL),
                        effective.count(Limit.AI_MONTHLY), effective.count(Limit.MISSES_PER_DAY),
                        effective.count(Limit.DEVICES)),
                new PlanUsage(row.recipes(), usage.aiTotal(), row.carried(), usage.aiThisMonth(), usage.aiCredits(),
                        usage.aiMissesToday(), devices.count(), ledger.usageByPerson(householdId)));
    }

    /** Live persons, oldest first, with their working devices. */
    @Transactional(readOnly = true)
    public List<PersonView> persons(DevicePrincipal caller) {
        UUID owner = guard.owner(caller.householdId());
        Map<UUID, PersonView> persons = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT id, name, created_at FROM person
                        WHERE household_id = :household AND deleted_at IS NULL ORDER BY created_at, id""")
                .param("household", caller.householdId())
                .query(rs -> {
                    UUID id = Jdbc.uuid(rs, "id");
                    persons.put(id, new PersonView(id, rs.getString("name"), id.equals(owner),
                            Jdbc.instant(rs, "created_at"), new ArrayList<>()));
                });
        jdbc.sql("""
                        SELECT d.id, d.user_id, d.device_name, d.device_model, d.created_at, d.last_used_at
                        FROM device_token d JOIN person p ON p.id = d.user_id
                        WHERE p.household_id = :household AND p.deleted_at IS NULL AND d.revoked_at IS NULL
                        ORDER BY d.created_at""")
                .param("household", caller.householdId())
                .query(rs -> {
                    UUID id = Jdbc.uuid(rs, "id");
                    persons.get(Jdbc.uuid(rs, "user_id")).devices().add(new DeviceView(id, rs.getString("device_name"),
                            rs.getString("device_model"), Jdbc.instant(rs, "created_at"),
                            Jdbc.instant(rs, "last_used_at"), id.equals(caller.deviceId())));
                });
        return List.copyOf(persons.values());
    }

    // --- founding ---

    /**
     * A new household founded by a verified login (§2): named "Dom" unless given, its first person (the one logging in)
     * is the owner and the login its primary; it gets the sample pack ({@link SamplePack}) with its sketches and
     * the starter tag catalog ({@link StarterTags}), both in {@code language} ({@link StarterLanguage}). The caller holds
     * {@link LoginIdentities#lock} and checked that the login opens no household. Starts with the template for new households and the free AI its logins used before.
     */
    @Transactional
    public UUID found(VerifiedIdentity identity, String personName, String householdName, String language) {
        String name = householdName == null || householdName.isBlank() ? DEFAULT_NAME : name(householdName);
        String person = DeviceTokenService.personName(personName);
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('household_registration'))").query().singleRow();
        long households = jdbc.sql("SELECT count(*) FROM household WHERE deleted_at IS NULL").query(Long.class).single();
        if (households >= properties.maxHouseholds()) {
            throw ApiException.conflict("household_limit_reached",
                    "the limit of " + properties.maxHouseholds() + " households is reached");
        }
        if (!creations.tryConsume(1)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests",
                    "too many new households, try again later");
        }
        UUID householdId = Ids.newId();
        jdbc.sql("INSERT INTO household (id, name, free_ai_carried) VALUES (:id, :name, :carried)")
                .param("id", householdId).param("name", name).param("carried", trace.used(identity)).update();
        limits.applyTemplate(householdId);
        UUID personId = tokens.createPerson(householdId, person);
        jdbc.sql("UPDATE household SET owner_person_id = :person WHERE id = :id")
                .param("person", personId).param("id", householdId).update();
        identities.add(householdId, personId, LoginIdentities.PRIMARY, identity);
        StarterLanguage starter = StarterLanguage.of(language);
        starterTags.copyInto(householdId, starter);
        samples.copyInto(householdId, personId, starter);
        dishImages.assignSamplesOf(householdId);
        return personId;
    }

    /** A household the admin creates, without persons (the admin enrolls its first device). */
    @Transactional
    public UUID createHouseholdAsAdmin(String householdName) {
        UUID householdId = Ids.newId();
        jdbc.sql("INSERT INTO household (id, name) VALUES (:id, :name)")
                .param("id", householdId).param("name", name(householdName)).update();
        limits.applyTemplate(householdId);
        return householdId;
    }

    // --- everyone ---

    /** Any member renames the household (only a title, §2). */
    @Transactional
    public HouseholdView rename(DevicePrincipal caller, String householdName) {
        jdbc.sql("UPDATE household SET name = :name WHERE id = :id")
                .param("name", name(householdName)).param("id", caller.householdId()).update();
        return household(caller.householdId());
    }

    /** The calling device's name and model (the app updates the model at start when it changed). */
    @Transactional
    public MeView updateDevice(DevicePrincipal caller, String deviceName, String deviceModel) {
        if (deviceName != null) {
            tokens.rename(caller.deviceId(), deviceName);
        }
        if (deviceModel != null) {
            jdbc.sql("UPDATE device_token SET device_model = :model WHERE id = :id")
                    .param("model", DeviceTokenService.deviceModel(deviceModel)).param("id", caller.deviceId()).update();
        }
        return me(principal(caller));
    }

    /** "Odłącz to urządzenie". */
    @Transactional
    public void leaveDevice(DevicePrincipal caller) {
        tokens.revoke(caller.deviceId());
    }

    /**
     * "Usuń mnie z domu": the caller's person and its devices; recipes stay without a name. The owner hands the
     * household over or deletes it instead (409 {@code owner_cannot_leave}); the last person cannot leave (409
     * {@code last_person}).
     */
    @Transactional
    public void leave(DevicePrincipal caller) {
        lockHousehold(caller.householdId());
        if (caller.personId().equals(guard.owner(caller.householdId()))) {
            throw ApiException.conflict("owner_cannot_leave", "hand the household over or delete it first");
        }
        if (livePersons(caller.householdId()) <= 1) {
            throw ApiException.conflict("last_person", "the last person cannot leave; delete the household instead");
        }
        removePersonRows(caller.householdId(), caller.personId());
    }

    /** One's own name freely; another person's with the owner's confirmation. */
    @Transactional
    public List<PersonView> renamePerson(DevicePrincipal caller, UUID personId, String name) {
        requirePerson(caller.householdId(), personId);
        if (!personId.equals(caller.personId())) {
            guard.require(caller, OwnerGuard.Use.KEEP);
        }
        jdbc.sql("UPDATE person SET name = :name WHERE id = :id")
                .param("name", DeviceTokenService.personName(name)).param("id", personId).update();
        return persons(caller);
    }

    /**
     * The owner removes another person at once (confirmation needed); the owner itself cannot be removed (409
     * {@code owner_cannot_leave}), oneself leaves with {@code DELETE /v1/me/person}.
     */
    @Transactional
    public void removePerson(DevicePrincipal caller, UUID personId) {
        if (personId.equals(caller.personId())) {
            throw ApiException.badRequest("use DELETE /v1/me/person to leave the household");
        }
        lockHousehold(caller.householdId());
        requirePerson(caller.householdId(), personId);
        if (personId.equals(guard.owner(caller.householdId()))) {
            throw ApiException.conflict("owner_cannot_leave", "the owner cannot be removed");
        }
        guard.require(caller, OwnerGuard.Use.KEEP);
        removePersonRows(caller.householdId(), personId);
    }

    /** One's own device freely; another one with the owner's confirmation. */
    @Transactional
    public List<PersonView> renameDevice(DevicePrincipal caller, UUID deviceId, String name) {
        if (!deviceOwner(caller.householdId(), deviceId).equals(caller.personId())) {
            guard.require(caller, OwnerGuard.Use.KEEP);
        }
        tokens.rename(deviceId, name);
        return persons(caller);
    }

    /** One's own device freely; another one with the owner's confirmation. 204 also when already revoked. */
    @Transactional
    public void revokeDevice(DevicePrincipal caller, UUID deviceId) {
        if (!deviceOwner(caller.householdId(), deviceId).equals(caller.personId())) {
            guard.require(caller, OwnerGuard.Use.KEEP);
        }
        tokens.revoke(deviceId);
    }

    /** A pairing code (§5): 10 characters, 48 h, single-use; it replaces the caller's previous unused code. */
    @Transactional
    public PairingCodeView pairingCode(DevicePrincipal caller) {
        jdbc.sql("""
                        UPDATE pairing_code SET revoked_at = now()
                        WHERE person_id = :person AND used_at IS NULL AND revoked_at IS NULL""")
                .param("person", caller.personId()).update();
        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        Instant expiresAt = jdbc.sql("""
                        INSERT INTO pairing_code (id, household_id, person_id, code_hash, expires_at)
                        VALUES (:id, :household, :person, :hash, now() + make_interval(secs => :ttl))
                        RETURNING expires_at""")
                .param("id", Ids.newId()).param("household", caller.householdId()).param("person", caller.personId())
                .param("hash", Hashing.sha256(code.toString()))
                .param("ttl", (double) auth.pairingCodeTtl().toSeconds())
                .query((rs, n) -> Jdbc.instant(rs, "expires_at")).single();
        String shown = code.substring(0, CODE_LENGTH / 2) + "-" + code.substring(CODE_LENGTH / 2);
        return new PairingCodeView(shown, auth.publicUrl() + "/j#" + code, expiresAt);
    }

    /** The code as stored: upper case, without spaces or dashes. */
    public static String normalizeCode(String code) {
        return code == null ? "" : code.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    // --- the owner ---

    /**
     * The owner logged in on this device (any device of the household, §7): owner actions from it pass for 15
     * minutes. 403 {@code owner_identity_required} when the ticket's login is not a login of this household's owner.
     */
    @Transactional
    public ConfirmationView confirmOwner(DevicePrincipal caller, String ticket) {
        VerifiedIdentity identity = tickets.consume(ticket);
        if (guard.owner(caller.householdId()) == null || !identities.belongsTo(identity, caller.householdId())) {
            throw ownerIdentityRequired();
        }
        return new ConfirmationView(guard.confirm(caller.deviceId()));
    }

    @Transactional(readOnly = true)
    public List<LoginIdentities.LoginView> logins(DevicePrincipal caller) {
        return identities.views(caller.householdId());
    }

    /**
     * A new login of the owner (ticket of the new address or Google account): {@code primary} replaces the primary,
     * {@code backup} (an e-mail address only) adds or replaces the backup. Always needs a fresh confirmation, mails the
     * previous addresses with the "Not me" link. The login that already has this role changes nothing (no mail). 409
     * {@code email_has_household}.
     */
    @Transactional
    public List<LoginIdentities.LoginView> addLogin(DevicePrincipal caller, String ticket, String role) {
        if (!LoginIdentities.PRIMARY.equals(role) && !LoginIdentities.BACKUP.equals(role)) {
            throw ApiException.badRequest("role must be primary or backup");
        }
        identities.lock();
        lockHousehold(caller.householdId());
        guard.require(caller, OwnerGuard.Use.IDENTITY);
        VerifiedIdentity identity = tickets.consume(ticket);
        if (LoginIdentities.BACKUP.equals(role) && identity.google()) {
            throw ApiException.badRequest("the backup login is an e-mail address (log in with a code sent to it)");
        }
        identities.requireFree(identity, caller.householdId());
        boolean current = identities.live(caller.householdId()).stream().anyMatch(l -> l.role().equals(role)
                && l.kind().equals(identity.kind()) && Objects.equals(l.googleSub(), identity.googleSub())
                && l.emailKey().equals(identity.emailKey()));
        if (current) {
            return identities.views(caller.householdId());
        }
        changes.record(caller, LoginIdentities.PRIMARY.equals(role) ? IdentityChanges.PRIMARY_CHANGED
                        : IdentityChanges.BACKUP_ADDED,
                (LoginIdentities.PRIMARY.equals(role) ? "zmieniono główny sposób logowania właściciela na "
                        : "ustawiono adres zapasowy właściciela: ") + describe(identity));
        Instant until = Instant.now().plus(auth.revertWindow());
        identities.live(caller.householdId()).stream().filter(l -> l.role().equals(role))
                .forEach(l -> identities.retire(l.id(), until));
        identities.add(caller.householdId(), guard.owner(caller.householdId()), role, identity);
        return identities.views(caller.householdId());
    }

    /**
     * The backup address becomes the primary login. The previous primary becomes the backup when it is an e-mail
     * address (the roles swap); a Google login cannot be a backup and is retired.
     */
    @Transactional
    public List<LoginIdentities.LoginView> promoteLogin(DevicePrincipal caller, UUID loginId) {
        identities.lock();
        lockHousehold(caller.householdId());
        guard.require(caller, OwnerGuard.Use.IDENTITY);
        var login = liveLogin(caller.householdId(), loginId);
        if (!LoginIdentities.BACKUP.equals(login.role())) {
            throw ApiException.conflict("already_primary", "this login is the primary one");
        }
        changes.record(caller, IdentityChanges.PRIMARY_CHANGED,
                "adres zapasowy " + login.email() + " został głównym sposobem logowania właściciela");
        Instant until = Instant.now().plus(auth.revertWindow());
        // one live login per role (unique index, checked per row): take the backup out of the index while swapping
        jdbc.sql("UPDATE login_identity SET retired_at = now() WHERE id = :id").param("id", loginId).update();
        identities.live(caller.householdId()).stream().filter(l -> LoginIdentities.PRIMARY.equals(l.role()))
                .forEach(l -> {
                    if (l.kind().equals("email")) {
                        jdbc.sql("UPDATE login_identity SET role = 'backup' WHERE id = :id").param("id", l.id()).update();
                    } else {
                        identities.retire(l.id(), until);
                    }
                });
        jdbc.sql("UPDATE login_identity SET role = 'primary', retired_at = NULL, retired_until = NULL WHERE id = :id")
                .param("id", loginId).update();
        return identities.views(caller.householdId());
    }

    /** Removes the backup address; the primary cannot be removed, only replaced (409 {@code primary_login_required}). */
    @Transactional
    public void removeLogin(DevicePrincipal caller, UUID loginId) {
        identities.lock();
        lockHousehold(caller.householdId());
        var login = liveLogin(caller.householdId(), loginId);
        if (LoginIdentities.PRIMARY.equals(login.role())) {
            throw ApiException.conflict("primary_login_required", "the primary login can be replaced, not removed");
        }
        guard.require(caller, OwnerGuard.Use.IDENTITY);
        changes.record(caller, IdentityChanges.BACKUP_REMOVED, "usunięto adres zapasowy właściciela " + login.email());
        identities.retire(loginId, Instant.now().plus(auth.revertWindow()));
    }

    /**
     * Step one of a handover (§7): the owner proposes a person; valid 24 h; a new proposal replaces an open one.
     * Mails the owner's addresses with the "Not me" link.
     */
    @Transactional
    public HouseholdView proposeTransfer(DevicePrincipal caller, UUID personId) {
        identities.lock();
        lockHousehold(caller.householdId());
        requirePerson(caller.householdId(), personId);
        UUID owner = guard.owner(caller.householdId());
        if (personId.equals(owner)) {
            throw ApiException.badRequest("the owner already owns the household");
        }
        guard.require(caller, OwnerGuard.Use.IDENTITY);
        String to = jdbc.sql("SELECT name FROM person WHERE id = :id").param("id", personId).query(String.class).single();
        changes.record(caller, IdentityChanges.OWNER_TRANSFER, "właściciel przekazuje dom osobie " + to);
        cancelTransfers(caller.householdId());
        jdbc.sql("""
                        INSERT INTO owner_transfer (id, household_id, from_person_id, to_person_id, expires_at)
                        VALUES (:id, :household, :from, :to, now() + make_interval(secs => :ttl))""")
                .param("id", Ids.newId()).param("household", caller.householdId()).param("from", owner)
                .param("to", personId).param("ttl", (double) auth.transferTtl().toSeconds()).update();
        return household(caller.householdId());
    }

    /** The owner withdraws an open handover (no confirmation: it only keeps things as they are). */
    @Transactional
    public void cancelTransfer(DevicePrincipal caller) {
        lockHousehold(caller.householdId());
        if (!caller.personId().equals(guard.owner(caller.householdId()))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "owner_required", "only the owner withdraws a handover");
        }
        cancelTransfers(caller.householdId());
    }

    /**
     * Step two: the proposed person accepts on its own device with its own login (not a login of another household):
     * it becomes the owner, the previous owner's logins are retired (7 days to undo), the previous owner stays a member.
     * 404 without an open handover to the caller.
     */
    @Transactional
    public MeView acceptTransfer(DevicePrincipal caller, String ticket) {
        identities.lock();
        lockHousehold(caller.householdId());
        UUID transfer = jdbc.sql("""
                        SELECT id FROM owner_transfer
                        WHERE household_id = :household AND to_person_id = :person AND accepted_at IS NULL
                          AND cancelled_at IS NULL AND expires_at > now()""")
                .param("household", caller.householdId()).param("person", caller.personId())
                .query(UUID.class).optional()
                .orElseThrow(() -> new NotFoundException("no open handover to this person"));
        VerifiedIdentity identity = tickets.consume(ticket);
        identities.requireFree(identity, caller.householdId());
        Instant until = Instant.now().plus(auth.revertWindow());
        identities.live(caller.householdId()).forEach(l -> identities.retire(l.id(), until));
        identities.add(caller.householdId(), caller.personId(), LoginIdentities.PRIMARY, identity);
        jdbc.sql("UPDATE household SET owner_person_id = :person WHERE id = :id")
                .param("person", caller.personId()).param("id", caller.householdId()).update();
        jdbc.sql("UPDATE owner_transfer SET accepted_at = now() WHERE id = :id").param("id", transfer).update();
        guard.clearAll(caller.householdId());
        guard.confirm(caller.deviceId());
        return me(caller);
    }

    /**
     * A migrated household without an owner (§11): the first former owner who proves a login becomes the owner. 403
     * {@code owner_claim_not_allowed} for other persons, 409 {@code owner_exists} once someone did.
     */
    @Transactional
    public MeView claimOwner(DevicePrincipal caller, String ticket) {
        identities.lock();
        lockHousehold(caller.householdId());
        if (guard.owner(caller.householdId()) != null) {
            throw ApiException.conflict("owner_exists", "the household has an owner");
        }
        boolean former = jdbc.sql("SELECT former_owner FROM person WHERE id = :id").param("id", caller.personId())
                .query(Boolean.class).single();
        if (!former) {
            throw new ApiException(HttpStatus.FORBIDDEN, "owner_claim_not_allowed",
                    "only a person who was an owner before the accounts rebuild can claim the household");
        }
        VerifiedIdentity identity = tickets.consume(ticket);
        identities.requireFree(identity, null);
        if (jdbc.sql("UPDATE household SET owner_person_id = :person WHERE id = :id AND owner_person_id IS NULL")
                .param("person", caller.personId()).param("id", caller.householdId()).update() == 0) {
            throw ApiException.conflict("owner_exists", "the household has an owner");
        }
        identities.add(caller.householdId(), caller.personId(), LoginIdentities.PRIMARY, identity);
        guard.confirm(caller.deviceId());
        return me(caller);
    }

    /** Deleting the household from a device (owner, confirmation used up; never the default household). */
    @Transactional
    public void deleteHousehold(DevicePrincipal caller) {
        if (Households.DEFAULT_ID.equals(caller.householdId())) {
            throw ApiException.conflict("default_household", "the default household cannot be deleted");
        }
        lockHousehold(caller.householdId());
        guard.require(caller, OwnerGuard.Use.IDENTITY);
        deleteHousehold(caller.householdId(), "z urządzenia " + caller.deviceName());
    }

    /**
     * Deletes a household (a device, the website's link or the admin; never the default one) and mails the owner's
     * addresses ({@code how}: "z urządzenia …" in the mail). Stage 8 (§8): it can be restored for
     * {@link HouseholdProperties#restoreDays()} days; its devices are paused meanwhile (403 {@code household_deleted}),
     * the originals and the captures that never became a recipe go within minutes ({@code PurgeService}). An empty
     * household (no own recipe, no capture) is deleted for good at once: its devices are revoked. Again is a no-op.
     * Returns the end of the restore period, null when deleted for good. 404 for an unknown household.
     */
    @Transactional
    public Instant deleteHousehold(UUID householdId, String how) {
        return deleteHousehold(householdId, how, false);
    }

    /**
     * The capture {@code c} became recipes that are all deleted ("Zacznij od nowa", deleted one by one): it goes with
     * their purge and keeps nothing to restore. A capture that never became a recipe, or one of a live recipe, counts.
     */
    private static final String ONLY_DELETED_RECIPES = """
            (EXISTS (SELECT 1 FROM capture_links l WHERE l.capture_id = c.id)
             AND NOT EXISTS (SELECT 1 FROM capture_links l JOIN recipe r ON r.id = l.recipe_id
                             WHERE l.capture_id = c.id AND r.deleted_at IS NULL))""".replace("capture_links", """
            (SELECT v.capture_id, v.recipe_id FROM recipe_revision v WHERE v.capture_id IS NOT NULL
             UNION ALL SELECT pr.capture_id, v.recipe_id FROM recipe_revision v JOIN processing_run pr ON pr.id = v.run_id
             UNION ALL SELECT cr.capture_id, cr.applied_recipe_id FROM capture_resolution cr
                       WHERE cr.applied_recipe_id IS NOT NULL
             UNION ALL SELECT k.capture_id, k.recipe_id FROM recipe_key k WHERE k.capture_id IS NOT NULL)""");

    /**
     * As {@link #deleteHousehold(UUID, String)}; {@code forGood} (the admin, on the owner's request): no restore
     * period, the devices are revoked and the purge follows at once, also for a household deleted before.
     */
    @Transactional
    public Instant deleteHousehold(UUID householdId, String how, boolean forGood) {
        if (Households.DEFAULT_ID.equals(householdId)) {
            throw ApiException.conflict("default_household", "the default household cannot be deleted");
        }
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM household WHERE id = :id)").param("id", householdId)
                .query(Boolean.class).single()) {
            throw new NotFoundException("household " + householdId + " not found");
        }
        lockHousehold(householdId);
        record State(boolean deleted, Instant purgeAfter, String name, boolean empty) {
        }
        State state = jdbc.sql("""
                        SELECT h.deleted_at IS NOT NULL AS deleted, coalesce(h.purge_after, h.deleted_at) AS purge_after,
                               h.name,
                               NOT EXISTS (SELECT 1 FROM recipe r WHERE r.household_id = h.id AND r.deleted_at IS NULL
                                             AND r.merged_into IS NULL AND r.sample_pack IS NULL)
                               AND NOT EXISTS (SELECT 1 FROM capture c WHERE c.household_id = h.id
                                                 AND NOT """ + ONLY_DELETED_RECIPES + """
                                              ) AS empty
                        FROM household h WHERE h.id = :id""")
                .param("id", householdId)
                .query((rs, n) -> new State(rs.getBoolean("deleted"), Jdbc.instant(rs, "purge_after"),
                        rs.getString("name"), rs.getBoolean("empty")))
                .single();
        boolean now = forGood || state.empty();
        if (state.deleted()) {
            if (forGood) {
                jdbc.sql("UPDATE household SET purge_after = now() WHERE id = :id").param("id", householdId).update();
                revokeDevices(householdId);
                return null;
            }
            return state.purgeAfter() != null && state.purgeAfter().isAfter(Instant.now()) ? state.purgeAfter() : null;
        }
        jdbc.sql("""
                        UPDATE device_token
                        SET owner_confirmed_until = NULL,
                            revoked_at = CASE WHEN :empty THEN coalesce(revoked_at, now()) ELSE revoked_at END
                        WHERE user_id IN (SELECT id FROM person WHERE household_id = :id)""")
                .param("empty", now).param("id", householdId).update();
        deleteCrashReportsAndFeedback(householdId);
        jdbc.sql("UPDATE pairing_code SET revoked_at = now() WHERE household_id = :id AND used_at IS NULL AND revoked_at IS NULL")
                .param("id", householdId).update();
        cancelTransfers(householdId);
        Instant purgeAfter = jdbc.sql("""
                        UPDATE household SET deleted_at = now(), sources_removed_at = NULL,
                                             purge_after = now() + make_interval(days => :days)
                        WHERE id = :id RETURNING purge_after""")
                .param("days", now ? 0 : properties.restoreDays()).param("id", householdId)
                .query((rs, n) -> Jdbc.instant(rs, "purge_after")).single();
        String when = DATE.format(purgeAfter);
        changes.inform(householdId, "Dom usunięty w RecipeDealer", forGood ? """
                Dom „%s” został usunięty na stałe %s, razem ze wszystkimi przepisami.
                """.formatted(state.name(), how) : state.empty() ? """
                Dom „%s” został usunięty %s. Nie było w nim przepisów, więc usunęliśmy go od razu na stałe.
                """.formatted(state.name(), how) : """
                Dom „%s” został usunięty %s.

                Do %s możesz go przywrócić: zaloguj się w aplikacji RecipeDealer kontem Google albo kodem z maila
                i wybierz „Przywróć dom”. Urządzenia domowników zaczną wtedy znowu działać.
                Zdjęcia i pliki przesłane z telefonu oraz udostępnienia, z których nie powstał przepis, usuwamy od razu.
                Po %s usuniemy dom na stałe.
                """.formatted(state.name(), how, when, when));
        return now ? null : purgeAfter;
    }

    private void revokeDevices(UUID householdId) {
        jdbc.sql("""
                        UPDATE device_token SET revoked_at = coalesce(revoked_at, now()), owner_confirmed_until = NULL
                        WHERE user_id IN (SELECT id FROM person WHERE household_id = :id)""")
                .param("id", householdId).update();
        deleteCrashReportsAndFeedback(householdId);
    }

    /**
     * Crash reports of the household's devices go when the household is deleted, not at the purge: their source
     * addresses and capture ids are source data (privacy policy §6, docs/crash-reporting.md §4). Its feedback goes
     * too (docs/feedback.md): a restored household comes back without it.
     */
    private void deleteCrashReportsAndFeedback(UUID householdId) {
        jdbc.sql("DELETE FROM crash_report WHERE household_id = :id").param("id", householdId).update();
        jdbc.sql("DELETE FROM feedback WHERE household_id = :id").param("id", householdId).update();
    }

    /** A deleted household that can be restored: its name, the end of the period and its own recipes. */
    public record DeletedHousehold(UUID householdId, String name, Instant restorableUntil, int recipes) {
    }

    /** The household if it is deleted and can still be restored (else empty). */
    public java.util.Optional<DeletedHousehold> restorable(UUID householdId) {
        return jdbc.sql("""
                        SELECT h.id, h.name, h.purge_after,
                               (SELECT count(*) FROM recipe r WHERE r.household_id = h.id AND r.deleted_at IS NULL
                                  AND r.merged_into IS NULL AND r.sample_pack IS NULL) AS recipes
                        FROM household h
                        WHERE h.id = :id AND h.deleted_at IS NOT NULL AND h.purge_after > now()""")
                .param("id", householdId)
                .query((rs, n) -> new DeletedHousehold(Jdbc.uuid(rs, "id"), rs.getString("name"),
                        Jdbc.instant(rs, "purge_after"), rs.getInt("recipes")))
                .optional();
    }

    /**
     * Restores a deleted household within its restore period (the owner after a login, or the admin): its paused
     * devices work again. {@code freshStart} ("Zacznij od nowa") also deletes all its recipes (tombstones in the sync
     * feed, purged in the background) and, after the commit, the captures that never became a recipe; persons,
     * devices, tags and limits stay. 409 {@code household_not_deleted} / {@code restore_period_over}.
     */
    @Transactional
    public DeletedHousehold restore(UUID householdId, boolean freshStart, String how) {
        lockHousehold(householdId);
        boolean deleted = jdbc.sql("SELECT deleted_at IS NOT NULL FROM household WHERE id = :id")
                .param("id", householdId).query(Boolean.class).single();
        if (!deleted) {
            throw ApiException.conflict("household_not_deleted", "the household is not deleted");
        }
        DeletedHousehold household = restorable(householdId).orElseThrow(() -> ApiException.conflict(
                "restore_period_over", "the restore period is over; the household is being deleted for good"));
        jdbc.sql("UPDATE household SET deleted_at = NULL, purge_after = NULL, sources_removed_at = NULL WHERE id = :id")
                .param("id", householdId).update();
        if (freshStart) {
            jdbc.sql("DELETE FROM recipe_key WHERE household_id = :id").param("id", householdId).update();
            jdbc.sql("""
                            UPDATE recipe SET deleted_at = now(), updated_at = now()
                            WHERE household_id = :id AND deleted_at IS NULL""")
                    .param("id", householdId).update();
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            sources.deleteUnapplied(householdId);
                        }
                    });
        }
        changes.inform(householdId, "Dom przywrócony w RecipeDealer", (freshStart ? """
                Dom „%s” został przywrócony %s, bez przepisów i udostępnień (zaczynasz od nowa).
                """ : """
                Dom „%s” został przywrócony %s. Urządzenia domowników działają znowu.
                """).formatted(household.name(), how));
        return household;
    }

    // --- helpers ---

    /** Serializes membership changes of one household (§7: limits and the owner would race otherwise). */
    public void lockHousehold(UUID householdId) {
        jdbc.sql("SELECT id FROM household WHERE id = :id FOR UPDATE").param("id", householdId).query(UUID.class).single();
    }

    /** 404 unless the person is a live person of the household. */
    public void requirePerson(UUID householdId, UUID personId) {
        boolean live = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM person WHERE id = :id AND household_id = :household
                                       AND deleted_at IS NULL)""")
                .param("id", personId).param("household", householdId).query(Boolean.class).single();
        if (!live) {
            throw new NotFoundException("person " + personId + " not found");
        }
    }

    public static ApiException ownerIdentityRequired() {
        return new ApiException(HttpStatus.FORBIDDEN, "owner_identity_required",
                "only the owner's Google account or address can do this");
    }

    private void removePersonRows(UUID householdId, UUID personId) {
        tokens.deletePerson(personId); // also cancels an open handover to the person
    }

    private void cancelTransfers(UUID householdId) {
        jdbc.sql("""
                        UPDATE owner_transfer SET cancelled_at = now()
                        WHERE household_id = :household AND accepted_at IS NULL AND cancelled_at IS NULL""")
                .param("household", householdId).update();
    }

    private int livePersons(UUID householdId) {
        return jdbc.sql("SELECT count(*) FROM person WHERE household_id = :id AND deleted_at IS NULL")
                .param("id", householdId).query(Integer.class).single();
    }

    /** The person a working device of the household belongs to; 404 otherwise. */
    private UUID deviceOwner(UUID householdId, UUID deviceId) {
        return jdbc.sql("""
                        SELECT d.user_id FROM device_token d JOIN person p ON p.id = d.user_id
                        WHERE d.id = :id AND p.household_id = :household AND p.deleted_at IS NULL""")
                .param("id", deviceId).param("household", householdId)
                .query(UUID.class).optional()
                .orElseThrow(() -> new NotFoundException("device " + deviceId + " not found"));
    }

    private LoginIdentities.Row liveLogin(UUID householdId, UUID loginId) {
        return identities.live(householdId).stream().filter(l -> l.id().equals(loginId)).findFirst()
                .orElseThrow(() -> new NotFoundException("login " + loginId + " not found"));
    }

    /** The principal with the device's current name (after a rename in the same request). */
    private DevicePrincipal principal(DevicePrincipal caller) {
        String name = jdbc.sql("SELECT device_name FROM device_token WHERE id = :id").param("id", caller.deviceId())
                .query(String.class).single();
        return new DevicePrincipal(caller.personId(), caller.personName(), caller.deviceId(), name,
                caller.householdId());
    }

    private static String describe(VerifiedIdentity identity) {
        return (identity.google() ? "konto Google " : "adres ") + identity.email();
    }

    static String name(String name) {
        String stripped = name == null ? "" : name.strip();
        if (stripped.isEmpty() || stripped.length() > 100) {
            throw ApiException.badRequest("name must be 1-100 characters");
        }
        return stripped;
    }
}
