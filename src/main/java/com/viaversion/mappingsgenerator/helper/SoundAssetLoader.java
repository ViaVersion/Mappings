package com.viaversion.mappingsgenerator.helper;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.viaversion.mappingsgenerator.util.GsonUtil;
import com.viaversion.mappingsgenerator.util.PathUtil;
import com.viaversion.mappingsgenerator.util.Version;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads vanilla Minecraft sound events, audio clips, and subtitles from local .minecraft or Mojang CDN.
 */
final class SoundAssetLoader {

    private static final String VERSION_MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String RESOURCES_BASE_URL = "https://resources.download.minecraft.net/";
    private static final String SOUND_PREFIX = "minecraft/sounds/";
    private static final String SOUND_SUFFIX = ".ogg";
    private static final Pattern HASH_PATTERN = Pattern.compile("^[0-9a-f]{40}$");
    private static final int MANIFEST_VERSION_LIMIT = 40;
    private static final int MAX_EVENT_DEPTH = 16;

    private final Path minecraftDir;
    private final Path cacheDir;
    private final Path nextReleasePath;
    private final Path lastSnapshotPath;
    private final boolean allowRemoteFetch;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<String, LoadedVersion> versionCache = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> subtitleCache = new ConcurrentHashMap<>();
    private volatile JsonObject manifestCache;

    SoundAssetLoader() {
        this(
            PathUtil.minecraftDir(),
            Path.of(System.getProperty("java.io.tmpdir"), "via-mappings-assets"),
            Path.of("next_release.txt"),
            Path.of("last_snapshot.txt"),
            true
        );
    }

    SoundAssetLoader(
        final Path minecraftDir,
        final Path cacheDir,
        final Path nextReleasePath,
        final Path lastSnapshotPath,
        final boolean allowRemoteFetch
    ) {
        this.minecraftDir = minecraftDir;
        this.cacheDir = cacheDir;
        this.nextReleasePath = nextReleasePath;
        this.lastSnapshotPath = lastSnapshotPath;
        this.allowRemoteFetch = allowRemoteFetch;
    }

    void setManifestForTest(final JsonObject manifest) {
        this.manifestCache = manifest;
    }

    List<String> listAvailableVersions() {
        final Set<String> versions = new LinkedHashSet<>();
        if (allowRemoteFetch || manifestCache != null) {
            final JsonObject manifest = manifest();
            if (manifest != null && manifest.has("versions")) {
                int added = 0;
                for (final JsonElement element : manifest.getAsJsonArray("versions")) {
                    if (added >= MANIFEST_VERSION_LIMIT) {
                        break;
                    }
                    final String id = str(element.getAsJsonObject().get("id"));
                    if (!id.isEmpty()) {
                        versions.add(id);
                        added++;
                    }
                }
            }
        }

        final Set<String> local = new HashSet<>();
        collectDirectoryVersions(minecraftDir.resolve("versions"), local);
        collectCachedVersions(cacheDir.resolve("versions"), local);
        final List<String> sortedLocal = new ArrayList<>(local);
        sortedLocal.sort((final String first, final String second) -> Version.compare(second, first));
        versions.addAll(sortedLocal);
        return List.copyOf(versions);
    }

    String resolveAssetVersion(final String requestedVersion, final String overrideVersion) {
        if (overrideVersion != null && !overrideVersion.isBlank()) {
            return overrideVersion.trim();
        }
        if (requestedVersion == null || requestedVersion.isBlank()) {
            return "";
        }

        final String trimmed = requestedVersion.trim();
        if (hasVersionMetadata(trimmed)) {
            return trimmed;
        }

        if (trimmed.equals(readTrimmed(nextReleasePath))) {
            final String lastSnapshot = readTrimmed(lastSnapshotPath);
            if (!lastSnapshot.isEmpty() && (hasVersionMetadata(lastSnapshot) || allowRemoteFetch)) {
                return lastSnapshot;
            }
            final String localSnapshot = findLocalSnapshot(trimmed);
            return localSnapshot != null ? localSnapshot : trimmed;
        }

        if (allowRemoteFetch) {
            return trimmed;
        }
        final String localSnapshot = findLocalSnapshot(trimmed);
        return localSnapshot != null ? localSnapshot : trimmed;
    }

    JsonObject loadPair(
        final String fromVersion,
        final String toVersion,
        final String fromOverride,
        final String toOverride
    ) throws IOException {
        final String resolvedFrom = resolveAssetVersion(fromVersion, fromOverride);
        final String resolvedTo = resolveAssetVersion(toVersion, toOverride);
        final LoadedVersion fromLoaded = loadVersion(resolvedFrom);
        final LoadedVersion toLoaded = loadVersion(resolvedTo);

        final JsonArray availableArray = new JsonArray();
        listAvailableVersions().forEach(availableArray::add);

        final JsonObject response = new JsonObject();
        response.addProperty("fromAssetVersion", resolvedFrom);
        response.addProperty("toAssetVersion", resolvedTo);
        response.add("availableAssetVersions", availableArray);
        response.addProperty("fromSubtitlesCached", fromLoaded.subtitlesLoaded());
        response.addProperty("toSubtitlesCached", toLoaded.subtitlesLoaded());
        if (fromLoaded.warning() != null) {
            response.addProperty("fromWarning", fromLoaded.warning());
        }
        if (toLoaded.warning() != null) {
            response.addProperty("toWarning", toLoaded.warning());
        }
        response.add("sourceEvents", serializeEvents(fromLoaded.events()));
        response.add("targetEvents", serializeEvents(toLoaded.events()));
        return response;
    }

    Map<String, String> loadSubtitles(final String versionId) throws IOException {
        if (versionId == null || versionId.isBlank()) {
            return Map.of();
        }
        final Map<String, String> cached = subtitleCache.get(versionId);
        if (cached != null) {
            return cached;
        }

        Map<String, String> subtitles = readCachedOrLocalSubtitles(versionId);
        if (subtitles == null && allowRemoteFetch) {
            final JsonObject versionJson = loadVersionMetadata(versionId);
            final String jarUrl = versionJson != null ? clientDownloadUrl(versionJson) : "";
            if (!jarUrl.isEmpty()) {
                final byte[] jarBytes = downloadBytes(jarUrl);
                if (jarBytes != null) {
                    subtitles = extractRemoteSubtitles(versionId, jarBytes);
                }
            }
        }
        if (subtitles == null) {
            return Map.of();
        }

        subtitleCache.put(versionId, subtitles);
        final LoadedVersion existing = versionCache.get(versionId);
        if (existing != null && !existing.subtitlesLoaded()) {
            versionCache.put(versionId, existing.withSubtitles(subtitles));
        }
        return subtitles;
    }

    byte[] loadAudioBytes(final String hash) throws IOException {
        if (hash == null || !HASH_PATTERN.matcher(hash).matches()) {
            throw new IllegalArgumentException("Invalid sound hash");
        }
        return loadObjectBytes(hash);
    }

    static Map<String, SoundEventData> parseSoundsJson(
        final JsonObject soundsJson,
        final Map<String, String> soundPathToHash,
        final Map<String, String> translations
    ) {
        final Map<String, JsonObject> normalizedEvents = new LinkedHashMap<>();
        for (final Map.Entry<String, JsonElement> entry : soundsJson.entrySet()) {
            if (entry.getValue().isJsonObject()) {
                normalizedEvents.put(stripNamespace(entry.getKey()), entry.getValue().getAsJsonObject());
            }
        }

        final Map<String, SoundEventData> parsed = new LinkedHashMap<>();
        for (final Map.Entry<String, JsonObject> entry : normalizedEvents.entrySet()) {
            final String eventId = entry.getKey();
            final JsonObject eventObject = entry.getValue();
            final String subtitleKey = str(eventObject.get("subtitle"));
            final String subtitle = !subtitleKey.isEmpty() && translations != null
                ? translations.getOrDefault(subtitleKey, "")
                : "";

            final List<SoundClip> clips = new ArrayList<>();
            resolveEventClips(eventId, normalizedEvents, soundPathToHash, new HashSet<>(), 0, 1.0, 1.0, clips);
            parsed.put(eventId, new SoundEventData(subtitleKey, subtitle, List.copyOf(clips)));
        }
        return parsed;
    }

    private LoadedVersion loadVersion(final String versionId) throws IOException {
        if (versionId == null || versionId.isBlank()) {
            return LoadedVersion.missing("", "No version specified");
        }
        final LoadedVersion cached = versionCache.get(versionId);
        if (cached != null) {
            return cached;
        }

        final LoadedVersion loaded = loadVersionUncached(versionId);
        if (loaded.warning() == null) {
            versionCache.put(versionId, loaded);
        }
        return loaded;
    }

    private LoadedVersion loadVersionUncached(final String versionId) throws IOException {
        final JsonObject versionJson = loadVersionMetadata(versionId);
        if (versionJson == null) {
            return LoadedVersion.missing(versionId, "Version metadata not found for " + versionId);
        }

        final JsonObject assetIndexRef = versionJson.getAsJsonObject("assetIndex");
        if (assetIndexRef == null || !assetIndexRef.has("id")) {
            return LoadedVersion.missing(versionId, "Version metadata missing assetIndex for " + versionId);
        }

        final JsonObject assetIndex = loadAssetIndex(
            assetIndexRef.get("id").getAsString(),
            str(assetIndexRef.get("url"))
        );
        if (assetIndex == null || !assetIndex.has("objects")) {
            return LoadedVersion.missing(versionId, "Asset index not found for " + versionId);
        }

        final JsonObject objects = assetIndex.getAsJsonObject("objects");
        final String soundsHash = objectHash(objects, "minecraft/sounds.json");
        if (soundsHash == null) {
            return LoadedVersion.missing(versionId, "Asset index missing minecraft/sounds.json for " + versionId);
        }

        final byte[] soundsBytes = loadObjectBytes(soundsHash);
        if (soundsBytes == null) {
            return LoadedVersion.missing(versionId, "Could not load sounds.json for " + versionId);
        }

        final JsonObject soundsJson = GsonUtil.GSON.fromJson(new String(soundsBytes, StandardCharsets.UTF_8), JsonObject.class);
        if (soundsJson == null) {
            return LoadedVersion.missing(versionId, "Empty sounds.json for " + versionId);
        }

        final Map<String, String> soundPathToHash = new HashMap<>();
        for (final Map.Entry<String, JsonElement> entry : objects.entrySet()) {
            final String key = entry.getKey();
            if (!key.startsWith(SOUND_PREFIX) || !key.endsWith(SOUND_SUFFIX) || !entry.getValue().isJsonObject()) {
                continue;
            }
            final String hash = str(entry.getValue().getAsJsonObject().get("hash"));
            if (!hash.isEmpty()) {
                final String path = key.substring(SOUND_PREFIX.length(), key.length() - SOUND_SUFFIX.length());
                soundPathToHash.put(path, hash);
            }
        }

        final Map<String, String> subtitles = readCachedOrLocalSubtitles(versionId);
        if (subtitles != null) {
            subtitleCache.put(versionId, subtitles);
        }
        final Map<String, SoundEventData> events = parseSoundsJson(soundsJson, soundPathToHash, subtitles);
        return new LoadedVersion(versionId, null, events, subtitles != null);
    }

    private Map<String, String> readCachedOrLocalSubtitles(final String versionId) throws IOException {
        final Path localJar = minecraftDir.resolve("versions").resolve(versionId).resolve(versionId + ".jar");
        if (Files.isRegularFile(localJar)) {
            final Map<String, String> extracted = extractSubtitlesFromJar(localJar);
            if (!extracted.isEmpty()) {
                return extracted;
            }
        }

        final Path cachedSubtitles = cacheDir.resolve("lang").resolve(versionId + "-subtitles.json");
        final JsonObject cachedObject = readJson(cachedSubtitles);
        if (cachedObject != null) {
            final Map<String, String> translations = new LinkedHashMap<>();
            for (final Map.Entry<String, JsonElement> entry : cachedObject.entrySet()) {
                translations.put(entry.getKey(), entry.getValue().getAsString());
            }
            if (!translations.isEmpty()) {
                return Map.copyOf(translations);
            }
        }
        return null;
    }

    private Map<String, String> extractRemoteSubtitles(final String versionId, final byte[] jarBytes) throws IOException {
        Files.createDirectories(cacheDir.resolve("lang"));
        final Path tempJar = Files.createTempFile(cacheDir, "client-", ".jar");
        try {
            Files.write(tempJar, jarBytes);
            final Map<String, String> translations = extractSubtitlesFromJar(tempJar);
            if (!translations.isEmpty()) {
                final JsonObject json = new JsonObject();
                translations.forEach(json::addProperty);
                Files.writeString(cacheDir.resolve("lang").resolve(versionId + "-subtitles.json"), GsonUtil.GSON.toJson(json));
            }
            return translations;
        } finally {
            Files.deleteIfExists(tempJar);
        }
    }

    // TODO: For unobfuscated 26.1+ client jars, also extract target block -> BlockSoundSet (26.4+ data/minecraft/block_sound_set/*.json + Blocks.<clinit>)
    // or SoundType (26.1-26.3) using java.lang.classfile once on Java 25, so blocks sharing a sound group (e.g. ice -> glass) rank automatically.
    private static Map<String, String> extractSubtitlesFromJar(final Path jarPath) throws IOException {
        try (final ZipFile zipFile = new ZipFile(jarPath.toFile())) {
            final ZipEntry jsonEntry = zipFile.getEntry("assets/minecraft/lang/en_us.json");
            if (jsonEntry == null) {
                return Map.of();
            }
            try (final Reader reader = new InputStreamReader(zipFile.getInputStream(jsonEntry), StandardCharsets.UTF_8)) {
                final JsonObject lang = GsonUtil.GSON.fromJson(reader, JsonObject.class);
                final Map<String, String> subtitles = new LinkedHashMap<>();
                for (final Map.Entry<String, JsonElement> entry : lang.entrySet()) {
                    if (entry.getKey().startsWith("subtitles.") && entry.getValue().isJsonPrimitive()) {
                        subtitles.put(entry.getKey(), entry.getValue().getAsString());
                    }
                }
                return Map.copyOf(subtitles);
            }
        }
    }

    private JsonObject loadVersionMetadata(final String versionId) throws IOException {
        final Path localPath = minecraftDir.resolve("versions").resolve(versionId).resolve(versionId + ".json");
        final JsonObject local = readJson(localPath);
        if (local != null) {
            return local;
        }

        final Path cachedPath = cacheDir.resolve("versions").resolve(versionId + ".json");
        final JsonObject cached = readJson(cachedPath);
        if (cached != null) {
            return cached;
        }
        if (!allowRemoteFetch) {
            return null;
        }

        String url = manifestEntryUrl(manifest(), versionId);
        if (url == null) {
            manifestCache = fetchJson(VERSION_MANIFEST_URL);
            url = manifestEntryUrl(manifestCache, versionId);
        }
        return url != null ? fetchAndCacheJson(url, cachedPath) : null;
    }

    private JsonObject manifest() {
        JsonObject manifest = manifestCache;
        if (manifest == null && allowRemoteFetch) {
            manifest = fetchJson(VERSION_MANIFEST_URL);
            manifestCache = manifest;
        }
        return manifest;
    }

    private static String manifestEntryUrl(final JsonObject manifest, final String versionId) {
        if (manifest == null || !manifest.has("versions")) {
            return null;
        }
        for (final JsonElement element : manifest.getAsJsonArray("versions")) {
            final JsonObject entry = element.getAsJsonObject();
            if (versionId.equals(str(entry.get("id")))) {
                return str(entry.get("url"));
            }
        }
        return null;
    }

    private JsonObject loadAssetIndex(final String assetIndexId, final String assetIndexUrl) throws IOException {
        final Path localPath = minecraftDir.resolve("assets").resolve("indexes").resolve(assetIndexId + ".json");
        final JsonObject local = readJson(localPath);
        if (local != null) {
            return local;
        }

        final Path cachedPath = cacheDir.resolve("indexes").resolve(assetIndexId + ".json");
        final JsonObject cached = readJson(cachedPath);
        if (cached != null || !allowRemoteFetch || assetIndexUrl.isEmpty()) {
            return cached;
        }
        return fetchAndCacheJson(assetIndexUrl, cachedPath);
    }

    private byte[] loadObjectBytes(final String hash) throws IOException {
        final String prefix = hash.substring(0, 2);
        final Path localPath = minecraftDir.resolve("assets").resolve("objects").resolve(prefix).resolve(hash);
        if (Files.isRegularFile(localPath)) {
            return Files.readAllBytes(localPath);
        }

        final Path cachedPath = cacheDir.resolve("objects").resolve(prefix).resolve(hash);
        if (Files.isRegularFile(cachedPath)) {
            return Files.readAllBytes(cachedPath);
        }
        if (!allowRemoteFetch) {
            return null;
        }

        final byte[] remoteBytes = downloadBytes(RESOURCES_BASE_URL + prefix + "/" + hash);
        if (remoteBytes != null) {
            Files.createDirectories(cachedPath.getParent());
            Files.write(cachedPath, remoteBytes);
        }
        return remoteBytes;
    }

    private JsonObject fetchAndCacheJson(final String url, final Path targetPath) throws IOException {
        final byte[] bytes = downloadBytes(url);
        if (bytes == null) {
            return null;
        }
        final JsonObject parsed = GsonUtil.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
        if (parsed != null) {
            Files.createDirectories(targetPath.getParent());
            Files.write(targetPath, bytes);
        }
        return parsed;
    }

    private JsonObject fetchJson(final String url) {
        final byte[] bytes = downloadBytes(url);
        return bytes != null
            ? GsonUtil.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class)
            : null;
    }

    private byte[] downloadBytes(final String url) {
        try {
            final HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build();
            final HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return response.statusCode() >= 200 && response.statusCode() < 300 ? response.body() : null;
        } catch (final IOException e) {
            return null;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static void resolveEventClips(
        final String eventId,
        final Map<String, JsonObject> events,
        final Map<String, String> soundPathToHash,
        final Set<String> visiting,
        final int depth,
        final double parentPitch,
        final double parentVolume,
        final List<SoundClip> output
    ) {
        if (depth >= MAX_EVENT_DEPTH || !visiting.add(eventId)) {
            return;
        }

        try {
            final JsonObject eventObject = events.get(eventId);
            if (eventObject == null || !eventObject.has("sounds")) {
                return;
            }
            for (final JsonElement element : eventObject.getAsJsonArray("sounds")) {
                if (element.isJsonPrimitive()) {
                    final String name = stripNamespace(element.getAsString());
                    output.add(new SoundClip(name, soundPathToHash.getOrDefault(name, ""), parentPitch, parentVolume, 1));
                } else if (element.isJsonObject()) {
                    final JsonObject sound = element.getAsJsonObject();
                    final String rawName = str(sound.get("name"));
                    if (rawName.isEmpty()) {
                        continue;
                    }
                    final String name = stripNamespace(rawName);
                    final double pitch = parentPitch * (sound.has("pitch") ? sound.get("pitch").getAsDouble() : 1.0);
                    final double volume = parentVolume * (sound.has("volume") ? sound.get("volume").getAsDouble() : 1.0);
                    if ("event".equals(str(sound.get("type")))) {
                        resolveEventClips(name, events, soundPathToHash, visiting, depth + 1, pitch, volume, output);
                    } else {
                        final int weight = sound.has("weight") ? sound.get("weight").getAsInt() : 1;
                        output.add(new SoundClip(name, soundPathToHash.getOrDefault(name, ""), pitch, volume, weight));
                    }
                }
            }
        } finally {
            visiting.remove(eventId);
        }
    }

    private static JsonObject serializeEvents(final Map<String, SoundEventData> events) {
        final JsonObject result = new JsonObject();
        for (final Map.Entry<String, SoundEventData> entry : events.entrySet()) {
            final SoundEventData event = entry.getValue();
            final JsonObject object = new JsonObject();
            if (!event.subtitleKey().isEmpty()) {
                object.addProperty("subtitleKey", event.subtitleKey());
            }
            if (!event.subtitle().isEmpty()) {
                object.addProperty("subtitle", event.subtitle());
            }

            final JsonArray clipsArray = new JsonArray();
            for (final SoundClip clip : event.clips()) {
                final JsonObject clipObject = new JsonObject();
                clipObject.addProperty("name", clip.name());
                if (!clip.hash().isEmpty()) {
                    clipObject.addProperty("hash", clip.hash());
                }
                if (clip.pitch() != 1.0) {
                    clipObject.addProperty("pitch", clip.pitch());
                }
                if (clip.volume() != 1.0) {
                    clipObject.addProperty("volume", clip.volume());
                }
                if (clip.weight() != 1) {
                    clipObject.addProperty("weight", clip.weight());
                }
                clipsArray.add(clipObject);
            }
            object.add("clips", clipsArray);
            result.add(entry.getKey(), object);
        }
        return result;
    }

    private String findLocalSnapshot(final String versionPrefix) {
        final String prefix = versionPrefix + "-";
        for (final String candidate : listAvailableVersions()) {
            if (candidate.startsWith(prefix)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean hasVersionMetadata(final String versionId) {
        return Files.isRegularFile(minecraftDir.resolve("versions").resolve(versionId).resolve(versionId + ".json"))
            || Files.isRegularFile(cacheDir.resolve("versions").resolve(versionId + ".json"));
    }

    private static void collectDirectoryVersions(final Path versionsDir, final Set<String> out) {
        if (!Files.isDirectory(versionsDir)) {
            return;
        }
        try (final Stream<Path> stream = Files.list(versionsDir)) {
            stream.filter(Files::isDirectory).forEach((final Path dir) -> {
                final String name = dir.getFileName().toString();
                if (Files.isRegularFile(dir.resolve(name + ".json"))) {
                    out.add(name);
                }
            });
        } catch (final IOException ignored) {
            // Unreadable local directory is optional
        }
    }

    private static void collectCachedVersions(final Path versionsDir, final Set<String> out) {
        if (!Files.isDirectory(versionsDir)) {
            return;
        }
        try (final Stream<Path> stream = Files.list(versionsDir)) {
            stream.filter(Files::isRegularFile).forEach((final Path file) -> {
                final String name = file.getFileName().toString();
                if (name.endsWith(".json")) {
                    out.add(name.substring(0, name.length() - ".json".length()));
                }
            });
        } catch (final IOException ignored) {
            // Unreadable cache directory is optional
        }
    }

    private static String stripNamespace(final String id) {
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    private static String clientDownloadUrl(final JsonObject versionJson) {
        final JsonObject downloads = versionJson.getAsJsonObject("downloads");
        final JsonObject client = downloads != null ? downloads.getAsJsonObject("client") : null;
        return client != null ? str(client.get("url")) : "";
    }

    private static String objectHash(final JsonObject objects, final String key) {
        final JsonObject entry = objects.getAsJsonObject(key);
        final String hash = entry != null ? str(entry.get("hash")) : "";
        return HASH_PATTERN.matcher(hash).matches() ? hash : null;
    }

    private static String readTrimmed(final Path path) {
        if (!Files.isRegularFile(path)) {
            return "";
        }
        try {
            return Files.readString(path).trim();
        } catch (final IOException ignored) {
            return "";
        }
    }

    private static JsonObject readJson(final Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try (final Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return GsonUtil.GSON.fromJson(reader, JsonObject.class);
        }
    }

    private static String str(final JsonElement element) {
        return element != null && element.isJsonPrimitive() ? element.getAsString() : "";
    }

    record SoundClip(String name, String hash, double pitch, double volume, int weight) {
    }

    record SoundEventData(String subtitleKey, String subtitle, List<SoundClip> clips) {
    }

    private record LoadedVersion(String versionId, String warning, Map<String, SoundEventData> events, boolean subtitlesLoaded) {
        private static LoadedVersion missing(final String versionId, final String warning) {
            return new LoadedVersion(versionId, warning, Map.of(), false);
        }

        private LoadedVersion withSubtitles(final Map<String, String> subtitles) {
            final Map<String, SoundEventData> updated = new LinkedHashMap<>(events.size());
            for (final Map.Entry<String, SoundEventData> entry : events.entrySet()) {
                final SoundEventData event = entry.getValue();
                final String subtitle = !event.subtitleKey().isEmpty()
                    ? subtitles.getOrDefault(event.subtitleKey(), event.subtitle())
                    : event.subtitle();
                updated.put(entry.getKey(), new SoundEventData(event.subtitleKey(), subtitle, event.clips()));
            }
            return new LoadedVersion(versionId, warning, updated, true);
        }
    }
}
