package com.viaversion.mappingsgenerator.helper;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.viaversion.mappingsgenerator.ErrorStrategy;
import com.viaversion.mappingsgenerator.ManualRunner;
import com.viaversion.mappingsgenerator.MappingsLoader;
import com.viaversion.mappingsgenerator.util.GsonUtil;
import com.viaversion.mappingsgenerator.util.Version;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.jetbrains.annotations.NotNull;

import static com.viaversion.mappingsgenerator.MappingsOptimizer.MAPPINGS_DIR;
import static com.viaversion.mappingsgenerator.MappingsOptimizer.MAPPING_FILE_FORMAT;
import static com.viaversion.mappingsgenerator.MappingsOptimizer.OUTPUT_BACKWARDS_DIR;
import static com.viaversion.mappingsgenerator.MappingsOptimizer.OUTPUT_DIR;
import static com.viaversion.mappingsgenerator.MappingsOptimizer.OUTPUT_FILE_FORMAT;
import static com.viaversion.mappingsgenerator.MappingsOptimizer.OUTPUT_GLOBAL_IDENTIFIERS_FILE;
import static com.viaversion.mappingsgenerator.MappingsOptimizer.OUTPUT_IDENTIFIERS_FILE_FORMAT;

/**
 * Local helper UI for filling diff mappings.
 * <p>
 * This directly edits the diff json.
 */
public final class MappingUi {

    private static final String RESOURCE_BASE = "/com/viaversion/mappingsgenerator/helper/";
    private static final String[] SIMPLE_SECTIONS = {
        "blocks",
        "items",
        "sounds",
        "blockentities",
        "enchantments",
        "paintings",
        "entities",
        "particles",
        "argumenttypes",
        "statistics",
        "menus",
        "attributes",
        "recipe_serializers",
        "slot_displays",
        "data_component_type",
        "fluids",
        "mob_effects",
        "potions"
    };

    private static final String[] BLOCKER_SECTIONS = {"blockstates", "items", "entities", "sounds"};
    private static final int MAX_UNDO_HISTORY = 50;

    private final String defaultFrom;
    private final String defaultTo;
    private final AtomicBoolean regenerating = new AtomicBoolean();
    private final Map<String, JsonObject> mappingCache = new HashMap<>();
    private final Map<String, JsonArray> blockStateCache = new HashMap<>();
    private final Deque<UndoEntry> undoHistory = new ArrayDeque<>();
    private final SoundAssetLoader soundAssetLoader = new SoundAssetLoader();

    private MappingUi(final String defaultFrom, final String defaultTo) {
        this.defaultFrom = defaultFrom;
        this.defaultTo = defaultTo;
    }

    public static void main(final String[] args) throws IOException {
        final VersionPair defaultPair = defaultPair();
        final String defaultFrom = args.length > 0 ? args[0] : defaultPair.from();
        final String defaultTo = args.length > 1 ? args[1] : defaultPair.to();
        final int port = args.length > 2 ? Integer.parseInt(args[2]) : 8765;
        new MappingUi(defaultFrom, defaultTo).start(port);
    }

    private void start(final int port) throws IOException {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", safe(this::handleIndex));
        server.createContext("/sound-mapper.js", safe(this::handleSoundMapperJs));
        server.createContext("/api/versions", safe(this::handleVersions));
        server.createContext("/api/state", safe(this::handleState));
        server.createContext("/api/apply", safe(this::handleApply));
        server.createContext("/api/undo", safe(this::handleUndo));
        server.createContext("/api/regenerate-nbt", safe(this::handleRegenerateNbt));
        server.createContext("/api/move-current-output", safe(this::handleMoveCurrentOutput));
        server.createContext("/api/move-identifiers", safe(this::handleMoveIdentifiers));
        server.createContext("/api/sounds/metadata", safe(this::handleSoundMetadata));
        server.createContext("/api/sounds/subtitles", safe(this::handleSoundSubtitles));
        server.createContext("/api/sounds/audio", safe(this::handleSoundAudio));
        server.start();
        System.out.println("UI running at: http://127.0.0.1:" + port + "/");
    }

    private static HttpHandler safe(final HttpHandler handler) {
        return exchange -> {
            try {
                handler.handle(exchange);
            } catch (final Exception e) {
                final JsonObject response = new JsonObject();
                response.addProperty("error", exceptionMessage(e));
                try {
                    send(exchange, 500, "application/json", GsonUtil.GSON.toJson(response));
                } catch (final IOException ignored) {
                    // Response was already partially sent
                }
            }
        };
    }

    private static String exceptionMessage(final Throwable throwable) {
        final StringBuilder message = new StringBuilder();
        for (Throwable t = throwable; t != null; t = t.getCause()) {
            if (!message.isEmpty()) {
                message.append("\nCaused by: ");
            }
            message.append(t.getClass().getSimpleName());
            if (t.getMessage() != null) {
                message.append(": ").append(t.getMessage());
            }
        }
        return message.toString();
    }

    private void handleIndex(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.GET)) {
            return;
        }
        send(exchange, 200, "text/html", resource("mapping-ui.html"));
    }

    private void handleSoundMapperJs(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.GET)) {
            return;
        }
        send(exchange, 200, "text/javascript", resource("sound-mapper.js"));
    }

    private void handleVersions(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.GET)) {
            return;
        }

        final JsonObject response = new JsonObject();
        response.addProperty("defaultFrom", defaultFrom);
        response.addProperty("defaultTo", defaultTo);
        response.add("versions", versions());
        response.add("mappingPairs", mappingPairs());
        send(exchange, 200, "application/json", GsonUtil.GSON.toJson(response));
    }

    private void handleState(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.GET)) {
            return;
        }

        final Map<String, String> query = query(exchange);
        final VersionPair pair = pair(query.get("from"), query.get("to"));
        final Path diffPath = diffPath(pair);
        final JsonObject response = new JsonObject();
        response.addProperty("from", pair.from());
        response.addProperty("to", pair.to());
        response.addProperty("backwards", pair.backwards());
        response.addProperty("diffPath", diffPath.toString());
        response.add("sourceStates", blockStates(pair.from()));
        response.add("targetStates", blockStates(pair.to()));
        response.add("diffEntries", diffEntries(diffPath));
        response.add("simpleMappings", simpleMappings(pair, diffPath));
        response.addProperty("undoCount", undoHistory.size());
        send(exchange, 200, "application/json", GsonUtil.GSON.toJson(response));
    }

    private void handleRegenerateNbt(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.POST)) {
            return;
        }
        if (!regenerating.compareAndSet(false, true)) {
            send(exchange, 409, "application/json", "{\"error\":\"NBT regeneration is already running\"}");
            return;
        }

        final long start = System.nanoTime();
        try {
            ManualRunner.regenerateNbtOutputFiles(ErrorStrategy.ERROR);
            final JsonObject response = new JsonObject();
            response.addProperty("durationMs", (System.nanoTime() - start) / 1_000_000);
            send(exchange, 200, "application/json", GsonUtil.GSON.toJson(response));
        } catch (final Exception e) {
            final JsonObject response = new JsonObject();
            response.addProperty("error", exceptionMessage(e));
            send(exchange, 500, "application/json", GsonUtil.GSON.toJson(response));
        } finally {
            regenerating.set(false);
        }
    }

    private void handleMoveCurrentOutput(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.POST)) {
            return;
        }

        final VersionPair pair = requestPair(exchange);
        final boolean backwards = pair.backwards();
        final Path source = (backwards ? OUTPUT_BACKWARDS_DIR : OUTPUT_DIR).resolve(OUTPUT_FILE_FORMAT.formatted(pair.from(), pair.to()));
        final Path targetDir = backwards ? viaBackwardsDataDir() : viaVersionResourceDir();
        sendCopyResult(exchange, copyFiles(source, targetDir));
    }

    private void handleMoveIdentifiers(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.POST)) {
            return;
        }

        final VersionPair pair = requestPair(exchange);
        final Set<Path> sources = new LinkedHashSet<>();
        sources.add(OUTPUT_DIR.resolve(OUTPUT_IDENTIFIERS_FILE_FORMAT.formatted(pair.from())));
        sources.add(OUTPUT_DIR.resolve(OUTPUT_IDENTIFIERS_FILE_FORMAT.formatted(pair.to())));
        sources.add(OUTPUT_DIR.resolve(OUTPUT_GLOBAL_IDENTIFIERS_FILE));
        sendCopyResult(exchange, copyFiles(sources, viaVersionDataDir()));
    }

    private VersionPair requestPair(final HttpExchange exchange) throws IOException {
        final String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        final JsonObject request = GsonUtil.GSON.fromJson(body, JsonObject.class);
        return pair(string(request, "from"), string(request, "to"));
    }

    private static CopyResult copyFiles(final Path source, final Path targetDir) throws IOException {
        return copyFiles(Set.of(source), targetDir);
    }

    private static CopyResult copyFiles(final Set<Path> sources, final Path targetDir) throws IOException {
        final JsonArray copied = new JsonArray();
        final JsonArray missing = new JsonArray();
        Files.createDirectories(targetDir);
        for (final Path source : sources) {
            if (!Files.exists(source)) {
                missing.add(source.toString());
                continue;
            }

            final Path target = targetDir.resolve(source.getFileName());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
            copied.add(target.toString());
        }
        return new CopyResult(copied, missing);
    }

    private void handleSoundMetadata(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.GET)) {
            return;
        }

        final Map<String, String> query = query(exchange);
        final VersionPair pair = pair(query.get("from"), query.get("to"));
        final JsonObject response = soundAssetLoader.loadPair(
            pair.from(),
            pair.to(),
            query.get("fromAsset"),
            query.get("toAsset")
        );
        send(exchange, 200, "application/json", GsonUtil.GSON.toJson(response));
    }

    private void handleSoundSubtitles(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.GET)) {
            return;
        }

        final String version = query(exchange).get("version");
        if (version == null || version.isBlank()) {
            send(exchange, 400, "application/json", "{\"error\":\"Missing version\"}");
            return;
        }

        final JsonObject subtitles = new JsonObject();
        for (final Map.Entry<String, String> entry : soundAssetLoader.loadSubtitles(version.trim()).entrySet()) {
            subtitles.addProperty(entry.getKey(), entry.getValue());
        }
        final JsonObject response = new JsonObject();
        response.addProperty("version", version.trim());
        response.add("subtitles", subtitles);
        send(exchange, 200, "application/json", GsonUtil.GSON.toJson(response));
    }

    private void handleSoundAudio(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.GET)) {
            return;
        }

        final String hash = query(exchange).get("hash");
        final byte[] audio;
        try {
            audio = soundAssetLoader.loadAudioBytes(hash);
        } catch (final IllegalArgumentException e) {
            send(exchange, 400, "application/json", "{\"error\":\"Invalid sound hash\"}");
            return;
        }
        if (audio == null) {
            send(exchange, 404, "application/json", "{\"error\":\"Sound asset not found\"}");
            return;
        }
        sendBytes(exchange, 200, "audio/ogg", audio, "public, max-age=31536000, immutable");
    }

    private static void sendCopyResult(final HttpExchange exchange, final CopyResult result) throws IOException {
        final JsonObject response = new JsonObject();
        response.add("copied", result.copied());
        response.add("missing", result.missing());
        send(exchange, result.copied().isEmpty() ? 404 : 200, "application/json", GsonUtil.GSON.toJson(response));
    }

    private static Path ideaProjectsDir() {
        final Path parent = Path.of("").toAbsolutePath().getParent();
        if (parent != null && (Files.exists(parent.resolve("ViaVersion")) || Files.exists(parent.resolve("viaversion"))
            || Files.exists(parent.resolve("ViaBackwards")) || Files.exists(parent.resolve("viabackwards")))) {
            return parent;
        }
        return Path.of(System.getProperty("user.home"), "IdeaProjects");
    }

    private static Path viaVersionResourceDir() {
        Path base = ideaProjectsDir().resolve("ViaVersion");
        if (!Files.exists(base)) {
            base = ideaProjectsDir().resolve("viaversion");
        }
        return base.resolve("common").resolve("src").resolve("main").resolve("resources")
            .resolve("assets").resolve("viaversion");
    }

    private static Path viaVersionDataDir() {
        return viaVersionResourceDir().resolve("data");
    }

    private static Path viaBackwardsDataDir() {
        Path base = ideaProjectsDir().resolve("ViaBackwards");
        if (!Files.exists(base)) {
            base = ideaProjectsDir().resolve("viabackwards");
        }
        return base.resolve("common").resolve("src").resolve("main").resolve("resources")
            .resolve("assets").resolve("viabackwards").resolve("data");
    }

    private void handleApply(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.POST)) {
            return;
        }

        final String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        final JsonObject request = GsonUtil.GSON.fromJson(body, JsonObject.class);
        final VersionPair pair = pair(string(request, "from"), string(request, "to"));
        final Path diffPath = diffPath(pair);
        final String section = request.has("section") ? request.get("section").getAsString() : "blockstates";
        final JsonObject entries = request.getAsJsonObject("entries");
        final boolean overwrite = !request.has("overwrite") || request.get("overwrite").getAsBoolean();
        if (entries == null || entries.isEmpty()) {
            send(exchange, 400, "application/json", "{\"error\":\"No entries provided\"}");
            return;
        }

        final String priorContent = Files.exists(diffPath) ? Files.readString(diffPath) : null;
        final ApplyResult result;
        try {
            result = "blockstates".equals(section)
                ? applyBlockstates(diffPath, entries, overwrite)
                : applySection(diffPath, section, entries, overwrite);
        } catch (final ApplyConflictException e) {
            send(exchange, 409, "application/json", e.getMessage());
            return;
        }

        if (result.written() != 0 || result.removed() != 0) {
            pushUndo(diffPath, priorContent, string(request, "undoGroup"));
        }

        final JsonObject response = new JsonObject();
        response.addProperty("written", result.written());
        response.addProperty("skipped", result.skipped());
        response.addProperty("removed", result.removed());
        response.addProperty("undoCount", undoHistory.size());
        response.addProperty("path", diffPath.toString());
        send(exchange, 200, "application/json", GsonUtil.GSON.toJson(response));
    }

    private void pushUndo(final Path path, final String content, final String group) {
        undoHistory.push(new UndoEntry(path, content, group));
        while (undoHistory.size() > MAX_UNDO_HISTORY) {
            undoHistory.removeLast();
        }
    }

    private void handleUndo(final HttpExchange exchange) throws IOException {
        if (!method(exchange, RequestMethod.POST)) {
            return;
        }

        final UndoEntry first = undoHistory.poll();
        if (first == null) {
            send(exchange, 404, "application/json", "{\"error\":\"Nothing to undo\"}");
            return;
        }

        // Applies of one action share an undo group; the oldest snapshot per file wins
        final Map<Path, String> contents = new LinkedHashMap<>();
        contents.put(first.path(), first.content());
        while (first.group() != null && !undoHistory.isEmpty() && first.group().equals(undoHistory.peek().group())) {
            final UndoEntry entry = undoHistory.poll();
            contents.put(entry.path(), entry.content());
        }

        final JsonArray restored = new JsonArray();
        for (final Map.Entry<Path, String> entry : contents.entrySet()) {
            if (entry.getValue() == null) {
                Files.deleteIfExists(entry.getKey());
            } else {
                Files.writeString(entry.getKey(), entry.getValue(), StandardCharsets.UTF_8);
            }
            restored.add(entry.getKey().toString());
        }

        final JsonObject response = new JsonObject();
        response.add("restored", restored);
        response.addProperty("undoCount", undoHistory.size());
        send(exchange, 200, "application/json", GsonUtil.GSON.toJson(response));
    }

    private ApplyResult applyBlockstates(final Path diffPath, final JsonObject entries, final boolean overwrite) throws IOException {
        final JsonObject diff = loadOrCreateDiff(diffPath);
        JsonObject blockstates = diff.getAsJsonObject("blockstates");
        if (blockstates == null) {
            blockstates = new JsonObject();
            diff.add("blockstates", blockstates);
        }

        final JsonArray conflicts = new JsonArray();
        for (final Map.Entry<String, JsonElement> entry : entries.entrySet()) {
            final String key = entry.getKey();
            final String value = entry.getValue().getAsString();
            collectBareFallbackConflict(blockstates, key, overwrite, conflicts);
            if (blockstates.has(key) && diffValue(blockstates.get(key)).equals(value) && !isCompact(key, value)) {
                continue;
            }
            if (!overwrite && blockstates.has(key) && !diffValue(blockstates.get(key)).isEmpty()) {
                conflicts.add(key);
            }
            collectCompactConflicts(blockstates, key, value, overwrite, conflicts);
        }
        if (!conflicts.isEmpty()) {
            final JsonObject response = new JsonObject();
            response.addProperty("error", "Conflicting non-empty mappings");
            response.add("conflicts", conflicts);
            throw new ApplyConflictException(GsonUtil.GSON.toJson(response));
        }

        int written = 0;
        int skipped = 0;
        int removed = 0;
        for (final Map.Entry<String, JsonElement> entry : entries.entrySet()) {
            final String key = entry.getKey();
            final String value = entry.getValue().getAsString();
            removed += removeBareFallbackForSpecific(blockstates, key, overwrite);
            if (isCoveredByExistingCompact(blockstates, key, value)) {
                skipped++;
                continue;
            }
            if (blockstates.has(key) && diffValue(blockstates.get(key)).equals(value)) {
                removed += removeEntriesCoveredByCompact(blockstates, key, value, overwrite);
                skipped++;
                continue;
            }

            blockstates.addProperty(key, value);
            removed += removeEntriesCoveredByCompact(blockstates, key, value, overwrite);
            written++;
        }
        if (written != 0 || removed != 0) {
            Files.createDirectories(diffPath.getParent());
            Files.writeString(diffPath, GsonUtil.GSON.toJson(diff), StandardCharsets.UTF_8);
        }
        return new ApplyResult(written, skipped, removed);
    }

    private ApplyResult applySection(final Path diffPath, final String section, final JsonObject entries, final boolean overwrite) throws IOException {
        final JsonObject diff = loadOrCreateDiff(diffPath);
        JsonObject sectionObject = diff.getAsJsonObject(section);
        if (sectionObject == null) {
            sectionObject = new JsonObject();
            diff.add(section, sectionObject);
        }

        final JsonArray conflicts = new JsonArray();
        for (final Map.Entry<String, JsonElement> entry : entries.entrySet()) {
            final String key = entry.getKey();
            final String value = entry.getValue().getAsString();
            if (!overwrite && sectionObject.has(key) && !diffValue(sectionObject.get(key)).equals(value)) {
                conflicts.add(key);
            }
        }
        if (!conflicts.isEmpty()) {
            final JsonObject response = new JsonObject();
            response.addProperty("error", "Conflicting mappings");
            response.add("conflicts", conflicts);
            throw new ApplyConflictException(GsonUtil.GSON.toJson(response));
        }

        int written = 0;
        int skipped = 0;
        for (final Map.Entry<String, JsonElement> entry : entries.entrySet()) {
            final String key = entry.getKey();
            final String value = entry.getValue().getAsString();
            if (sectionObject.has(key) && diffValue(sectionObject.get(key)).equals(value)) {
                skipped++;
                continue;
            }

            sectionObject.addProperty(key, value);
            written++;
        }
        if (written != 0) {
            Files.createDirectories(diffPath.getParent());
            Files.writeString(diffPath, GsonUtil.GSON.toJson(diff), StandardCharsets.UTF_8);
        }
        return new ApplyResult(written, skipped, 0);
    }

    private JsonArray blockStates(final String version) throws IOException {
        final JsonArray cachedStates = blockStateCache.get(version);
        if (cachedStates != null) {
            return cachedStates;
        }

        final JsonObject mapping = loadMapping(version);
        if (mapping == null || !mapping.has("blockstates")) {
            throw new IllegalStateException("No blockstates found for " + version);
        }

        final JsonArray states = new JsonArray();
        for (final JsonElement element : mapping.getAsJsonArray("blockstates")) {
            states.add(parseState(element.getAsString()));
        }
        blockStateCache.put(version, states);
        return states;
    }

    private JsonArray diffEntries(final Path diffPath) throws IOException {
        final JsonArray entries = new JsonArray();
        final JsonObject diff = loadOrCreateDiff(diffPath);
        final JsonObject blockstates = diff.getAsJsonObject("blockstates");
        if (blockstates == null) {
            return entries;
        }

        for (final Map.Entry<String, JsonElement> entry : blockstates.entrySet()) {
            final JsonObject object = parseState(entry.getKey());
            object.addProperty("value", diffValue(entry.getValue()));
            entries.add(object);
        }
        return entries;
    }

    private JsonObject simpleMappings(final VersionPair pair, final Path diffPath) throws IOException {
        final JsonObject sourceMapping = loadMapping(pair.from());
        final JsonObject targetMapping = loadMapping(pair.to());
        final JsonObject diff = loadOrCreateDiff(diffPath);
        final JsonObject mappings = new JsonObject();
        for (final String section : SIMPLE_SECTIONS) {
            final JsonObject sectionEntries = diff.getAsJsonObject(section);
            if (sectionEntries == null) {
                continue;
            }
            if (sourceMapping == null || targetMapping == null || !sourceMapping.has(section) || !targetMapping.has(section)
                || !sourceMapping.get(section).isJsonArray() || !targetMapping.get(section).isJsonArray()) {
                continue;
            }

            final JsonObject object = new JsonObject();
            object.add("source", sourceMapping.getAsJsonArray(section));
            object.add("target", targetMapping.getAsJsonArray(section));
            object.add("entries", entries(sectionEntries));
            mappings.add(section, object);
        }
        return mappings;
    }

    private JsonObject loadMapping(final String version) throws IOException {
        final JsonObject cachedMapping = mappingCache.get(version);
        if (cachedMapping != null) {
            return cachedMapping;
        }

        final JsonObject mapping = MappingsLoader.load(MAPPING_FILE_FORMAT.formatted(version));
        if (mapping != null) {
            mappingCache.put(version, mapping);
        }
        return mapping;
    }

    private static void addNameMapping(final JsonObject mappings, final JsonObject sourceMapping, final JsonObject diff, final String section, final String sourceKey) {
        if (sourceMapping == null || !sourceMapping.has(sourceKey) || !sourceMapping.get(sourceKey).isJsonArray()) {
            return;
        }

        final JsonObject object = new JsonObject();
        object.add("source", sourceMapping.getAsJsonArray(sourceKey));
        object.add("entries", entries(diff.getAsJsonObject(section)));
        mappings.add(section, object);
    }

    private static JsonArray entries(final JsonObject object) {
        final JsonArray entries = new JsonArray();
        if (object == null) {
            return entries;
        }

        for (final Map.Entry<String, JsonElement> entry : object.entrySet()) {
            final JsonObject item = new JsonObject();
            item.addProperty("key", entry.getKey());
            item.addProperty("value", diffValue(entry.getValue()));
            entries.add(item);
        }
        return entries;
    }

    private JsonObject loadOrCreateDiff(final Path diffPath) throws IOException {
        if (!Files.exists(diffPath)) {
            return new JsonObject();
        }

        try (final BufferedReader reader = Files.newBufferedReader(diffPath)) {
            return GsonUtil.GSON.fromJson(reader, JsonObject.class);
        }
    }

    private JsonArray versions() throws IOException {
        final JsonArray array = new JsonArray();
        mappingVersions().forEach(array::add);
        return array;
    }

    private JsonArray mappingPairs() throws IOException {
        final JsonArray array = new JsonArray();
        for (final VersionPair pair : diffPairs()) {
            final JsonObject object = new JsonObject();
            object.addProperty("from", pair.from());
            object.addProperty("to", pair.to());
            object.addProperty("backwards", pair.backwards());
            object.addProperty("unresolved", unresolvedEntries(pair));
            array.add(object);
        }
        return array;
    }

    /**
     * Returns the number of empty diff entries in sections that block an error-free nbt generation.
     */
    private int unresolvedEntries(final VersionPair pair) throws IOException {
        final JsonObject diff = loadOrCreateDiff(diffPath(pair));
        int count = 0;
        for (final String section : BLOCKER_SECTIONS) {
            final JsonObject sectionObject = diff.getAsJsonObject(section);
            if (sectionObject == null) {
                continue;
            }

            for (final Map.Entry<String, JsonElement> entry : sectionObject.entrySet()) {
                if (entry.getValue().isJsonPrimitive() && entry.getValue().getAsString().isEmpty()) {
                    count++;
                }
            }
        }
        return count;
    }

    private static VersionPair defaultPair() throws IOException {
        final TreeSet<VersionPair> diffPairs = diffPairs();
        if (!diffPairs.isEmpty()) {
            VersionPair latestForward = null;
            for (final VersionPair pair : diffPairs) {
                if (!pair.backwards()) {
                    latestForward = pair;
                }
            }
            return latestForward != null ? latestForward : diffPairs.last();
        }

        final TreeSet<String> versions = mappingVersions();
        if (versions.size() < 2) {
            throw new IllegalStateException("Need at least two mapping files to choose default versions");
        }

        final String newest = versions.pollLast();
        return new VersionPair(versions.last(), newest);
    }

    private static TreeSet<VersionPair> diffPairs() throws IOException {
        final TreeSet<VersionPair> pairs = new TreeSet<>((first, second) -> {
            final int fromCompare = Version.compare(first.from(), second.from());
            if (fromCompare != 0) {
                return fromCompare;
            }
            return Version.compare(first.to(), second.to());
        });
        final Path diffDir = MAPPINGS_DIR.resolve("diff");
        if (!Files.isDirectory(diffDir)) {
            return pairs;
        }

        try (final Stream<@NotNull Path> paths = Files.list(diffDir)) {
            paths.map(path -> path.getFileName().toString())
                .map(MappingUi::parseDiffPair)
                .filter(Objects::nonNull)
                .forEach(pairs::add);
        }
        return pairs;
    }

    private static VersionPair parseDiffPair(final String name) {
        if (!name.startsWith("mapping-") || !name.endsWith(".json")) {
            return null;
        }

        final String pair = name.substring("mapping-".length(), name.length() - ".json".length());
        final int separator = pair.indexOf("to");
        if (separator == -1) {
            return null;
        }
        return new VersionPair(pair.substring(0, separator), pair.substring(separator + "to".length()));
    }

    private static TreeSet<String> mappingVersions() throws IOException {
        final TreeSet<String> versions = new TreeSet<>(Version::compare);
        try (final Stream<@NotNull Path> paths = Files.list(MAPPINGS_DIR)) {
            paths.map(path -> path.getFileName().toString())
                .filter(name -> name.startsWith("mapping-") && name.endsWith(".json"))
                .map(name -> name.substring("mapping-".length(), name.length() - ".json".length()))
                .forEach(versions::add);
        }
        return versions;
    }

    private static void collectCompactConflicts(
        final JsonObject blockstates,
        final String key,
        final String value,
        final boolean overwrite,
        final JsonArray conflicts
    ) {
        if (!isCompact(key, value)) {
            return;
        }

        final String keyPrefix = key + "[";
        for (final Map.Entry<String, JsonElement> entry : blockstates.entrySet()) {
            final String existingKey = entry.getKey();
            if (!existingKey.startsWith(keyPrefix)) {
                continue;
            }

            final String existingValue = diffValue(entry.getValue());
            if (existingValue.isEmpty() || existingValue.equals(compactValue(value, existingKey))) {
                continue;
            }
            if (!overwrite) {
                conflicts.add(existingKey);
            }
        }
    }

    private static void collectBareFallbackConflict(
        final JsonObject blockstates,
        final String key,
        final boolean overwrite,
        final JsonArray conflicts
    ) {
        if (overwrite) {
            return;
        }

        final String bareKey = bareKey(key);
        if (bareKey == null) {
            return;
        }

        final JsonElement bareElement = blockstates.get(bareKey);
        if (bareElement != null && !diffValue(bareElement).isEmpty()) {
            conflicts.add(bareKey);
        }
    }

    private static int removeBareFallbackForSpecific(final JsonObject blockstates, final String key, final boolean overwrite) {
        final String bareKey = bareKey(key);
        if (bareKey == null || !blockstates.has(bareKey)) {
            return 0;
        }

        final String bareValue = diffValue(blockstates.get(bareKey));
        if (!overwrite && !bareValue.isEmpty()) {
            return 0;
        }

        blockstates.remove(bareKey);
        return 1;
    }

    private static int removeEntriesCoveredByCompact(
        final JsonObject blockstates,
        final String key,
        final String value,
        final boolean overwrite
    ) {
        if (!isCompact(key, value)) {
            return 0;
        }

        int removed = 0;
        final String keyPrefix = key + "[";
        for (final String existingKey : Set.copyOf(blockstates.keySet())) {
            if (!existingKey.startsWith(keyPrefix)) {
                continue;
            }

            final String existingValue = diffValue(blockstates.get(existingKey));
            if (overwrite || existingValue.isEmpty() || existingValue.equals(compactValue(value, existingKey))) {
                blockstates.remove(existingKey);
                removed++;
            }
        }
        return removed;
    }

    private static boolean isCoveredByExistingCompact(final JsonObject blockstates, final String key, final String value) {
        final int propertyStart = key.indexOf('[');
        if (propertyStart == -1) {
            return false;
        }

        final String compactKey = key.substring(0, propertyStart);
        final JsonElement compactElement = blockstates.get(compactKey);
        if (compactElement == null) {
            return false;
        }

        final String compactValue = diffValue(compactElement);
        return isCompact(compactKey, compactValue) && compactValue(compactValue, key).equals(value);
    }

    private static boolean isCompact(final String key, final String value) {
        return key.indexOf('[') == -1 && value.endsWith("[");
    }

    private static String compactValue(final String compactValue, final String fullKey) {
        return compactValue + fullKey.substring(fullKey.indexOf('[') + 1);
    }

    /**
     * Returns the diff value as a string, or the json text of rule objects.
     */
    private static String diffValue(final JsonElement element) {
        return element.isJsonPrimitive() ? element.getAsString() : element.toString();
    }

    private static String bareKey(final String key) {
        final int propertyStart = key.indexOf('[');
        return propertyStart == -1 ? null : key.substring(0, propertyStart);
    }

    private VersionPair pair(final String from, final String to) {
        return new VersionPair(
            from == null || from.isBlank() ? defaultFrom : from,
            to == null || to.isBlank() ? defaultTo : to
        );
    }

    private static Path diffPath(final VersionPair pair) {
        return MAPPINGS_DIR.resolve("diff").resolve("mapping-" + pair.from() + "to" + pair.to() + ".json");
    }

    private static Map<String, String> query(final HttpExchange exchange) {
        final String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) {
            return Map.of();
        }

        final Map<String, String> values = new HashMap<>();
        for (final String part : query.split("&")) {
            final String[] split = part.split("=", 2);
            final String key = URLDecoder.decode(split[0], StandardCharsets.UTF_8);
            final String value = split.length == 2 ? URLDecoder.decode(split[1], StandardCharsets.UTF_8) : "";
            values.put(key, value);
        }
        return values;
    }

    private static String string(final JsonObject object, final String key) {
        return object.has(key) ? object.get(key).getAsString() : null;
    }

    private static JsonObject parseState(final String raw) {
        final JsonObject object = new JsonObject();
        object.addProperty("raw", raw);

        final int start = raw.indexOf('[');
        if (start == -1 || !raw.endsWith("]")) {
            object.addProperty("block", raw);
            object.add("properties", new JsonObject());
            return object;
        }

        object.addProperty("block", raw.substring(0, start));
        final JsonObject properties = new JsonObject();
        final String propertyString = raw.substring(start + 1, raw.length() - 1);
        for (final String property : propertyString.split(",")) {
            final String[] split = property.split("=", 2);
            if (split.length == 2) {
                properties.addProperty(split[0], split[1]);
            }
        }
        object.add("properties", properties);
        return object;
    }

    private static String resource(final String name) throws IOException {
        final String path = RESOURCE_BASE + name;
        try (final InputStream stream = MappingUi.class.getResourceAsStream(path)) {
            if (stream == null) {
                throw new IOException("Missing resource " + path);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void send(final HttpExchange exchange, final int status, final String contentType, final String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (final OutputStream outputStream = exchange.getResponseBody()) {
            outputStream.write(bytes);
        }
    }

    private static void sendBytes(
        final HttpExchange exchange,
        final int status,
        final String contentType,
        final byte[] bytes,
        final String cacheControl
    ) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        if (cacheControl != null) {
            exchange.getResponseHeaders().set("Cache-Control", cacheControl);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (final OutputStream outputStream = exchange.getResponseBody()) {
            outputStream.write(bytes);
        }
    }

    private static boolean method(final HttpExchange exchange, final RequestMethod method) throws IOException {
        if (method.matches(exchange)) {
            return true;
        }

        exchange.getResponseHeaders().set("Allow", method.value());
        if (exchange.getRequestURI().getPath().startsWith("/api/")) {
            send(exchange, 405, "application/json", "{\"error\":\"Method not allowed\"}");
        } else {
            send(exchange, 405, "text/plain", "Method not allowed");
        }
        return false;
    }

    private record VersionPair(String from, String to) {
        private boolean backwards() {
            return Version.isBackwards(from, to);
        }
    }

    private record ApplyResult(int written, int skipped, int removed) {
    }

    private record UndoEntry(Path path, String content, String group) {
    }

    private record CopyResult(JsonArray copied, JsonArray missing) {
    }

    private static final class ApplyConflictException extends RuntimeException {
        private ApplyConflictException(final String message) {
            super(message);
        }
    }

    private enum RequestMethod {
        GET,
        POST;

        private boolean matches(final HttpExchange exchange) {
            return value().equals(exchange.getRequestMethod());
        }

        private String value() {
            return name();
        }
    }
}
