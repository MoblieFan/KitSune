package cn.nukkit.network.java;

import cn.nukkit.Player;
import cn.nukkit.plugin.InternalPlugin;
import cn.nukkit.Server;
import cn.nukkit.entity.Entity;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.entity.data.Skin;
import cn.nukkit.block.Block;
import cn.nukkit.event.entity.EntityDamageEvent;
import cn.nukkit.item.Item;
import cn.nukkit.level.Level;
import cn.nukkit.level.Position;
import cn.nukkit.math.Vector3;
import cn.nukkit.network.protocol.AddPlayerPacket;
import cn.nukkit.network.protocol.AnimatePacket;
import cn.nukkit.network.protocol.EntityEventPacket;
import cn.nukkit.network.protocol.MobEquipmentPacket;
import cn.nukkit.network.protocol.types.ContainerIds;
import cn.nukkit.network.protocol.MovePlayerPacket;
import cn.nukkit.network.protocol.PlayerListPacket;
import cn.nukkit.network.protocol.RemoveEntityPacket;
import cn.nukkit.network.protocol.SetEntityDataPacket;
import cn.nukkit.scheduler.Task;
import com.google.gson.Gson;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

final class Connection implements Runnable {

    static final int PROTOCOL = 779;
    static final String VERSION = "26.4-26.4.1";
    static final String SUPPORTED_VERSIONS_LABEL = "26.4 / 26.4.1";
    private static final int RADIUS = 3;
    private static final String[] SYNCED = {
            "banner_pattern", "block_sound_set", "block_transformer", "chat_type", "damage_type",
            "decorated_pot_pattern", "dialog", "dimension_type", "dispense_behavior", "enchantment",
            "instrument", "jukebox_song", "painting_variant", "sulfur_cube_archetype", "test_environment",
            "test_instance", "timeline", "trim_material", "trim_pattern", "world_clock", "worldgen/biome",
            "cat_variant", "cat_sound_variant", "chicken_variant", "chicken_sound_variant", "cow_variant",
            "cow_sound_variant", "frog_variant", "pig_variant", "pig_sound_variant", "wolf_variant",
            "wolf_sound_variant", "zombie_nautilus_variant"};

    private final Server server;
    private final Config config;
    private final Socket socket;
    private final Map<String, List<String>> registries = new LinkedHashMap<>();
    private final Set<Long> sent = new HashSet<>();
    private final File folder;
    private Map<String, Object> packets;
    private Map<String, Object> blocks;
    private DataInputStream in;
    private OutputStream out;

    private static final double EYE_HEIGHT = 1.62;
    private static final int JAVA_ENTITY_BASE = 10_000_000;
    private static final int LP_VELOCITY_SINCE = 773;

    private final Sync sync;
    private final Object lock = new Object();
    private final long ghostId = Sync.nextGhostId();
    private final Map<UUID, Seen> seen = new HashMap<>();
    private final Map<UUID, Player> viewers = new HashMap<>();
    private int protocol;
    private int playerType;
    private String name;
    private UUID uuid;
    private volatile boolean playing;
    private volatile double posX, posY, posZ;
    private volatile float rotYaw, rotPitch;
    private volatile boolean ground = true;
    private volatile boolean sneaking, sprinting;
    private volatile long lastReceived = System.currentTimeMillis();
    private long lastAliveSent;
    private JavaSender sender;
    private final Map<UUID, Long> pending = new HashMap<>(); // Bedrock players waiting to be shown this Java player
    private double sentX = Double.NaN, sentY, sentZ;
    private float sentYaw, sentPitch;
    private boolean sentGround;
    private final int[] hotbar = new int[9];
    private volatile int offhand;
    private volatile int held;
    private int inventoryState;
    private float health = 20;
    private long lastHurt, lastHeal;

    Connection(Server server, Config config, Socket socket) {
        this.server = server;
        this.config = config;
        this.socket = socket;
        this.folder = new File(server.getDataPath(), "java-data");
        this.sync = Sync.of(server);
    }

    @Override
    public void run() {
        try (Socket client = socket) {
            client.setSoTimeout(30_000);
            client.setKeepAlive(true);
            client.setTcpNoDelay(true);
            in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
            out = client.getOutputStream();

            DataInputStream handshake = body(Packet.readFrame(in, 4096), 0x00);
            int protocol = Packet.readVarInt(handshake);
            Packet.readString(handshake, 1024);
            handshake.readUnsignedShort();
            int next = Packet.readVarInt(handshake);

            if (next == 1) {
                status(protocol);
            } else if (next == 2 || next == 3) {
                login(protocol);
            }
        } catch (Exception e) {
            server.getLogger().info("[Java] Connection closed: " + e);
        }
    }

    private static boolean supported(int protocol) {
        return protocol == 778 || protocol == 779;
    }

    private static DataInputStream body(byte[] frame, int expectedId) throws IOException {
        DataInputStream data = new DataInputStream(new ByteArrayInputStream(frame));
        int id = Packet.readVarInt(data);
        if (id != expectedId) {
            throw new IOException("Unexpected packet id: " + id);
        }
        return data;
    }

    private void status(int protocol) throws IOException {
        body(Packet.readFrame(in, 64), 0x00);
        String response = "{\"version\":{\"name\":" + Packet.json(SUPPORTED_VERSIONS_LABEL)
                + ",\"protocol\":" + (supported(protocol) ? protocol : PROTOCOL) + "},"
                + "\"players\":{\"max\":" + server.getMaxPlayers() + ",\"online\":" + (server.getOnlinePlayers().size() + sync.count()) + "},"
                + "\"description\":{\"text\":" + Packet.json(server.getMotd()) + "}}";
        Buf status = new Buf();
        status.string(response);
        Packet.writeFrame(out, 0x00, status.bytes());

        long time = body(Packet.readFrame(in, 64), 0x01).readLong();
        Buf pong = new Buf();
        pong.data.writeLong(time);
        Packet.writeFrame(out, 0x01, pong.bytes());
    }

    private void login(int protocol) throws Exception {
        DataInputStream start = body(Packet.readFrame(in, 1024), 0x00);
        String name = Packet.readString(start, 16);
        if (!name.matches("[A-Za-z0-9_]{1,16}")) {
            throw new IOException("Invalid player name");
        }
        String refuse = null;
        if (!config.javaPlayersCanJoin) {
            refuse = config.joinDisabledMessage;
        } else if (!supported(protocol)) {
            refuse = "Minecraft Java " + SUPPORTED_VERSIONS_LABEL + " is required";
        } else if (!new File(folder, "reports/packets.json").isFile()
                || !new File(folder, "data/minecraft/dimension_type").isDirectory()) {
            refuse = "Server java-data folder is missing or incomplete";
        }
        if (refuse == null && sync.isNameTaken(name)) {
            refuse = "A player named " + name + " is already on the server";
        }
        if (refuse != null) {
            Buf reason = new Buf();
            reason.string("{\"text\":" + Packet.json(refuse) + "}");
            Packet.writeFrame(out, 0x00, reason.bytes());
            return;
        }

        packets = json("reports/packets.json");
        blocks = json("reports/blocks.json");

        this.protocol = protocol;
        this.name = name;
        this.uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));

        Buf success = new Buf();
        success.uuid(uuid);
        success.string(name);
        success.varInt(0);
        success.uuid(UUID.randomUUID());
        success.data.writeByte(0);
        send("login", "login_finished", success);
        body(Packet.readFrame(in, 64), id("login", "serverbound", "login_acknowledged"));

        configure(protocol == 778 ? "26.4" : "26.4.1");
        play(name);
    }

    private void configure(String version) throws Exception {
        Buf known = new Buf();
        known.varInt(1);
        known.string("minecraft");
        known.string("core");
        known.string(version);
        send("configuration", "select_known_packs", known);

        DataInputStream reply = await("configuration", "select_known_packs");
        if (Packet.readVarInt(reply) == 0) {
            throw new IOException("Client has no core pack " + version);
        }

        for (String registry : SYNCED) {
            List<String> entries = new ArrayList<>();
            list(new File(folder, "data/minecraft/" + registry), "", entries);
            if (entries.isEmpty()) {
                continue;
            }
            Collections.sort(entries);
            registries.put(registry, entries);
            Buf data = new Buf();
            data.string("minecraft:" + registry);
            data.varInt(entries.size());
            for (String entry : entries) {
                data.string(entry);
                data.data.writeBoolean(false);
            }
            send("configuration", "registry_data", data);
        }
        sendTags();
        send("configuration", "finish_configuration", new Buf());
        await("configuration", "finish_configuration");
    }

    private void sendTags() throws IOException {
        Map<String, Object> builtin = json("reports/registries.json");
        Set<String> names = new LinkedHashSet<>(registries.keySet());
        for (String key : builtin.keySet()) {
            names.add(key.substring("minecraft:".length()));
        }
        Buf all = new Buf();
        int count = 0;
        for (String registry : names) {
            File root = new File(folder, "data/minecraft/tags/" + registry);
            List<String> tags = new ArrayList<>();
            list(root, "", tags);
            if (tags.isEmpty()) {
                continue;
            }
            Map<String, Integer> ids = new HashMap<>();
            if (registries.containsKey(registry)) {
                for (String entry : registries.get(registry)) {
                    ids.put(entry, ids.size());
                }
            } else {
                Map<String, Object> entries = map(map(builtin.get("minecraft:" + registry)).get("entries"));
                for (Map.Entry<String, Object> entry : entries.entrySet()) {
                    ids.put(entry.getKey(), number(map(entry.getValue()).get("protocol_id")));
                }
            }
            all.string("minecraft:" + registry);
            all.varInt(tags.size());
            for (String tag : tags) {
                Set<Integer> values = new LinkedHashSet<>();
                resolve(root, tag, ids, values);
                all.string(tag);
                all.varInt(values.size());
                for (int value : values) {
                    all.varInt(value);
                }
            }
            count++;
        }
        Buf packet = new Buf();
        packet.varInt(count);
        packet.data.write(all.bytes());
        send("configuration", "update_tags", packet);
    }

    private void resolve(File root, String tag, Map<String, Integer> ids, Set<Integer> result) throws IOException {
        File file = new File(root, tag.substring("minecraft:".length()) + ".json");
        if (!file.isFile()) {
            return;
        }
        for (Object raw : (List<?>) json(file).get("values")) {
            String value = raw instanceof String ? (String) raw : (String) map(raw).get("id");
            if (value.startsWith("#")) {
                resolve(root, value.substring(1), ids, result);
            } else if (ids.containsKey(value)) {
                result.add(ids.get(value));
            }
        }
    }

    private void play(String name) throws Exception {
        Level level = server.getDefaultLevel();
        // chunks must only be loaded/generated by the main server thread; doing it here raced with Bedrock logins
        Position spawn = onMain(level::getSafeSpawn);
        double x = spawn.getX(), y = spawn.getY() + 1, z = spawn.getZ();

        Buf join = new Buf();
        join.data.writeInt(1_000_000);
        join.data.writeBoolean(false);
        join.varInt(1);
        join.string("minecraft:overworld");
        join.varInt(server.getMaxPlayers());
        join.varInt(RADIUS);
        join.varInt(RADIUS);
        join.data.writeBoolean(false);
        join.data.writeBoolean(true);
        join.data.writeBoolean(false);
        join.varInt(registries.get("dimension_type").indexOf("minecraft:overworld"));
        join.string("minecraft:overworld");
        join.varInt(config.defaultGamemode);
        join.varInt(0);
        join.data.writeBoolean(false);
        join.data.writeBoolean(false);
        join.varInt(0);
        join.varInt(63);
        join.data.writeBoolean(false);
        join.data.writeBoolean(false);
        send("play", "login", join);

        Buf event = new Buf();
        event.data.writeByte(13);
        event.data.writeFloat(0);
        send("play", "game_event", event);

        Buf mode = new Buf();
        mode.data.writeByte(3);
        mode.data.writeFloat(config.defaultGamemode);
        send("play", "game_event", mode);

        int chunkX = (int) Math.floor(x) >> 4, chunkZ = (int) Math.floor(z) >> 4;
        chunks(level, chunkX, chunkZ);

        Buf position = new Buf();
        position.varInt(1);
        position.data.writeDouble(x);
        position.data.writeDouble(y);
        position.data.writeDouble(z);
        position.data.writeDouble(0);
        position.data.writeDouble(0);
        position.data.writeDouble(0);
        position.data.writeFloat(0);
        position.data.writeFloat(0);
        position.data.writeInt(0);
        send("play", "player_position", position);

        int chat = id("play", "serverbound", "chat");
        int move = id("play", "serverbound", "move_player_pos");
        int moveLook = id("play", "serverbound", "move_player_pos_rot");
        int look = optionalId("play", "serverbound", "move_player_rot");
        int status = optionalId("play", "serverbound", "move_player_status_only");

        int chatCommand = optionalId("play", "serverbound", "chat_command");
        int chatCommandSigned = optionalId("play", "serverbound", "chat_command_signed");
        sender = new JavaSender(server, this, name);
        // An AFK player sends almost nothing; liveness is checked with timed keep-alives instead of a socket timeout.
        socket.setSoTimeout(0);
        lastReceived = System.currentTimeMillis();

        int punch = optionalId("play", "serverbound", "punch");
        int input = optionalId("play", "serverbound", "player_input");
        int command = optionalId("play", "serverbound", "player_command");
        int attack = optionalId("play", "serverbound", "attack");

        int dig = optionalId("play", "serverbound", "player_action");
        int useOn = optionalId("play", "serverbound", "use_item_on");
        int carried = optionalId("play", "serverbound", "set_carried_item");
        int creative = optionalId("play", "serverbound", "set_creative_mode_slot");
        int click = optionalId("play", "serverbound", "container_click");

        // the hotbar starts empty: no items are handed out (creative mode players pick their own)
        inventory();

        Map<String, Object> entityTypes = map(map(json("reports/registries.json").get("minecraft:entity_type")).get("entries"));
        playerType = number(map(entityTypes.get("minecraft:player")).get("protocol_id"));
        posX = x;
        posY = y;
        posZ = z;

        server.getLogger().info("[Java] " + name + " joined the world");
        if (config.askAnyJoin) {
            announce("\u00a7e" + name + " joined the game");
        }
        sync.add(this);
        playing = true;

        try {
            while (!socket.isClosed()) {
                DataInputStream packet = new DataInputStream(new ByteArrayInputStream(Packet.readFrame(in, 1 << 17)));
                int packetId = Packet.readVarInt(packet);
                lastReceived = System.currentTimeMillis();
                if (packetId == chatCommand || packetId == chatCommandSigned) {
                    String line = Packet.readString(packet, 32767);
                    main(() -> server.dispatchCommand(sender, line));
                } else if (packetId == chat) {
                    announce("<" + name + "> " + Packet.readString(packet, 256));
                } else if (packetId == move || packetId == moveLook) {
                    double nx = packet.readDouble();
                    double ny = packet.readDouble();
                    double nz = packet.readDouble();
                    if (packetId == moveLook) {
                        rotYaw = packet.readFloat();
                        rotPitch = packet.readFloat();
                    }
                    ground = (packet.readUnsignedByte() & 1) != 0;
                    posX = nx;
                    posY = ny;
                    posZ = nz;
                    publishMovement();
                    int nextX = (int) Math.floor(nx) >> 4;
                    int nextZ = (int) Math.floor(nz) >> 4;
                    if (nextX != chunkX || nextZ != chunkZ) {
                        chunkX = nextX;
                        chunkZ = nextZ;
                        chunks(level, chunkX, chunkZ);
                    }
                } else if (packetId == look) {
                    rotYaw = packet.readFloat();
                    rotPitch = packet.readFloat();
                    ground = (packet.readUnsignedByte() & 1) != 0;
                    publishMovement();
                } else if (packetId == status) {
                    ground = (packet.readUnsignedByte() & 1) != 0;
                    publishMovement();
                } else if (packetId == punch) {
                    swing();
                } else if (packetId == input) {
                    boolean shift = (packet.readUnsignedByte() & 0x20) != 0;
                    if (shift != sneaking) {
                        sneaking = shift;
                        publishFlags();
                    }
                } else if (packetId == command) {
                    Packet.readVarInt(packet);
                    int action = Packet.readVarInt(packet);
                    if (action == 1 || action == 2) {
                        sprinting = action == 1;
                        publishFlags();
                    }
                } else if (packetId == dig) {
                    int state = Packet.readVarInt(packet);
                    long pos = packet.readLong();
                    packet.readByte();
                    int sequence = Packet.readVarInt(packet);
                    if (state == 6 && config.defaultGamemode != 3) {
                        int previous = offhand;
                        offhand = hotbar[held];
                        hotbar[held] = previous;
                        inventory();
                        publishHands();
                    }
                    if (state <= 2) {
                        boolean broken = config.defaultGamemode == 1 ? state == 0 : state == 2;
                        main(() -> dig(pos, broken, sequence));
                    }
                } else if (packetId == useOn) {
                    int hand = Packet.readVarInt(packet);
                    long pos = packet.readLong();
                    int face = Packet.readVarInt(packet);
                    packet.readFloat();
                    float cursorY = packet.readFloat();
                    packet.skipBytes(6);
                    int sequence = Packet.readVarInt(packet);
                    int item = hand == 0 ? hotbar[held] : offhand;
                    main(() -> place(pos, face, Blocks.placement(item, face, rotYaw, cursorY), sequence));
                } else if (packetId == carried) {
                    held = Math.max(0, Math.min(8, packet.readShort()));
                    publishHands();
                } else if (packetId == creative && config.defaultGamemode == 1) {
                    int slot = packet.readShort();
                    int count = Packet.readVarInt(packet);
                    int item = count > 0 ? Packet.readVarInt(packet) : -1;
                    if (slot >= 36 && slot <= 44) {
                        hotbar[slot - 36] = Math.max(0, item);
                        publishHands();
                    } else if (slot == 45) {
                        offhand = Math.max(0, item);
                        publishHands();
                    }
                } else if (packetId == click) {
                    inventory();
                } else if (packetId == attack) {
                    attack(Packet.readVarInt(packet));
                }
            }
        } finally {
            leave();
        }
    }

    private void publishMovement() {
        synchronized (lock) {
            if (playing && !viewers.isEmpty() && ghostMoved()) {
                moveGhost();
            }
        }
    }

    private void swing() {
        synchronized (lock) {
            if (!playing || viewers.isEmpty()) {
                return;
            }
            AnimatePacket animate = new AnimatePacket();
            animate.eid = ghostId;
            animate.action = AnimatePacket.Action.SWING_ARM;
            Server.broadcastPacket(viewers.values(), animate);
        }
    }

    private void publishFlags() {
        synchronized (lock) {
            if (!playing || viewers.isEmpty()) {
                return;
            }
            SetEntityDataPacket data = new SetEntityDataPacket();
            data.eid = ghostId;
            data.metadata = new EntityMetadata().putLong(Entity.DATA_FLAGS, flags());
            Server.broadcastPacket(viewers.values(), data);
        }
    }

    private long flags() {
        long flags = (1L << Entity.DATA_FLAG_CAN_SHOW_NAMETAG)
                | (1L << Entity.DATA_FLAG_ALWAYS_SHOW_NAMETAG)
                | (1L << Entity.DATA_FLAG_HAS_COLLISION);
        if (sneaking) {
            flags |= 1L << Entity.DATA_FLAG_SNEAKING;
        }
        if (sprinting) {
            flags |= 1L << Entity.DATA_FLAG_SPRINTING;
        }
        return flags;
    }

    private void attack(int entityId) {
        server.getScheduler().scheduleTask(new Task() {
            @Override
            public void onRun(int currentTick) {
                hit(entityId);
            }
        });
    }

    private void hit(int entityId) {
        if (!playing || !server.getPropertyBoolean("pvp")) {
            return;
        }
        for (Player target : server.getOnlinePlayers().values()) {
            if (JAVA_ENTITY_BASE + (int) target.getId() != entityId) {
                continue;
            }
            double dx = target.getX() - posX, dy = target.getY() - posY, dz = target.getZ() - posZ;
            if (target.spawned && target.getLevel() == server.getDefaultLevel() && dx * dx + dy * dy + dz * dz <= 25
                    && target.attack(new EntityDamageEvent(target, EntityDamageEvent.DamageCause.CUSTOM, 1f))) {
                target.knockBack(null, 1, dx, dz, 0.4);
            }
            return;
        }
    }

    private boolean canBuild() {
        return config.defaultGamemode < 2;
    }

    private void main(Runnable task) {
        server.getScheduler().scheduleTask(new Task() {
            @Override
            public void onRun(int currentTick) {
                if (playing) {
                    task.run();
                }
            }
        });
    }

    private synchronized void inventory() throws IOException {
        Buf content = new Buf();
        content.varInt(0);
        content.varInt(++inventoryState);
        content.varInt(46);
        for (int slot = 0; slot < 46; slot++) {
            item(content, slot >= 36 && slot <= 44 ? hotbar[slot - 36] : slot == 45 ? offhand : 0);
        }
        content.varInt(0);
        send("play", "container_set_content", content);
    }

    private static void item(Buf buf, int item) throws IOException {
        if (item <= 0) {
            buf.varInt(0);
            return;
        }
        buf.varInt(1);
        buf.varInt(item);
        buf.varInt(0);
        buf.varInt(0);
    }

    private void publishHands() {
        synchronized (lock) {
            if (!playing) {
                return;
            }
            for (Player viewer : viewers.values()) {
                sendHands(viewer);
            }
        }
    }

    private void sendHands(Player viewer) {
        MobEquipmentPacket main = new MobEquipmentPacket();
        main.eid = ghostId;
        main.item = Blocks.bedrockItem(hotbar[held]);
        main.inventorySlot = held;
        main.hotbarSlot = held;
        viewer.dataPacket(main);

        MobEquipmentPacket other = new MobEquipmentPacket();
        other.eid = ghostId;
        other.item = Blocks.bedrockItem(offhand);
        other.inventorySlot = 1;
        other.windowId = ContainerIds.OFFHAND;
        viewer.dataPacket(other);
    }

    private void equipForJava(Seen known, State state) throws IOException {
        if (state.mainHand == known.mainHand && state.offHand == known.offHand) {
            return;
        }
        known.mainHand = state.mainHand;
        known.offHand = state.offHand;
        Buf equipment = new Buf();
        equipment.varInt(known.id);
        equipment.data.writeByte(0x80);
        item(equipment, state.mainHand);
        equipment.data.writeByte(1);
        item(equipment, state.offHand);
        send("play", "set_equipment", equipment);
    }

    private boolean reachable(int x, int y, int z) {
        double dx = x + 0.5 - posX, dy = y + 0.5 - posY - EYE_HEIGHT, dz = z + 0.5 - posZ;
        return y >= 0 && y < 256 && dx * dx + dy * dy + dz * dz <= 49;
    }

    private void dig(long pos, boolean broken, int sequence) {
        int x = (int) (pos >> 38), y = (int) (pos << 52 >> 52), z = (int) (pos << 26 >> 38);
        Level level = server.getDefaultLevel();
        if (broken && canBuild() && reachable(x, y, z)
                && (config.defaultGamemode == 1 || level.getBlockIdAt(x, y, z) != 7)) {
            level.setBlock(new Vector3(x, y, z), Block.get(0), true, true);
        }
        if (broken || !canBuild()) {
            sync.update(x, y, z);
        }
        sync.later(() -> acknowledge(sequence));
    }

    private void place(long pos, int face, int state, int sequence) {
        int x = (int) (pos >> 38), y = (int) (pos << 52 >> 52), z = (int) (pos << 26 >> 38);
        int[][] offsets = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};
        int[] offset = offsets[Math.max(0, Math.min(5, face))];
        int tx = x + offset[0], ty = y + offset[1], tz = z + offset[2];
        Level level = server.getDefaultLevel();
        if (state >= 0 && canBuild() && reachable(tx, ty, tz) && Blocks.replaceable(level.getBlockIdAt(tx, ty, tz))
                && !occupied(tx, ty, tz)) {
            int upper = Blocks.upperHalf(state);
            if (upper < 0 || ty < 255 && Blocks.replaceable(level.getBlockIdAt(tx, ty + 1, tz))) {
                level.setBlock(new Vector3(tx, ty, tz), Blocks.block(state), true, true);
                if (upper >= 0) {
                    level.setBlock(new Vector3(tx, ty + 1, tz), Blocks.block(upper), true, true);
                    sync.update(tx, ty + 1, tz);
                }
            }
        }
        sync.update(x, y, z);
        sync.update(tx, ty, tz);
        sync.later(() -> {
            acknowledge(sequence);
            try {
                inventory();
            } catch (IOException e) {
                abort();
            }
        });
    }

    private boolean occupied(int x, int y, int z) {
        if (inside(x, y, z, posX, posY, posZ)) {
            return true;
        }
        for (Player player : server.getOnlinePlayers().values()) {
            if (player.getLevel() == server.getDefaultLevel()
                    && inside(x, y, z, player.getX(), player.getY(), player.getZ())) {
                return true;
            }
        }
        return false;
    }

    private static boolean inside(int x, int y, int z, double px, double py, double pz) {
        return Math.abs(px - x - 0.5) < 0.8 && Math.abs(pz - z - 0.5) < 0.8 && y + 1 > py && y < py + 1.8;
    }

    private void acknowledge(int sequence) {
        try {
            Buf ack = new Buf();
            ack.varInt(sequence);
            send("play", "block_changed_ack", ack);
        } catch (IOException e) {
            abort();
        }
    }

    void block(int x, int y, int z, int fullId) {
        if (!playing) {
            return;
        }
        try {
            Buf update = new Buf();
            update.data.writeLong(((x & 0x3FFFFFFL) << 38) | ((z & 0x3FFFFFFL) << 12) | (y & 0xFFFL));
            update.varInt(Blocks.javaState(fullId));
            send("play", "block_update", update);
        } catch (IOException e) {
            abort();
        }
    }

    void swingForJava(Player player) {
        synchronized (lock) {
            Seen known = seen.get(player.getUniqueId());
            if (!playing || known == null) {
                return;
            }
            try {
                Buf animate = new Buf();
                animate.varInt(known.id);
                animate.data.writeByte(0);
                send("play", "animate", animate);
            } catch (IOException e) {
                abort();
            }
        }
    }

    boolean isGhost(long entityId) {
        return entityId == ghostId;
    }

    void hurtBy(Player attacker) {
        long now = System.currentTimeMillis();
        double dx = posX - attacker.getX(), dy = posY - attacker.getY(), dz = posZ - attacker.getZ();
        if (!playing || now - lastHurt < 500 || !server.getPropertyBoolean("pvp") || config.defaultGamemode % 2 == 1
                || attacker.getGamemode() == 3 || attacker.getLevel() != server.getDefaultLevel()
                || dx * dx + dy * dy + dz * dz > 25) {
            return;
        }
        lastHurt = now;
        EntityEventPacket event = new EntityEventPacket();
        event.eid = ghostId;
        event.event = EntityEventPacket.HURT_ANIMATION;
        synchronized (lock) {
            Server.broadcastPacket(viewers.values(), event);
        }
        sync.later(() -> damage(dx, dz));
    }

    private void damage(double dx, double dz) {
        if (!playing) {
            return;
        }
        health -= 1;
        boolean died = health <= 0;
        try {
            sendHealth();
            double length = Math.max(0.001, Math.sqrt(dx * dx + dz * dz));
            if (died) {
                health = 20;
                sendHealth();
                Position spawn = server.getDefaultLevel().getSafeSpawn();
                motion(spawn.getX(), spawn.getY() + 1, spawn.getZ(), 0, 0, 0, 0x18);
            } else {
                motion(0, 0, 0, dx / length * 0.4, 0.36, dz / length * 0.4, 0x1F);
            }
        } catch (IOException e) {
            abort();
            return;
        }
        if (died) {
            main(() -> announce("\u00a7e" + name + " died"));
        }
    }

    private void motion(double x, double y, double z, double vx, double vy, double vz, int flags) throws IOException {
        Buf position = new Buf();
        position.varInt(2);
        position.data.writeDouble(x);
        position.data.writeDouble(y);
        position.data.writeDouble(z);
        position.data.writeDouble(vx);
        position.data.writeDouble(vy);
        position.data.writeDouble(vz);
        position.data.writeFloat(0);
        position.data.writeFloat(0);
        position.data.writeInt(flags);
        send("play", "player_position", position);
    }

    private void sendHealth() throws IOException {
        Buf state = new Buf();
        state.data.writeFloat(health);
        state.varInt(20);
        state.data.writeFloat(5);
        send("play", "set_health", state);
    }

    void regenerate() {
        long now = System.currentTimeMillis();
        if (playing && health < 20 && now - lastHurt > 4000 && now - lastHeal > 2000) {
            lastHeal = now;
            health++;
            try {
                sendHealth();
            } catch (IOException e) {
                abort();
            }
        }
    }

    private void leave() {
        sync.remove(this);
        boolean wasPlaying;
        List<Player> targets;
        synchronized (lock) {
            wasPlaying = playing;
            playing = false;
            targets = new ArrayList<>(viewers.values());
            viewers.clear();
            seen.clear();
        }
        // remove the character from every Bedrock client immediately, whatever else happens
        for (Player viewer : targets) {
            hideGhostSafely(viewer);
        }
        if (!wasPlaying) {
            return;
        }
        server.getLogger().info("[Java] " + name + " left the world (removed for " + targets.size() + " Bedrock player(s))");
        if (config.askAnyJoin) {
            try {
                announce("\u00a7e" + name + " left the game");
            } catch (Throwable t) {
                server.getLogger().warning("[Java] Could not announce that " + name + " left: " + t);
            }
        }
        // safety net: repeat the removal once more a second later on the main thread
        try {
            server.getScheduler().scheduleDelayedTask(InternalPlugin.INSTANCE, () -> {
                for (Player viewer : targets) {
                    if (viewer.isOnline()) {
                        hideGhostSafely(viewer);
                    }
                }
            }, 20);
        } catch (Throwable ignored) {
        }
    }

    private void hideGhostSafely(Player viewer) {
        try {
            hideGhost(viewer);
        } catch (Throwable t) {
            server.getLogger().warning("[Java] Could not remove " + name + " for " + viewer.getName() + ": " + t);
        }
    }

    boolean isNamed(String other) {
        return name.equalsIgnoreCase(other);
    }

    void abort() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private void announce(String text) {
        Sync.ownMessage(true);
        try {
            server.broadcastMessage(text);
        } finally {
            Sync.ownMessage(false);
        }
        sync.chat(text);
    }


    void sync(Map<UUID, Player> visible, Map<UUID, State> states) {
        synchronized (lock) {
            if (!playing) {
                return;
            }
            try {
                long now = System.currentTimeMillis();
                if (now - lastReceived > 30_000) { // the client stopped answering keep-alives
                    abort();
                    return;
                }
                if (now - lastAliveSent >= 10_000) {
                    lastAliveSent = now;
                    Buf alive = new Buf();
                    alive.data.writeLong(now);
                    send("play", "keep_alive", alive);
                }
                for (Player player : visible.values()) {
                    State state = states.get(player.getUniqueId());
                    Seen known = seen.get(player.getUniqueId());
                    if (known != null && known.id != JAVA_ENTITY_BASE + (int) player.getId()) {
                        despawnForJava(player.getUniqueId(), known);
                        known = null;
                    }
                    if (known == null) {
                        known = new Seen(JAVA_ENTITY_BASE + (int) player.getId());
                        seen.put(player.getUniqueId(), known);
                        spawnForJava(player, known, state);
                    } else if (known.moved(state)) {
                        moveForJava(known, state);
                    }
                    equipForJava(known, state);
                    flagsForJava(known, state);
                }
                Iterator<Map.Entry<UUID, Seen>> gone = seen.entrySet().iterator();
                while (gone.hasNext()) {
                    Map.Entry<UUID, Seen> entry = gone.next();
                    if (!visible.containsKey(entry.getKey())) {
                        despawnForJava(entry.getKey(), entry.getValue());
                        gone.remove();
                    }
                }

                long nowMs = System.currentTimeMillis();
                pending.keySet().retainAll(visible.keySet());
                for (Player player : visible.values()) {
                    if (viewers.get(player.getUniqueId()) != player) {
                        // give a freshly joined Bedrock player a moment to finish loading before the character appears
                        long first = pending.computeIfAbsent(player.getUniqueId(), k -> nowMs);
                        if (nowMs - first < 1500) {
                            continue;
                        }
                        pending.remove(player.getUniqueId());
                        viewers.put(player.getUniqueId(), player);
                        showGhost(player, DefaultSkin.get(uuid));
                    }
                }
                Iterator<Map.Entry<UUID, Player>> left = viewers.entrySet().iterator();
                while (left.hasNext()) {
                    Map.Entry<UUID, Player> entry = left.next();
                    if (!visible.containsKey(entry.getKey())) {
                        if (entry.getValue().isOnline()) {
                            hideGhost(entry.getValue());
                        }
                        left.remove();
                    }
                }
                if (!viewers.isEmpty() && ghostMoved()) {
                    moveGhost();
                }
            } catch (IOException e) {
                abort();
            }
        }
    }

    void chat(String message) {
        if (!playing) {
            return;
        }
        try {
            ByteArrayOutputStream nbt = new ByteArrayOutputStream();
            DataOutputStream text = new DataOutputStream(nbt);
            text.writeByte(8);
            text.writeUTF(message.length() > 8000 ? message.substring(0, 8000) : message);
            Buf packet = new Buf();
            packet.data.write(nbt.toByteArray());
            packet.data.writeBoolean(false);
            send("play", "system_chat", packet);
        } catch (IOException e) {
            abort();
        }
    }

    private static String javaName(Player player) {
        String clean = player.getName().replaceAll("[^A-Za-z0-9_.\\-]", "_");
        return clean.length() > 16 ? clean.substring(0, 16) : clean;
    }

    private static byte angle(double degrees) {
        return (byte) (int) Math.floor(degrees * 256.0 / 360.0);
    }

    private void spawnForJava(Player player, Seen known, State state) throws IOException {
        Buf info = new Buf();
        info.data.writeByte(0x01 | 0x04 | 0x08 | 0x10);
        info.varInt(1);
        info.uuid(player.getUniqueId());
        info.string(javaName(player));
        info.varInt(0);
        info.varInt(0);
        info.data.writeBoolean(true);
        info.varInt(0);
        send("play", "player_info_update", info);

        Buf add = new Buf();
        add.varInt(known.id);
        add.uuid(player.getUniqueId());
        add.varInt(playerType);
        add.data.writeDouble(state.x);
        add.data.writeDouble(state.y);
        add.data.writeDouble(state.z);
        if (protocol >= LP_VELOCITY_SINCE) {
            add.data.writeByte(0);
        } else {
            add.data.writeShort(0);
            add.data.writeShort(0);
            add.data.writeShort(0);
        }
        add.data.writeByte(angle(state.pitch));
        add.data.writeByte(angle(state.yaw));
        add.data.writeByte(angle(state.yaw));
        add.varInt(0);
        send("play", "add_entity", add);
        known.moved(state);
        known.sync(state);
        known.flags = 0;
    }

    /**
     * Smooth movement with the 26.x packet formats (checked against the current MCProtocolLib sources):
     * move_entity_pos / move_entity_pos_rot = entity id, varint (onGround | stepCount << 1), 3 shorts (1/4096 block),
     * [yaw, pitch]; move_entity_rot = id, onGround, yaw, pitch; entity_position_sync = id, stepped=false, 3 doubles,
     * yaw, pitch, onGround. Big jumps and slow drift are corrected with entity_position_sync.
     */
    private void moveForJava(Seen known, State state) throws IOException {
        long dx = Seen.enc(state.x) - known.ex;
        long dy = Seen.enc(state.y) - known.ey;
        long dz = Seen.enc(state.z) - known.ez;
        byte yaw = angle(state.yaw);
        byte pitch = angle(state.pitch);
        boolean positionChanged = dx != 0 || dy != 0 || dz != 0;
        boolean rotationChanged = yaw != known.yawByte || pitch != known.pitchByte;
        boolean headChanged = yaw != known.yawByte;
        long now = System.currentTimeMillis();
        boolean far = Math.abs(dx) > 32000 || Math.abs(dy) > 32000 || Math.abs(dz) > 32000;

        if (far || (positionChanged && now - known.lastSync > 2000)) {
            known.lastSync = now;
            Buf position = new Buf();
            position.varInt(known.id);
            position.data.writeBoolean(false); // not stepped
            position.data.writeDouble(state.x);
            position.data.writeDouble(state.y);
            position.data.writeDouble(state.z);
            position.data.writeFloat((float) state.yaw);
            position.data.writeFloat((float) state.pitch);
            // Java 26.4 (protocol 779) added full-precision head yaw to this packet.
            // Protocol 778 must keep the older layout.
            if (protocol >= 779) {
                position.data.writeFloat((float) state.yaw);
            }
            position.data.writeBoolean(state.onGround);
            send("play", "entity_position_sync", position);
        } else if (positionChanged) {
            Buf move = new Buf();
            move.varInt(known.id);
            move.varInt(state.onGround ? 1 : 0); // stepCount = 0
            move.data.writeShort((int) dx);
            move.data.writeShort((int) dy);
            move.data.writeShort((int) dz);
            if (rotationChanged) {
                move.data.writeByte(yaw);
                move.data.writeByte(pitch);
            }
            send("play", rotationChanged ? "move_entity_pos_rot" : "move_entity_pos", move);
        } else if (rotationChanged) {
            Buf rotate = new Buf();
            rotate.varInt(known.id);
            rotate.data.writeBoolean(state.onGround);
            rotate.data.writeByte(yaw);
            rotate.data.writeByte(pitch);
            send("play", "move_entity_rot", rotate);
        }
        if (headChanged) {
            Buf head = new Buf();
            head.varInt(known.id);
            head.data.writeByte(yaw);
            send("play", "rotate_head", head);
        }
        known.sync(state);
    }

    /** Sneaking / sprinting of a Bedrock player, shown to this Java client through the shared entity flags. */
    private void flagsForJava(Seen known, State state) throws IOException {
        byte flags = (byte) ((state.sneaking ? 0x02 : 0) | (state.sprinting ? 0x08 : 0));
        if (flags == known.flags) {
            return;
        }
        known.flags = flags;
        Buf data = new Buf();
        data.varInt(known.id);
        data.data.writeByte(0);     // entity data index 0: shared flags
        data.varInt(0);             // serializer: byte
        data.data.writeByte(flags);
        data.data.writeByte(0xFF);  // end of list
        send("play", "set_entity_data", data);
    }

    private void despawnForJava(UUID id, Seen known) throws IOException {
        Buf remove = new Buf();
        remove.varInt(1);
        remove.varInt(known.id);
        send("play", "remove_entities", remove);

        Buf info = new Buf();
        info.varInt(1);
        info.uuid(id);
        send("play", "player_info_remove", info);
    }

    private void showGhost(Player viewer, Skin skin) {
        PlayerListPacket list = new PlayerListPacket();
        list.entries = new PlayerListPacket.Entry[]{new PlayerListPacket.Entry(uuid, ghostId, name, skin)};
        viewer.dataPacket(list);

        AddPlayerPacket add = new AddPlayerPacket();
        add.uuid = uuid;
        add.username = name;
        add.entityUniqueId = ghostId;
        add.entityRuntimeId = ghostId;
        add.x = (float) posX;
        add.y = (float) (posY + EYE_HEIGHT);
        add.z = (float) posZ;
        add.yaw = rotYaw;
        add.headYaw = rotYaw;
        add.pitch = rotPitch;
        add.item = Blocks.bedrockItem(hotbar[held]);
        add.metadata = new EntityMetadata()
                .putLong(Entity.DATA_FLAGS, flags())
                .putString(Entity.DATA_NAMETAG, name)
                .putByte(Entity.DATA_ALWAYS_SHOW_NAMETAG, 1)
                .putFloat(Entity.DATA_SCALE, 1f)
                .putFloat(Entity.DATA_BOUNDING_BOX_WIDTH, 0.6f)
                .putFloat(Entity.DATA_BOUNDING_BOX_HEIGHT, 1.8f);
        viewer.dataPacket(add);
        sendHands(viewer);
    }

    private void hideGhost(Player viewer) {
        RemoveEntityPacket remove = new RemoveEntityPacket();
        remove.eid = ghostId;
        viewer.dataPacket(remove);

        PlayerListPacket list = new PlayerListPacket();
        list.type = PlayerListPacket.TYPE_REMOVE;
        list.entries = new PlayerListPacket.Entry[]{new PlayerListPacket.Entry(uuid)};
        viewer.dataPacket(list);
    }

    private boolean ghostMoved() {
        double x = posX, y = posY, z = posZ;
        float yaw = rotYaw, pitch = rotPitch;
        boolean onGround = ground;
        if (Math.abs(x - sentX) < 0.001 && Math.abs(y - sentY) < 0.001 && Math.abs(z - sentZ) < 0.001
                && Math.abs(yaw - sentYaw) < 0.1f && Math.abs(pitch - sentPitch) < 0.1f && onGround == sentGround) {
            return false;
        }
        sentX = x;
        sentY = y;
        sentZ = z;
        sentYaw = yaw;
        sentPitch = pitch;
        sentGround = onGround;
        return true;
    }

    private void moveGhost() {
        MovePlayerPacket move = new MovePlayerPacket();
        move.eid = ghostId;
        move.x = (float) sentX;
        move.y = (float) (sentY + EYE_HEIGHT);
        move.z = (float) sentZ;
        move.yaw = sentYaw;
        move.headYaw = sentYaw;
        move.pitch = sentPitch;
        move.mode = MovePlayerPacket.MODE_NORMAL;
        move.onGround = sentGround;
        Server.broadcastPacket(viewers.values(), move);
    }

    private static final class Seen {
        final int id;
        double x = Double.NaN, y, z;
        double yaw, pitch;
        boolean onGround;
        int mainHand, offHand;
        // exact state the client holds (position in 1/4096 blocks, angles as bytes)
        long ex, ey, ez;
        byte yawByte, pitchByte, flags;
        long lastSync = System.currentTimeMillis();

        Seen(int id) {
            this.id = id;
        }

        static long enc(double value) {
            return Math.round(value * 4096.0);
        }

        void sync(State state) {
            ex = enc(state.x);
            ey = enc(state.y);
            ez = enc(state.z);
            yawByte = angle(state.yaw);
            pitchByte = angle(state.pitch);
        }

        boolean moved(State state) {
            if (Math.abs(state.x - x) < 0.001 && Math.abs(state.y - y) < 0.001
                    && Math.abs(state.z - z) < 0.001 && Math.abs(state.yaw - yaw) < 0.1
                    && Math.abs(state.pitch - pitch) < 0.1 && state.onGround == onGround) {
                return false;
            }
            x = state.x;
            y = state.y;
            z = state.z;
            yaw = state.yaw;
            pitch = state.pitch;
            onGround = state.onGround;
            return true;
        }
    }

    /** Runs a task on the main server thread and waits for its result. */
    private <T> T onMain(java.util.concurrent.Callable<T> task) throws IOException {
        try {
            return runOnMain(task);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Server thread task failed: " + e, e);
        }
    }

    private <T> T runOnMain(java.util.concurrent.Callable<T> task) throws Exception {
        if (server.isPrimaryThread()) {
            return task.call();
        }
        java.util.concurrent.CompletableFuture<T> result = new java.util.concurrent.CompletableFuture<>();
        server.getScheduler().scheduleTask(InternalPlugin.INSTANCE, () -> {
            try {
                result.complete(task.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result.get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void chunks(Level level, int centerX, int centerZ) throws IOException {
        Buf center = new Buf();
        center.varInt(centerX);
        center.varInt(centerZ);
        send("play", "set_chunk_cache_center", center);
        sent.removeIf(key -> Math.abs((int) (key >> 32) - centerX) > RADIUS
                || Math.abs((int) key.longValue() - centerZ) > RADIUS);
        onMain(() -> {
            for (int x = centerX - RADIUS; x <= centerX + RADIUS; x++) {
                for (int z = centerZ - RADIUS; z <= centerZ + RADIUS; z++) {
                    if (!level.isChunkLoaded(x, z)) {
                        level.loadChunk(x, z, true);
                    }
                }
            }
            return null;
        });
        for (int x = centerX - RADIUS; x <= centerX + RADIUS; x++) {
            for (int z = centerZ - RADIUS; z <= centerZ + RADIUS; z++) {
                if (sent.add(((long) x << 32) | (z & 0xFFFFFFFFL))) {
                    chunk(level, x, z);
                }
            }
        }
    }

    private void chunk(Level level, int chunkX, int chunkZ) throws IOException {
        if (!level.isChunkLoaded(chunkX, chunkZ)) {
            onMain(() -> level.loadChunk(chunkX, chunkZ, true));
        }
        int biome = registries.get("worldgen/biome").indexOf("minecraft:plains");
        Buf sections = new Buf();
        for (int section = -4; section < 20; section++) {
            int[] states = new int[4096];
            List<Integer> palette = new ArrayList<>();
            int filled = 0;
            for (int i = 0; i < 4096; i++) {
                int y = section * 16 + (i >> 8);
                int block = 0;
                if (y >= 0 && y < 256) {
                    int bx = chunkX * 16 + (i & 15), bz = chunkZ * 16 + ((i >> 4) & 15);
                    block = level.getBlockIdAt(bx, y, bz) << cn.nukkit.block.Block.DATA_BITS | level.getBlockDataAt(bx, y, bz);
                }
                int state = Blocks.javaState(block);
                if (state != 0) {
                    filled++;
                }
                int index = palette.indexOf(state);
                if (index < 0) {
                    index = palette.size();
                    palette.add(state);
                }
                states[i] = index;
            }
            sections.data.writeShort(filled);
            sections.data.writeShort(0);
            if (palette.size() == 1) {
                sections.data.writeByte(0);
                sections.varInt(palette.get(0));
            } else {
                int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
                boolean direct = bits > 8;
                if (direct) {
                    bits = 32 - Integer.numberOfLeadingZeros(Blocks.stateCount() - 1);
                }
                sections.data.writeByte(bits);
                if (!direct) {
                    sections.varInt(palette.size());
                    for (int state : palette) {
                        sections.varInt(state);
                    }
                }
                int perLong = 64 / bits;
                for (int i = 0; i < 4096; i += perLong) {
                    long packed = 0;
                    for (int j = 0; j < perLong && i + j < 4096; j++) {
                        packed |= (long) (direct ? palette.get(states[i + j]) : states[i + j]) << (j * bits);
                    }
                    sections.data.writeLong(packed);
                }
            }
            sections.data.writeByte(0);
            sections.varInt(biome);
        }

        Buf packet = new Buf();
        packet.data.writeInt(chunkX);
        packet.data.writeInt(chunkZ);
        packet.varInt(0);
        packet.varInt(sections.bytes().length);
        packet.data.write(sections.bytes());
        packet.varInt(0);
        BitSet full = new BitSet();
        full.set(0, 26);
        byte[] mask = full.toByteArray();
        byte[] light = new byte[2048];
        Arrays.fill(light, (byte) 0xFF);
        packet.byteArray(mask);
        packet.byteArray(new byte[0]);
        packet.byteArray(new byte[0]);
        packet.byteArray(mask);
        packet.varInt(26);
        for (int i = 0; i < 26; i++) {
            packet.byteArray(light);
        }
        packet.varInt(0);
        send("play", "level_chunk_with_light", packet);
    }

    private DataInputStream await(String state, String name) throws IOException {
        int wanted = id(state, "serverbound", name);
        for (int i = 0; i < 200; i++) {
            DataInputStream data = new DataInputStream(new ByteArrayInputStream(Packet.readFrame(in, 1 << 17)));
            if (Packet.readVarInt(data) == wanted) {
                return data;
            }
        }
        throw new IOException("Client did not send " + name);
    }

    private int id(String state, String direction, String name) {
        return number(map(map(map(packets.get(state)).get(direction)).get("minecraft:" + name)).get("protocol_id"));
    }

    private int optionalId(String state, String direction, String name) {
        Object entry = map(map(packets.get(state)).get(direction)).get("minecraft:" + name);
        return entry == null ? -1 : number(map(entry).get("protocol_id"));
    }

    private void send(String state, String name, Buf body) throws IOException {
        Packet.writeFrame(out, id(state, "clientbound", name), body.bytes());
    }

    private static void list(File folder, String prefix, List<String> result) {
        File[] files = folder.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                list(file, prefix + file.getName() + "/", result);
            } else if (file.getName().endsWith(".json")) {
                result.add("minecraft:" + prefix + file.getName().substring(0, file.getName().length() - 5));
            }
        }
    }

    private Map<String, Object> json(String path) throws IOException {
        return json(new File(folder, path));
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

    private static int number(Object value) {
        return ((Number) value).intValue();
    }

    private static final class Buf {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream data = new DataOutputStream(bytes);

        void varInt(int value) throws IOException {
            Packet.writeVarInt(data, value);
        }

        void string(String value) throws IOException {
            Packet.writeString(data, value);
        }

        void uuid(UUID value) throws IOException {
            data.writeLong(value.getMostSignificantBits());
            data.writeLong(value.getLeastSignificantBits());
        }

        void byteArray(byte[] value) throws IOException {
            varInt(value.length);
            data.write(value);
        }

        byte[] bytes() {
            return bytes.toByteArray();
        }
    }
}
