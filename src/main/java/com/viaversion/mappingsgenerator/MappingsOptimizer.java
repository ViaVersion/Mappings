/*
 * This file is part of ViaVersion Mappings - https://github.com/ViaVersion/Mappings
 * Copyright (C) 2023 Nassim Jahnke
 * Copyright (C) 2023-2025 ViaVersion and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.viaversion.mappingsgenerator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.viaversion.mappingsgenerator.MappingsLoader.MappingsResult;
import com.viaversion.mappingsgenerator.util.IdRanges;
import com.viaversion.mappingsgenerator.util.JsonConverter;
import com.viaversion.mappingsgenerator.util.VarInts;
import com.viaversion.mappingsgenerator.util.Version;
import com.viaversion.nbt.io.NBTIO;
import com.viaversion.nbt.io.TagWriter;
import com.viaversion.nbt.tag.ByteArrayTag;
import com.viaversion.nbt.tag.CompoundTag;
import com.viaversion.nbt.tag.IntArrayTag;
import com.viaversion.nbt.tag.IntTag;
import com.viaversion.nbt.tag.ListTag;
import com.viaversion.nbt.tag.StringTag;
import com.viaversion.nbt.tag.Tag;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optimizes mapping files as nbt files with only the necessary data (mostly int to int mappings in form of int arrays).
 */
public final class MappingsOptimizer {

    public static final int VERSION = 2;
    public static final byte DIRECT_ID = 0;
    public static final byte SHIFTS_ID = 1;
    public static final byte CHANGES_ID = 2;
    public static final byte IDENTITY_ID = 3;
    public static final Path MAPPINGS_DIR = Path.of("mappings");
    public static final Path OUTPUT_DIR = Path.of("output");
    public static final Path OUTPUT_BACKWARDS_DIR = OUTPUT_DIR.resolve("backwards");
    public static final Path LAST_CUSTOM_MODEL_DATA_PATH = Path.of("last_custom_model_data.txt");
    public static final String DIFF_FILE_FORMAT = "mapping-%sto%s.json";
    public static final String MAPPING_FILE_FORMAT = "mapping-%s.json";
    public static final String OUTPUT_FILE_FORMAT = "mappings-%sto%s.nbt";
    public static final String OUTPUT_IDENTIFIERS_FILE_FORMAT = "identifiers-%s.nbt";
    public static final String OUTPUT_GLOBAL_IDENTIFIERS_FILE = "identifier-table.nbt";

    private static final Logger LOGGER = LoggerFactory.getLogger(MappingsOptimizer.class.getSimpleName());
    private static final TagWriter TAG_WRITER = NBTIO.writer().named();
    private static final Set<String> STANDARD_FIELDS = Set.of(
        "blockstates",
        "blocks",
        "items",
        "menus",
        "sounds",
        "blockentities",
        "enchantments",
        "paintings",
        "entities",
        "particles",
        "argumenttypes",
        "statistics",
        "tags",
        "attributes"
    );
    private static final Set<String> WRITE_ADDED_ENTRIES = Set.of("mob_effects", "potions");
    private final Set<String> ignoreMissing = new HashSet<>(Arrays.asList("blocks", "statistics"));
    private final CompoundTag output = new CompoundTag();
    private final RunContext runContext;
    private final String fromVersion;
    private final String toVersion;
    private final JsonObject unmappedObject;
    private final JsonObject mappedObject;
    private final boolean specialFrom;
    private final boolean specialTo;
    private final boolean backwards;
    private ErrorStrategy errorStrategy = ErrorStrategy.WARN;
    private JsonObject diffObject;
    private MaterialSwaps materialSwaps;
    private final Set<String> swappedBlocks = new HashSet<>();
    private boolean keepUnknownFields;

    public static void main(final String[] args) throws IOException {
        if (args.length < 2) {
            LOGGER.error("Required args: from version, to version");
            System.exit(1);
        }

        Files.createDirectories(MAPPINGS_DIR);
        Files.createDirectories(OUTPUT_DIR);

        final Set<String> argsSet = new HashSet<>(Arrays.asList(Arrays.copyOfRange(args, 2, args.length)));
        final String from = args[0];
        final String to = args[1];

        final RunContext runContext = RunContext.load();
        final MappingsOptimizer optimizer = new MappingsOptimizer(from, to, runContext);
        if (argsSet.contains("--generateDiffStubs")) {
            optimizer.writeDiffStubs();
        }
        if (argsSet.contains("--keepUnknownFields")) {
            optimizer.keepUnknownFields();
        }
        optimizer.optimizeAndWrite();
        runContext.finish();
    }

    public MappingsOptimizer(final String from, final String to, final RunContext runContext) throws IOException {
        this(from, to, false, false, runContext);
    }

    private Path getMappingsDir(final boolean special) {
        return special ? MAPPINGS_DIR.resolve("special") : MAPPINGS_DIR;
    }

    private Path getDiffDir(final boolean special) {
        final Path diffDir = MAPPINGS_DIR.resolve("diff");
        return special ? diffDir.resolve("special") : diffDir;
    }

    /**
     * Creates a new MappingsOptimizer instance.
     *
     * @param from        version to map from
     * @param to          version to map to
     * @param specialFrom If true, the special folders will be used for input
     * @param specialTo   If true, the special folders will be used for output
     * @param runContext  state shared across the optimizer runs, to be finished after the last run
     * @see #optimizeAndWrite()
     */
    public MappingsOptimizer(final String from, final String to, final boolean specialFrom, final boolean specialTo, final RunContext runContext) throws IOException {
        this.runContext = runContext;
        this.fromVersion = from;
        this.toVersion = to;
        this.specialFrom = specialFrom;
        this.specialTo = specialTo;
        this.backwards = specialFrom || Version.isBackwards(from, to);
        output.putInt("version", VERSION);

        unmappedObject = MappingsLoader.load(getMappingsDir(specialFrom), MAPPING_FILE_FORMAT.formatted(from));
        if (unmappedObject == null) {
            throw new IllegalArgumentException("Mapping file for version " + from + " does not exist");
        }

        mappedObject = MappingsLoader.load(getMappingsDir(specialTo), MAPPING_FILE_FORMAT.formatted(to));
        if (mappedObject == null) {
            throw new IllegalArgumentException("Mapping file for version " + to + " does not exist");
        }

        diffObject = MappingsLoader.load(getDiffDir(specialFrom || specialTo), DIFF_FILE_FORMAT.formatted(from, to));
    }

    /**
     * Optimizes mapping files as nbt files with only the necessary data (int to int mappings in form of int arrays).
     */
    public void optimizeAndWrite() throws IOException {
        LOGGER.info("=== Compacting json mapping files for versions {} → {}...", fromVersion, toVersion);
        materialSwaps = MaterialSwaps.of(diffObject);

        if (keepUnknownFields) {
            handleUnknownFields();
        }

        mappings(true, "blockstates");
        mappings(false, "blocks");
        mappings(false, "items");
        mappings(false, "sounds");
        mappings(false, "blockentities");
        mappings(false, "enchantments");
        mappings(false, "paintings");
        mappings(false, "entities");
        mappings(false, "particles");
        mappings(false, "argumenttypes");
        mappings(false, "statistics");
        mappings(false, "menus");
        mappings(false, "attributes");
        mappings(false, "recipe_serializers");
        mappings(false, "slot_displays");
        mappings(false, "data_component_type");
        mappings(false, "fluids");
        mappings(false, "mob_effects");
        mappings(false, "potions");

        if (diffObject != null) {
            customModelData();
            names("enchantments", "enchantmentnames");

            if (diffObject.has("tags")) {
                tags();
            }
            if (diffObject.has("blockstates") || !swappedBlocks.isEmpty()) {
                changedBlockStateProperties();
            }
            if (diffObject.has("environment_attribute")) {
                changedEnvironmentAttributes();
            }
        }

        if (materialSwaps != null) {
            for (final String material : materialSwaps.unusedMaterials()) {
                LOGGER.warn("Unused material swap: {}", material);
            }
        }

        Path outputDir = backwards ? OUTPUT_BACKWARDS_DIR : OUTPUT_DIR;
        if (specialFrom || specialTo) {
            outputDir = outputDir.resolve("special");
        }

        final Path outputPath = outputDir.resolve(OUTPUT_FILE_FORMAT.formatted(fromVersion, toVersion));
        write(output, outputPath);

        // Save full identifiers to a separate file per version
        saveIdentifierFiles(fromVersion, unmappedObject);
        saveIdentifierFiles(toVersion, mappedObject);

        // Store object/file data to keep track of changes
        runContext.addFileData(fromVersion + ":" + toVersion, outputPath);
    }

    /**
     * Writes a diff file with empty mappings for all fields that require manual mapping.
     * The generated diff object will be used for further mappings generation on this instance.
     *
     * @return true if the diff stubs were written, false if they were not written because there were no changes
     */
    public boolean writeDiffStubs() throws IOException {
        JsonObject diffObject = MappingsLoader.getDiffObjectStub(unmappedObject, mappedObject, this.diffObject, ignoreMissing);
        final boolean hasStubChanges = diffObject != null;
        boolean hasExtraChanges = false;
        if (backwards) {
            if (diffObject == null) {
                diffObject = this.diffObject != null ? this.diffObject : new JsonObject();
            }

            final AtomicInteger customModelData = new AtomicInteger(Integer.parseInt(Files.readString(LAST_CUSTOM_MODEL_DATA_PATH)));
            // Count up from the last known custom model data number
            if (addBackwardsData(diffObject, "items", "custom_model_data", name -> new JsonPrimitive(customModelData.incrementAndGet()))) {
                Files.writeString(LAST_CUSTOM_MODEL_DATA_PATH, Integer.toString(customModelData.get()));
                hasExtraChanges = true;
            }
        }

        if (hasStubChanges || hasExtraChanges) {
            LOGGER.info("Writing diff stubs for versions {} → {}", fromVersion, toVersion);
            Files.writeString(getDiffDir(specialFrom || specialTo).resolve(DIFF_FILE_FORMAT.formatted(fromVersion, toVersion)), MappingsGenerator.GSON.toJson(diffObject));
            this.diffObject = diffObject;
            return true;
        }
        return false;
    }

    private boolean addBackwardsData(final JsonObject diffObject, final String key, final String dataKey, final Function<String, JsonElement> outputMapper) {
        if (!unmappedObject.has(key) || !mappedObject.has(key)) {
            return false;
        }

        JsonObject nameMappings = diffObject.getAsJsonObject(dataKey);

        boolean changed = false;
        final Set<String> mappedIdentifiers = new HashSet<>();
        for (final JsonElement element : mappedObject.getAsJsonArray(key)) {
            mappedIdentifiers.add(element.getAsString());
        }

        for (final JsonElement element : unmappedObject.getAsJsonArray(key)) {
            final String identifier = element.getAsString();
            if (mappedIdentifiers.contains(identifier) || nameMappings != null && nameMappings.has(identifier)) {
                continue;
            }

            if (nameMappings == null) {
                nameMappings = new JsonObject();
                diffObject.add(dataKey, nameMappings);
            }

            final String name = nameFromIdentifier(identifier);
            nameMappings.add(identifier, outputMapper.apply(name));
            changed = true;
        }
        return changed;
    }

    private static String nameFromIdentifier(final String identifier) {
        final StringBuilder result = new StringBuilder();
        for (final String split : identifier.replace("minecraft:", "").split("_")) {
            result.append(' ').append(Character.toUpperCase(split.charAt(0))).append(split.substring(1));
        }
        return result.substring(1);
    }

    /**
     * Prevents warnings for missing diff mappings for the given key from being printed and does not include stubs in {@link #writeDiffStubs()}.
     *
     * @param key key to ignore missing mappings for
     */
    public void ignoreMissingMappingsFor(final String key) {
        ignoreMissing.add(key);
    }

    /**
     * Writing mappings will keep non-standard fields unchanged into the output file.
     */
    public void keepUnknownFields() {
        this.keepUnknownFields = true;
    }

    /**
     * Writes the current mappings output as an NBT file into the given directory.
     *
     * @param directory directory to write the output file to
     */
    public void writeToDir(final Path directory) throws IOException {
        write(output, directory.resolve(OUTPUT_FILE_FORMAT.formatted(fromVersion, toVersion)));
    }

    public void saveIdentifierFiles(final String version, final JsonObject object) throws IOException {
        final CompoundTag identifiers = new CompoundTag();
        identifiers.putInt("version", VERSION);
        storeIdentifierIndexes(identifiers, object, "entities");
        storeIdentifierIndexes(identifiers, object, "items");
        storeIdentifierIndexes(identifiers, object, "sounds");
        storeIdentifierIndexes(identifiers, object, "blocks");
        storeIdentifierIndexes(identifiers, object, "particles");
        storeIdentifierIndexes(identifiers, object, "argumenttypes");
        storeIdentifierIndexes(identifiers, object, "attributes");
        storeIdentifierIndexes(identifiers, object, "recipe_serializers");
        storeIdentifierIndexes(identifiers, object, "slot_displays");
        storeIdentifierIndexes(identifiers, object, "data_component_type");
        storeIdentifierIndexes(identifiers, object, "blockentities");

        // No need to save the same identifiers multiple times if one version appears in multiple runs
        if (runContext.markIdentifierFileSaved(version) && identifiers.size() > 1) {
            final Path outputDir = (specialFrom || specialTo) ? OUTPUT_DIR.resolve("special") : OUTPUT_DIR;
            final Path outputPath = outputDir.resolve(OUTPUT_IDENTIFIERS_FILE_FORMAT.formatted(version));

            write(identifiers, outputPath);
            runContext.addFileData(version, outputPath);
        }
    }

    static void writeJson(final JsonObject object, final Path path) throws IOException {
        try (final BufferedWriter writer = Files.newBufferedWriter(path)) {
            MappingsGenerator.GSON.toJson(object, writer);
        }
    }

    /**
     * Checks for unknown fields in the unmapped object and writes them to the tag unchanged.
     */
    public void handleUnknownFields() {
        for (final String key : unmappedObject.keySet()) {
            if (STANDARD_FIELDS.contains(key)) {
                continue;
            }

            errorStrategy.apply("NON-STANDARD FIELD: " + key + " - writing it to the file without changes");

            final Tag asTag = JsonConverter.toTag(unmappedObject.get(key));
            output.put(key, asTag);
        }
    }

    /**
     * Reads mappings from the unmapped and mapped objects and writes them to the nbt tag.
     *
     * @param alwaysWriteIdentity whether to always write the identity mapping with size and mapped size, even if the two arrays are equal
     * @param key                 to read from and write to
     */
    public void mappings(final boolean alwaysWriteIdentity, final String key) {
        if (!unmappedObject.has(key) || !mappedObject.has(key)
            || !unmappedObject.get(key).isJsonArray() || !mappedObject.get(key).isJsonArray()) {
            return;
        }

        final JsonArray unmappedIdentifiers = unmappedObject.getAsJsonArray(key);
        final JsonArray mappedIdentifiers = mappedObject.getAsJsonArray(key);
        if (unmappedIdentifiers.equals(mappedIdentifiers) && !alwaysWriteIdentity) {
            LOGGER.debug("{}: Skipped", key);
            return;
        }

        LOGGER.debug("Mapping {}: {} → {}", key, unmappedIdentifiers.size(), mappedIdentifiers.size());
        final JsonObject diffIdentifiers = diffObject != null ? diffObject.getAsJsonObject(key) : null;
        // Registries allowed to have missing mappings stay unmapped
        final MaterialSwaps swaps = ignoreMissing.contains(key) ? null : materialSwaps;
        final DiffMapper mapper = new DiffMapper(MappingsLoader.arrayToMap(mappedIdentifiers), diffIdentifiers, swaps);
        final MappingsResult result = MappingsLoader.map(unmappedIdentifiers, mapper, shouldWarn(key));
        final boolean addedEntries = WRITE_ADDED_ENTRIES.contains(key) && unmappedIdentifiers.size() != mappedIdentifiers.size();
        serialize(result, output, key, alwaysWriteIdentity || addedEntries);
        logMaterialSwaps(key, mapper.swappedEntries());
        if (key.equals("blockstates")) {
            swappedBlocks.addAll(mapper.swappedEntries().keySet());
        }
    }

    private void logMaterialSwaps(final String key, final Map<String, MaterialSwaps.Swap> swappedEntries) {
        if (swappedEntries.isEmpty()) {
            return;
        }

        final Map<String, Integer> counts = new LinkedHashMap<>();
        for (final Map.Entry<String, MaterialSwaps.Swap> entry : swappedEntries.entrySet()) {
            counts.merge(entry.getValue().material(), 1, Integer::sum);
            LOGGER.debug("{}: {} → {}", key, entry.getKey(), entry.getValue().target());
        }
        LOGGER.info("{}: material swaps {}", key, counts);
    }

    private ErrorStrategy shouldWarn(final String key) {
        return ignoreMissing.contains(key) ? ErrorStrategy.IGNORE : errorStrategy;
    }

    public void cursedMappings(final String unmappedKey, final String mappedKey, final String outputKey) {
        final JsonElement element = unmappedObject.get(unmappedKey);
        cursedMappings(unmappedKey, mappedKey, outputKey, element.isJsonArray() ? element.getAsJsonArray().size() : element.getAsJsonObject().size());
    }

    public void cursedMappings(
        final String unmappedKey,
        final String mappedKey,
        final String outputKey,
        final int size
    ) {
        final JsonObject mappedIdentifiers = JsonConverter.toJsonObject(mappedObject.get(mappedKey));
        final Int2IntMap map = MappingsLoader.map(
            JsonConverter.toJsonObject(unmappedObject.get(unmappedKey)),
            mappedIdentifiers,
            diffObject != null ? diffObject.getAsJsonObject(unmappedKey) : null,
            errorStrategy
        );

        final CompoundTag changedTag = new CompoundTag();
        final int[] unmapped = map.keySet().toIntArray();
        Arrays.sort(unmapped);
        final int[] mapped = new int[unmapped.length];
        for (int i = 0; i < unmapped.length; i++) {
            mapped[i] = map.get(unmapped[i]);
        }

        changedTag.putByte("id", MappingsOptimizer.CHANGES_ID);
        changedTag.putByte("nofill", (byte) 1);
        changedTag.putInt("size", size);
        changedTag.putInt("mappedSize", mappedIdentifiers.size());
        changedTag.put("val", atValuePairs(unmapped, mapped));
        output.put(outputKey, changedTag);
    }

    public void customModelData() {
        addExtraDataPerKey("items", "custom_model_data", element -> new IntTag(element.getAsInt()));
    }

    /**
     * Writes int->string mappings to the given tag.
     *
     * @param key      key to read identifiers from
     * @param namesKey key to read names from and to write to
     */
    public void names(final String key, final String namesKey) {
        addExtraDataPerKey(key, namesKey, element -> new StringTag(element.getAsString()));
    }

    private void addExtraDataPerKey(final String key, final String extraDataKey, final Function<JsonElement, Tag> valueMapper) {
        if (!unmappedObject.has(key) || !diffObject.has(extraDataKey)) {
            return;
        }

        final Object2IntMap<String> identifierMap = MappingsLoader.arrayToMap(unmappedObject.getAsJsonArray(key));
        final JsonObject nameMappings = diffObject.getAsJsonObject(extraDataKey);
        final CompoundTag tag = new CompoundTag();
        output.put(extraDataKey, tag);

        for (final Map.Entry<String, JsonElement> entry : nameMappings.entrySet()) {
            final int id = identifierMap.getInt(entry.getKey());
            if (id == -1) {
                errorStrategy.apply("Unknown " + key + " identifier in " + extraDataKey + " mapping: " + entry.getKey());
                continue;
            }

            // Would be smaller as two arrays, but /shrug
            tag.put(Integer.toString(id), valueMapper.apply(entry.getValue()));
        }
    }

    /**
     * Writes string->string mappings to the given tag.
     *
     * @param key       key to read from
     * @param outputKey key to write to
     */
    public void fullNames(final String key, final String outputKey) {
        if (!diffObject.has(key)) {
            return;
        }

        final JsonObject nameMappings = diffObject.getAsJsonObject(key);
        final CompoundTag tag = new CompoundTag();
        output.put(outputKey, tag);

        for (final Map.Entry<String, JsonElement> entry : nameMappings.entrySet()) {
            tag.putString(entry.getKey(), entry.getValue().getAsString());
        }
    }

    /**
     * Collects changed block states, used for the debug stick.
     * This checks for any change whether it's the base type or a property, but does not list changed properties,
     * as that would increase file size by a lot for no real value.
     */
    private void changedBlockStateProperties() {
        if (fromVersion.equals("1.13.2") && toVersion.equals("1.13")
            || fromVersion.equals("1.13") && toVersion.equals("1.13.2")) {
            return;
        }

        final Object2IntMap<String> blockIds = MappingsLoader.arrayToMap(unmappedObject.getAsJsonArray("blocks"));
        final IntSet changedProperties = new IntOpenHashSet();
        final JsonObject blockstates = diffObject.has("blockstates") ? diffObject.getAsJsonObject("blockstates") : new JsonObject();
        for (final Map.Entry<String, JsonElement> entry : blockstates.entrySet()) {
            final String block = entry.getKey().split("\\[", 2)[0];
            final int id = blockIds.getInt(block);
            if (id == -1) {
                throw new IllegalArgumentException("Could not find id for blocks: " + block);
            }

            changedProperties.add(id);
        }
        for (final String block : swappedBlocks) {
            changedProperties.add(blockIds.getInt(block));
        }

        if (!changedProperties.isEmpty()) {
            // Sorted for output independent of the diff entry order
            final int[] changedBlocks = changedProperties.toIntArray();
            Arrays.sort(changedBlocks);
            output.put("changed_blocks", new IntArrayTag(changedBlocks));
        }
    }

    private void changedEnvironmentAttributes() {
        final ListTag<StringTag> changed = new ListTag<>(StringTag.class);
        for (final Map.Entry<String, JsonElement> entry : diffObject.getAsJsonObject("environment_attribute").entrySet()) {
            // Ids aren't stored, take any change as a need to remove it from registry data
            changed.add(new StringTag(entry.getKey()));
        }
        if (!changed.isEmpty()) {
            output.put("changed_environment_attributes", changed);
        }
    }

    /**
     * Writes mapped tag ids to the given tag.
     */
    private void tags() {
        final JsonObject tagsObject = diffObject.getAsJsonObject("tags");
        final CompoundTag tagsTag = new CompoundTag();
        for (final Map.Entry<String, JsonElement> entry : tagsObject.entrySet()) {
            final JsonObject object = entry.getValue().getAsJsonObject();
            final CompoundTag tag = new CompoundTag();
            final String type = entry.getKey();
            tagsTag.put(type, tag);

            // Resolved when a string element needs mapping
            Object2IntMap<String> typeMap = null;

            for (final Map.Entry<String, JsonElement> tagEntry : object.entrySet()) {
                // Either a plain array of elements or an object with "values" and an optional "ordered" boolean
                final JsonElement tagValue = tagEntry.getValue();
                final boolean ordered = tagValue.isJsonObject() && tagValue.getAsJsonObject().has("ordered")
                    && tagValue.getAsJsonObject().get("ordered").getAsBoolean();
                final JsonArray elements = tagValue.isJsonObject() ? tagValue.getAsJsonObject().getAsJsonArray("values") : tagValue.getAsJsonArray();
                final IntSet tagIds = new IntLinkedOpenHashSet(elements.size());
                final String tagName = tagEntry.getKey();
                for (int i = 0; i < elements.size(); i++) {
                    final JsonElement rawElement = elements.get(i);
                    if (rawElement.isJsonPrimitive() && rawElement.getAsJsonPrimitive().isNumber()) {
                        // Allow passing raw ids (for simple, hardcoded registries that don't need to be present in mapping data)
                        tagIds.add(rawElement.getAsInt());
                        continue;
                    }

                    if (typeMap == null) {
                        typeMap = resolveTypeMap(type);
                    }

                    final String element = rawElement.getAsString();
                    final int mappedId = typeMap.getInt(element.replace("minecraft:", ""));
                    if (mappedId == -1) {
                        LOGGER.error("Could not find id for {}", element);
                        continue;
                    }

                    tagIds.add(mappedId);
                }

                if (ordered) {
                    // Keep the given order
                    tag.put(tagName, new IntArrayTag(tagIds.toIntArray()));
                } else {
                    // Store as sorted ranges
                    tag.put(tagName, IdRanges.encode(new IntArrayList(tagIds)));
                }
            }
        }

        if (!tagsTag.isEmpty()) {
            output.put("tags", tagsTag);
        }
    }

    private Object2IntMap<String> resolveTypeMap(final String type) {
        final String typeKey = switch (type) {
            case "block" -> "blocks";
            case "item" -> "items";
            case "entity_type" -> "entities";
            case "enchantment" -> "enchantments";
            default -> throw new IllegalArgumentException("Registry type not supported: " + type);
        };
        if (!mappedObject.has(typeKey)) {
            throw new IllegalArgumentException("Could not find mapped object for " + typeKey);
        }

        final JsonArray typeElements = mappedObject.get(typeKey).getAsJsonArray();
        return MappingsLoader.arrayToMap(typeElements);
    }

    /**
     * Stores a list of global identifier indexes in the given tag.
     *
     * @param tag    tag to write to
     * @param object object to read identifiers from
     * @param key    to read from and write to
     */
    private void storeIdentifierIndexes(
        final CompoundTag tag,
        final JsonObject object,
        final String key
    ) {
        final JsonElement identifiersElement = object.get(key);
        if (identifiersElement == null) {
            return;
        }

        if (identifiersElement.isJsonObject()) {
            // Pre 1.13
            LOGGER.debug("Identifiers for {} are not an array", key);
            return;
        }

        // Add to global identifiers if not already present
        final JsonArray identifiers = identifiersElement.getAsJsonArray();
        final JsonArray globalIdentifiersArray = runContext.globalIdentifierArray(key);
        final Object2IntMap<String> globalIdentifiers = runContext.globalIdentifierMap(key);

        for (int id = 0; id < identifiers.size(); id++) {
            final JsonElement entry = identifiers.get(id);
            if (entry.isJsonNull()) {
                continue;
            }

            final String identifier = entry.getAsString();
            if (globalIdentifiers.containsKey(identifier)) {
                continue;
            }

            runContext.addGlobalIdentifier(key, identifier);
        }

        // Use the same compact storage on the identifier->global identifier files, just about halves the size
        // Remove mapped size to avoid unnecessary file changes
        MappingsResult result = MappingsLoader.map(identifiers, globalIdentifiersArray, null, errorStrategy);
        result = new MappingsResult(result.mappings(), -1, result.emptyMappings(), result.identityMappings(), result.shiftChanges());
        serialize(result, tag, key, true);
    }

    /**
     * Writes an int to int mappings result to the ntb tag.
     *
     * @param result              result with int to int mappings
     * @param parent              tag to write to
     * @param key                 key to write to
     * @param alwaysWriteIdentity whether to write identity mappings even if there are no changes
     */
    private void serialize(final MappingsResult result, final CompoundTag parent, final String key, final boolean alwaysWriteIdentity) {
        final int[] mappings = result.mappings();
        final int numberOfChanges = mappings.length - result.identityMappings();
        final boolean hasChanges = numberOfChanges != 0 || result.emptyMappings() != 0;
        if (!hasChanges && !alwaysWriteIdentity) {
            LOGGER.debug("{}: Skipped due to no relevant id changes", key);
            return;
        }

        final CompoundTag tag = new CompoundTag();
        parent.put(key, tag);
        if (result.mappedSize() != -1) {
            tag.putInt("mappedSize", result.mappedSize());
        }

        if (!hasChanges) {
            tag.putByte("id", IDENTITY_ID);
            tag.putInt("size", mappings.length);
            runContext.countStorageStrategy(IDENTITY_ID);
            return;
        }

        // Compare output sizes to pick the most optimal strategy.
        // The whole run is so fast that it's free to just do the actual encode runs.
        final ByteArrayTag directValues = directValues(mappings);
        final ByteArrayTag changedValues = changedValues(result, numberOfChanges);
        final ByteArrayTag shiftValues = shiftValues(result, key);
        final byte id;
        final ByteArrayTag values;
        if (directValues.length() <= changedValues.length() && directValues.length() <= shiftValues.length()) {
            LOGGER.debug("{}: Storing directly", key);
            id = DIRECT_ID;
            values = directValues;
        } else if (changedValues.length() <= shiftValues.length()) {
            LOGGER.debug("{}: Storing as changed and mapped arrays", key);
            id = CHANGES_ID;
            values = changedValues;
        } else {
            LOGGER.debug("{}: Storing as shifts", key);
            id = SHIFTS_ID;
            values = shiftValues;
        }

        tag.putByte("id", id);
        tag.putInt("size", mappings.length);
        tag.put("val", values);
        runContext.countStorageStrategy(id);
    }

    /**
     * Packs full mapped ids as zigzag varints of the difference to the previous mapped id.
     *
     * @param mappings the mappings to pack
     * @return the packed mappings
     */
    static ByteArrayTag directValues(final int[] mappings) {
        final ByteArrayList out = new ByteArrayList();
        int prev = 0;
        for (final int mappedId : mappings) {
            VarInts.writeZigZag(out, mappedId - prev);
            prev = mappedId;
        }
        return new ByteArrayTag(out.toByteArray());
    }

    /**
     * Packs id and value pairs as varints. The id is stored as the difference to the previous id
     * (ids always have to be ascending), the value as the zigzag difference to the previous value.
     *
     * @param at     the ids to pack
     * @param values the values to pack
     * @return the packed mappings
     */
    static ByteArrayTag atValuePairs(final int[] at, final int[] values) {
        final ByteArrayList out = new ByteArrayList();
        int prevAt = -1;
        int prevValue = 0;
        for (int i = 0; i < at.length; i++) {
            VarInts.write(out, at[i] - prevAt - 1);
            VarInts.writeZigZag(out, values[i] - prevValue);
            prevAt = at[i];
            prevValue = values[i];
        }
        return new ByteArrayTag(out.toByteArray());
    }

    /**
     * Packs only the changed ids and their mapped values instead of an entry for every single identifier.
     *
     * @param result          result with int to int mappings
     * @param numberOfChanges number of changed mappings
     * @return the packed changed mappings
     */
    static ByteArrayTag changedValues(final MappingsResult result, final int numberOfChanges) {
        final int[] mappings = result.mappings();
        final int[] unmapped = new int[numberOfChanges];
        final int[] mapped = new int[numberOfChanges];
        int index = 0;
        for (int i = 0; i < mappings.length; i++) {
            final int mappedId = mappings[i];
            if (mappedId != i) {
                unmapped[index] = i;
                mapped[index] = mappedId;
                index++;
            }
        }

        if (index != numberOfChanges) {
            throw new IllegalStateException("Index " + index + " does not equal number of changes " + numberOfChanges);
        }

        return atValuePairs(unmapped, mapped);
    }

    /**
     * Packs the ids at which the mapped ids no longer shift by 1 from the previous mapped id.
     *
     * @param result result with int to int mappings
     * @param key    key to write to
     * @return the packed shifted mappings
     */
    static ByteArrayTag shiftValues(final MappingsResult result, final String key) {
        final int[] mappings = result.mappings();
        final int[] shiftsAt = new int[result.shiftChanges()];
        final int[] shiftsTo = new int[result.shiftChanges()];

        int index = 0;
        // Check the first entry
        if (mappings[0] != 0) {
            shiftsAt[0] = 0;
            shiftsTo[0] = mappings[0];
            index++;
        }

        for (int id = 1; id < mappings.length; id++) {
            final int mappedId = mappings[id];
            if (mappedId != mappings[id - 1] + 1) {
                shiftsAt[index] = id;
                shiftsTo[index] = mappedId;
                index++;
            }
        }

        if (index != result.shiftChanges()) {
            throw new IllegalStateException("Index " + index + " does not equal number of changes " + result.shiftChanges() + " for " + key);
        }

        return atValuePairs(shiftsAt, shiftsTo);
    }

    public static void write(final CompoundTag tag, final Path path) throws IOException {
        TAG_WRITER.write(path, tag, false);
    }

    public void setErrorStrategy(final ErrorStrategy errorStrategy) {
        this.errorStrategy = errorStrategy;
    }
}
