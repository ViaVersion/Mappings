package com.viaversion.mappingsgenerator.helper;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SoundAssetLoaderTest {

    @Test
    void testParseSoundsJsonResolvesEventsAndCycles() {
        final JsonObject soundsJson = JsonParser.parseString("""
            {
              "minecraft:block.stone.break": {
                "subtitle": "subtitles.block.generic.break",
                "sounds": [
                  "dig/stone1",
                  { "name": "minecraft:dig/stone2", "pitch": 0.8, "volume": 0.9, "weight": 2 }
                ]
              },
              "block.alias.break": {
                "sounds": [
                  { "name": "block.stone.break", "type": "event", "pitch": 1.25, "volume": 0.5 }
                ]
              },
              "cycle.a": {
                "sounds": [
                  { "name": "cycle.b", "type": "event" }
                ]
              },
              "cycle.b": {
                "sounds": [
                  { "name": "cycle.a", "type": "event" },
                  "ambient/cave"
                ]
              }
            }""").getAsJsonObject();

        final String stone1Hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        final String stone2Hash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        final Map<String, String> hashes = Map.of("dig/stone1", stone1Hash, "dig/stone2", stone2Hash);
        final Map<String, String> translations = Map.of("subtitles.block.generic.break", "Block broken");

        final Map<String, SoundAssetLoader.SoundEventData> parsed = SoundAssetLoader.parseSoundsJson(soundsJson, hashes, translations);
        final SoundAssetLoader.SoundEventData stoneBreak = parsed.get("block.stone.break");
        Assertions.assertNotNull(stoneBreak);
        Assertions.assertEquals("Block broken", stoneBreak.subtitle());
        Assertions.assertEquals(2, stoneBreak.clips().size());
        Assertions.assertEquals(stone2Hash, stoneBreak.clips().get(1).hash());
        Assertions.assertEquals(0.8, stoneBreak.clips().get(1).pitch(), 1e-6);

        final SoundAssetLoader.SoundEventData aliasBreak = parsed.get("block.alias.break");
        Assertions.assertNotNull(aliasBreak);
        Assertions.assertEquals(2, aliasBreak.clips().size());
        Assertions.assertEquals(0.45, aliasBreak.clips().get(1).volume(), 1e-6);

        final SoundAssetLoader.SoundEventData cycleA = parsed.get("cycle.a");
        Assertions.assertNotNull(cycleA);
        Assertions.assertEquals(1, cycleA.clips().size());
        Assertions.assertEquals("ambient/cave", cycleA.clips().get(0).name());
    }

    @Test
    void testLoadPairSubtitlesAndAudio(@TempDir final Path tempDir) throws IOException {
        final Path mcDir = tempDir.resolve(".minecraft");
        final Path cacheDir = tempDir.resolve("cache");
        final Path nextRelease = tempDir.resolve("next_release.txt");
        final Path lastSnapshot = tempDir.resolve("last_snapshot.txt");
        Files.writeString(nextRelease, "26.4", StandardCharsets.UTF_8);
        Files.writeString(lastSnapshot, "26.4-pre-2", StandardCharsets.UTF_8);

        final String srcSoundsHash = "1111111111111111111111111111111111111111";
        final String tgtSoundsHash = "2222222222222222222222222222222222222222";
        final String sharedOggHash = "3333333333333333333333333333333333333333";

        writeVersion(mcDir, "26.4-pre-2", "idx-264", Map.of(
            "minecraft/sounds.json", srcSoundsHash,
            "minecraft/sounds/mob/chicken/step1.ogg", sharedOggHash
        ), """
            {
              "entity.chicken_picky.step": {
                "subtitle": "subtitles.entity.chicken.step",
                "sounds": ["mob/chicken/step1"]
              }
            }""", """
            {
              "subtitles.entity.chicken.step": "Chicken steps",
              "item.minecraft.stone": "Stone"
            }""");

        writeVersion(mcDir, "26.3", "idx-263", Map.of(
            "minecraft/sounds.json", tgtSoundsHash,
            "minecraft/sounds/mob/chicken/step1.ogg", sharedOggHash
        ), """
            {
              "entity.chicken.step": {
                "subtitle": "subtitles.entity.chicken.step",
                "sounds": ["mob/chicken/step1"]
              }
            }""", """
            {
              "subtitles.entity.chicken.step": "Chicken steps"
            }""");

        final byte[] oggBytes = "OggS-fake-audio".getBytes(StandardCharsets.UTF_8);
        writeObject(mcDir, sharedOggHash, oggBytes);

        final SoundAssetLoader loader = new SoundAssetLoader(mcDir, cacheDir, nextRelease, lastSnapshot, false);
        final JsonObject metadata = loader.loadPair("26.4", "26.3", null, null);
        Assertions.assertEquals("26.4-pre-2", metadata.get("fromAssetVersion").getAsString());
        Assertions.assertEquals("26.3", metadata.get("toAssetVersion").getAsString());
        Assertions.assertTrue(metadata.get("fromSubtitlesCached").getAsBoolean());
        Assertions.assertTrue(metadata.get("toSubtitlesCached").getAsBoolean());

        final JsonObject chickenEvent = metadata.getAsJsonObject("sourceEvents").getAsJsonObject("entity.chicken_picky.step");
        Assertions.assertEquals("Chicken steps", chickenEvent.get("subtitle").getAsString());
        Assertions.assertEquals(Map.of("subtitles.entity.chicken.step", "Chicken steps"), loader.loadSubtitles("26.4-pre-2"));
        Assertions.assertArrayEquals(oggBytes, loader.loadAudioBytes(sharedOggHash));
        Assertions.assertThrows(IllegalArgumentException.class, () -> loader.loadAudioBytes("../bad"));
    }

    @Test
    void testResolveVersionAndManifestListing(@TempDir final Path tempDir) throws IOException {
        final Path mcDir = tempDir.resolve(".minecraft");
        final Path cacheDir = tempDir.resolve("cache");
        final Path nextRelease = tempDir.resolve("next_release.txt");
        final Path lastSnapshot = tempDir.resolve("last_snapshot.txt");
        Files.writeString(nextRelease, "26.4", StandardCharsets.UTF_8);
        Files.writeString(lastSnapshot, "26.4-pre-2", StandardCharsets.UTF_8);

        final Path preDir = mcDir.resolve("versions").resolve("26.3-pre-2");
        Files.createDirectories(preDir);
        Files.writeString(preDir.resolve("26.3-pre-2.json"), "{\"id\":\"26.3-pre-2\"}", StandardCharsets.UTF_8);

        final SoundAssetLoader loader = new SoundAssetLoader(mcDir, cacheDir, nextRelease, lastSnapshot, false);
        Assertions.assertEquals("26.3-pre-2", loader.resolveAssetVersion("26.3", null));

        loader.setManifestForTest(JsonParser.parseString("""
            {
              "versions": [
                { "id": "26.4-pre-2" },
                { "id": "26.4-pre-1" },
                { "id": "26.3-pre-2" }
              ]
            }""").getAsJsonObject());
        Assertions.assertEquals(List.of("26.4-pre-2", "26.4-pre-1", "26.3-pre-2"), loader.listAvailableVersions());
    }

    private static void writeVersion(
        final Path mcDir,
        final String version,
        final String indexId,
        final Map<String, String> objectHashes,
        final String soundsJson,
        final String langJson
    ) throws IOException {
        final Path versionDir = mcDir.resolve("versions").resolve(version);
        Files.createDirectories(versionDir);
        Files.writeString(versionDir.resolve(version + ".json"), """
            {
              "id": "%s",
              "assetIndex": { "id": "%s" }
            }""".formatted(version, indexId), StandardCharsets.UTF_8);

        try (final ZipOutputStream zipOut = new ZipOutputStream(Files.newOutputStream(versionDir.resolve(version + ".jar")))) {
            zipOut.putNextEntry(new ZipEntry("assets/minecraft/lang/en_us.json"));
            zipOut.write(langJson.getBytes(StandardCharsets.UTF_8));
            zipOut.closeEntry();
        }

        final JsonObject objects = new JsonObject();
        for (final Map.Entry<String, String> entry : objectHashes.entrySet()) {
            final JsonObject ref = new JsonObject();
            ref.addProperty("hash", entry.getValue());
            objects.add(entry.getKey(), ref);
        }
        final JsonObject indexRoot = new JsonObject();
        indexRoot.add("objects", objects);

        final Path indexPath = mcDir.resolve("assets").resolve("indexes").resolve(indexId + ".json");
        Files.createDirectories(indexPath.getParent());
        Files.writeString(indexPath, indexRoot.toString(), StandardCharsets.UTF_8);

        writeObject(mcDir, objects.getAsJsonObject("minecraft/sounds.json").get("hash").getAsString(), soundsJson.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeObject(final Path mcDir, final String hash, final byte[] bytes) throws IOException {
        final Path path = mcDir.resolve("assets").resolve("objects").resolve(hash.substring(0, 2)).resolve(hash);
        Files.createDirectories(path.getParent());
        Files.write(path, bytes);
    }
}
