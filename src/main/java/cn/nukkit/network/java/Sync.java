package cn.nukkit.network.java;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.level.Level;
import cn.nukkit.math.Vector3;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

final class Sync {

    private static final ThreadLocal<Boolean> OWN_MESSAGE = new ThreadLocal<>();
    private static final AtomicLong GHOST_IDS = new AtomicLong(9_000_000_000L);
    private static Sync instance;
    static volatile boolean askAnyJoin = true;

    private final Server server;
    private final List<Connection> sessions = new CopyOnWriteArrayList<>();

    private Map<UUID, String> online;
    private final Set<Vector3> dirty = new HashSet<>();
    private volatile Executor sender;

    private Sync(Server server) {
        this.server = server;
    }

    static synchronized Sync of(Server server) {
        if (instance == null || instance.server != server) {
            instance = new Sync(server);
        }
        return instance;
    }

    static long nextGhostId() {
        return GHOST_IDS.getAndIncrement();
    }

    static boolean isOwnMessage() {
        return Boolean.TRUE.equals(OWN_MESSAGE.get());
    }

    static void ownMessage(boolean value) {
        if (value) {
            OWN_MESSAGE.set(Boolean.TRUE);
        } else {
            OWN_MESSAGE.remove();
        }
    }

    void add(Connection connection) {
        sessions.add(connection);
    }

    void remove(Connection connection) {
        sessions.remove(connection);
    }

    int count() {
        return sessions.size();
    }

    boolean has(String name) {
        for (Connection connection : sessions) {
            if (connection.isNamed(name)) {
                return true;
            }
        }
        return false;
    }

    /** True when a Bedrock or Java player with this name is already on the server. */
    boolean isNameTaken(String name) {
        for (Player player : server.getOnlinePlayers().values()) {
            if (name.equalsIgnoreCase(player.getName())) {
                return true;
            }
        }
        return has(name);
    }

    void closeAll() {
        for (Connection connection : sessions) {
            connection.abort();
        }
    }

    void changed(int x, int y, int z, Level level) {
        if (!sessions.isEmpty() && level == server.getDefaultLevel()) {
            dirty.add(new Vector3(x, y, z));
        }
    }

    void update(int x, int y, int z) {
        Executor output = sender;
        if (output != null) {
            Level level = server.getDefaultLevel();
            int id = level.getBlockIdAt(x, y, z) << Block.DATA_BITS | level.getBlockDataAt(x, y, z);
            output.execute(() -> {
                for (Connection connection : sessions) {
                    connection.block(x, y, z, id);
                }
            });
        }
    }

    void later(Runnable task) {
        Executor output = sender;
        if (output != null) {
            output.execute(task);
        }
    }

    void swing(Player player) {
        later(() -> {
            for (Connection connection : sessions) {
                connection.swingForJava(player);
            }
        });
    }

    void attacked(Player attacker, long entityId) {
        for (Connection connection : sessions) {
            if (connection.isGhost(entityId)) {
                connection.hurtBy(attacker);
            }
        }
    }

    void chat(String message) {
        for (Connection connection : sessions) {
            connection.chat(message);
        }
    }

    void tick(Executor sender) {
        this.sender = sender;
        try {
            if (sessions.isEmpty()) {
                online = null;
                return;
            }
            announceBedrock(sender);
            for (Vector3 pos : dirty) {
                update(pos.getFloorX(), pos.getFloorY(), pos.getFloorZ());
            }
            dirty.clear();
            for (Connection connection : sessions) {
                sender.execute(connection::regenerate);
            }
            Level main = server.getDefaultLevel();
            Map<UUID, Player> visible = new HashMap<>();
            Map<UUID, State> states = new HashMap<>();
            for (Player player : server.getOnlinePlayers().values()) {
                if (player.isOnline() && player.spawned && player.getLevel() == main && player.getUniqueId() != null) {
                    visible.put(player.getUniqueId(), player);
                    states.put(player.getUniqueId(), new State(player));
                }
            }
            sender.execute(() -> send(visible, states));
        } catch (Throwable t) {
            server.getLogger().error("[Java] Player sync failed: " + t);
        }
    }

    private void announceBedrock(Executor sender) {
        Map<UUID, String> current = new HashMap<>();
        for (Player player : server.getOnlinePlayers().values()) {
            UUID id = player.getUniqueId();
            if (id != null && (player.spawned || online != null && online.containsKey(id))) {
                current.put(id, player.getName());
            }
        }
        if (online != null && askAnyJoin) {
            for (Map.Entry<UUID, String> entry : current.entrySet()) {
                if (!online.containsKey(entry.getKey())) {
                    String message = "\u00a7e" + entry.getValue() + " joined the game";
                    sender.execute(() -> chat(message));
                }
            }
            for (Map.Entry<UUID, String> entry : online.entrySet()) {
                if (!current.containsKey(entry.getKey())) {
                    String message = "\u00a7e" + entry.getValue() + " left the game";
                    sender.execute(() -> chat(message));
                }
            }
        }
        online = current;
    }

    private void send(Map<UUID, Player> visible, Map<UUID, State> states) {
        try {
            for (Connection connection : sessions) {
                connection.sync(visible, states);
            }
        } catch (Throwable t) {
            server.getLogger().error("[Java] Player sync failed: " + t);
        }
    }
}
