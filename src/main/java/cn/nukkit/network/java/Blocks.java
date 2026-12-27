package cn.nukkit.network.java;

import cn.nukkit.GameVersion;
import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.item.Item;
import cn.nukkit.level.BlockPalette;
import cn.nukkit.level.GlobalBlockPalette;
import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.ListTag;
import cn.nukkit.nbt.tag.Tag;
import cn.nukkit.network.protocol.ProtocolInfo;
import com.google.gson.Gson;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.GZIPInputStream;

final class Blocks {

    private static int[] fullIds;
    private static final Map<Integer, Integer> javaStates = new HashMap<>();
    private static final Map<Integer, String> stateNames = new HashMap<>();
    private static final Map<Integer, Map<String, Object>> stateProperties = new HashMap<>();
    private static final Map<String, List<Integer>> nameStates = new HashMap<>();
    private static final Map<String, Integer> defaults = new HashMap<>();
    private static final Map<Integer, String> itemNames = new HashMap<>();
    private static final Map<String, Integer> itemIds = new HashMap<>();
    private static final Map<String, String> toBedrockItem = new HashMap<>();
    private static final Map<String, String> toJavaItem = new HashMap<>();

    static synchronized void load(Server server) {
        if (fullIds != null) {
            return;
        }
        File folder = new File(server.getDataPath(), "java-data");
        try {
            Map<String, Object> blocks = json(new File(folder, "reports/blocks.json"));
            for (Map.Entry<String, Object> block : blocks.entrySet()) {
                for (Object raw : (List<?>) map(block.getValue()).get("states")) {
                    Map<String, Object> state = map(raw);
                    int id = ((Number) state.get("id")).intValue();
                    stateNames.put(id, block.getKey());
                    stateProperties.put(id, state.containsKey("properties") ? map(state.get("properties")) : Collections.emptyMap());
                    nameStates.computeIfAbsent(block.getKey(), key -> new ArrayList<>()).add(id);
                    if (Boolean.TRUE.equals(state.get("default"))) {
                        defaults.put(block.getKey(), id);
                    }
                }
            }

            Map<String, Object> registry = map(map(json(new File(folder, "reports/registries.json")).get("minecraft:item")).get("entries"));
            for (Map.Entry<String, Object> entry : registry.entrySet()) {
                int id = ((Number) map(entry.getValue()).get("protocol_id")).intValue();
                itemNames.put(id, entry.getKey());
                itemIds.put(entry.getKey(), id);
            }

            for (Map.Entry<String, Object> entry : json(new File(folder, "items.json")).entrySet()) {
                String bedrock = namespaced((String) map(entry.getValue()).get("bedrock_identifier"));
                toBedrockItem.put(entry.getKey(), bedrock);
                if (!toJavaItem.containsKey(bedrock) || entry.getKey().equals(bedrock)) {
                    toJavaItem.put(bedrock, entry.getKey());
                }
            }

            loadStates(server, new File(folder, "blocks.nbt"));
        } catch (Exception e) {
            server.getLogger().error("[Java] Failed to load block tables: " + e);
            fullIds = new int[0];
        }
    }

    private static void loadStates(Server server, File file) throws IOException {
        BlockPalette palette = GlobalBlockPalette.getPaletteByProtocol(GameVersion.byProtocol(ProtocolInfo.CURRENT_PROTOCOL, false));
        Tag read;
        try (InputStream in = new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file.toPath())))) {
            read = NBTIO.readTag(in, ByteOrder.BIG_ENDIAN, false);
        }
        CompoundTag root = (CompoundTag) read;
        ListTag<CompoundTag> mappings = root.getList("bedrock_mappings", CompoundTag.class);
        fullIds = new int[mappings.size()];
        int unknown = 0;
        for (int i = 0; i < fullIds.length; i++) {
            CompoundTag mapping = mappings.get(i);
            String javaName = stateNames.getOrDefault(i, "minecraft:stone");
            String name = mapping.contains("bedrock_identifier") ? namespaced(mapping.getString("bedrock_identifier")) : javaName;
            CompoundTag state = new CompoundTag().putString("name", name).putCompound("states", mapping.getCompound("state"));
            int fullId = fullIdOf(palette, state);
            if (fullId < 0) {
                fullId = substitute(javaName);
                unknown++;
            } else if (matches(palette, fullId, state)) {
                javaStates.putIfAbsent(fullId, i);
            }
            fullIds[i] = fullId;
        }
        for (int id : defaults.values()) {
            if (id < fullIds.length && javaStates.containsKey(fullIds[id])
                    && stateNames.get(id).equals(stateNames.get(javaStates.get(fullIds[id])))) {
                javaStates.put(fullIds[id], id);
            }
        }
        for (int i = 0; i < fullIds.length; i++) {
            javaStates.putIfAbsent(fullIds[i], i);
        }
        server.getLogger().info("[Java] Loaded " + fullIds.length + " Java block states, " + unknown + " replaced");
    }

    private static boolean wooden(String name) {
        return name.matches(".*(planks|log|wood|oak|spruce|birch|jungle|acacia|poplar|mangrove|cherry|bamboo).*");
    }

    private static int substitute(String name) {
        return (wooden(name) ? Block.PLANKS : Block.STONE) << Block.DATA_BITS;
    }

    private static Method fullIdMethod;
    private static Method matchesMethod;
    private static boolean reflected;

    /** BlockPalette method names differ between Nukkit forks, so they are looked up once by reflection. */
    private static synchronized void reflect() {
        if (reflected) {
            return;
        }
        reflected = true;
        for (String name : new String[]{"getLegacyFullIdWithFallback", "getLegacyFullId"}) {
            try {
                fullIdMethod = BlockPalette.class.getMethod(name, CompoundTag.class);
                break;
            } catch (NoSuchMethodException ignored) {
            }
        }
        try {
            matchesMethod = BlockPalette.class.getMethod("matchesLegacyFullId", int.class, CompoundTag.class);
        } catch (NoSuchMethodException ignored) {
        }
    }

    private static int fullIdOf(BlockPalette palette, CompoundTag state) {
        reflect();
        if (fullIdMethod == null) {
            return -1;
        }
        try {
            return (Integer) fullIdMethod.invoke(palette, state);
        } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
            return -1;
        }
    }

    private static boolean matches(BlockPalette palette, int fullId, CompoundTag state) {
        reflect();
        if (matchesMethod == null) {
            return true;
        }
        try {
            return (Boolean) matchesMethod.invoke(palette, fullId, state);
        } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
            return true;
        }
    }

    static int javaState(int fullId) {
        if (fullId >> Block.DATA_BITS == 0) {
            return 0;
        }
        Integer state = javaStates.get(fullId);
        if (state == null) {
            state = javaStates.get(fullId >> Block.DATA_BITS << Block.DATA_BITS);
        }
        return state != null ? state : defaults.getOrDefault("minecraft:stone", 1);
    }

    static int stateCount() {
        return stateNames.size();
    }

    static int item(String javaName) {
        return itemIds.getOrDefault(javaName, 0);
    }

    static Item bedrockItem(int javaItem) {
        String name = itemNames.get(javaItem);
        if (name == null || name.equals("minecraft:air")) {
            return Item.get(0);
        }
        Item item = Item.fromString(toBedrockItem.getOrDefault(name, name));
        if (item.getId() != 0) {
            return item;
        }
        Integer state = defaults.get(name);
        if (state != null && state < fullIds.length) {
            return Block.fromFullId(fullIds[state]).toItem();
        }
        return Item.get(Block.STONE);
    }

    static int javaItem(Item item) {
        if (item == null || item.getId() == 0) {
            return 0;
        }
        String name = item.getNamespaceId(ProtocolInfo.CURRENT_PROTOCOL);
        String javaName = toJavaItem.getOrDefault(name, name);
        Integer id = itemIds.get(javaName);
        return id != null ? id : item(wooden(String.valueOf(name)) ? "minecraft:oak_planks" : "minecraft:stone");
    }

    static int placement(int javaItem, int face, double yaw, float cursorY) {
        String name = itemNames.get(javaItem);
        Integer best = name == null ? null : defaults.get(name);
        if (best == null) {
            return -1;
        }
        String[] horizontal = {"south", "west", "north", "east"};
        String facing = horizontal[Math.floorMod((int) Math.floor(yaw / 90 + 0.5), 4)];
        if (!name.endsWith("_stairs")) {
            facing = horizontal[Math.floorMod((int) Math.floor(yaw / 90 + 0.5) + 2, 4)];
        }
        String axis = face < 2 ? "y" : face < 4 ? "z" : "x";
        String half = face == 0 || face > 1 && cursorY > 0.5f ? "top" : "bottom";
        Map<String, Object> wanted = new HashMap<>(stateProperties.get(best));
        replace(wanted, "facing", facing);
        replace(wanted, "axis", axis);
        if (name.endsWith("_slab")) {
            replace(wanted, "type", half);
        } else if (name.endsWith("_stairs") || name.endsWith("trapdoor")) {
            replace(wanted, "half", half);
        }
        for (int state : nameStates.get(name)) {
            if (stateProperties.get(state).equals(wanted)) {
                return state;
            }
        }
        return best;
    }

    private static void replace(Map<String, Object> properties, String key, String value) {
        if (properties.containsKey(key)) {
            properties.put(key, value);
        }
    }

    static int upperHalf(int state) {
        Map<String, Object> wanted = new HashMap<>(stateProperties.get(state));
        if (!"lower".equals(wanted.get("half"))) {
            return -1;
        }
        wanted.put("half", "upper");
        for (int other : nameStates.get(stateNames.get(state))) {
            if (stateProperties.get(other).equals(wanted)) {
                return other;
            }
        }
        return -1;
    }

    static Block block(int state) {
        return Block.fromFullId(state >= 0 && state < fullIds.length ? fullIds[state] : Block.STONE << Block.DATA_BITS);
    }

    static boolean replaceable(int id) {
        return id == 0 || id >= 8 && id <= 11;
    }

    private static String namespaced(String name) {
        return name.indexOf(':') < 0 ? "minecraft:" + name : name;
    }

    private static Map<String, Object> json(File file) throws IOException {
        try (Reader reader = new InputStreamReader(Files.newInputStream(file.toPath()), StandardCharsets.UTF_8)) {
            return map(new Gson().fromJson(reader, Object.class));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
