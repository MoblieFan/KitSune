package cn.nukkit.network.java;

import cn.nukkit.Server;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

final class Config {

    final boolean enabled;
    final String bindAddress;
    final int port;
    final boolean javaPlayersCanJoin;
    final String joinDisabledMessage;
    final int maxConnections;
    final int defaultGamemode;
    final boolean askAnyJoin;
    final String clientJar;
    final boolean downloadSkins;
    final String skinVersion;

    private Config(boolean enabled, String bindAddress, int port, boolean javaPlayersCanJoin,
                   String joinDisabledMessage, int maxConnections, int defaultGamemode,
                   boolean askAnyJoin, String clientJar, boolean downloadSkins, String skinVersion) {
        this.enabled = enabled;
        this.bindAddress = bindAddress;
        this.port = port;
        this.javaPlayersCanJoin = javaPlayersCanJoin;
        this.joinDisabledMessage = joinDisabledMessage;
        this.maxConnections = maxConnections;
        this.defaultGamemode = defaultGamemode;
        this.askAnyJoin = askAnyJoin;
        this.clientJar = clientJar;
        this.downloadSkins = downloadSkins;
        this.skinVersion = skinVersion;
    }

    static Config load(Server server) {
        File file = new File(server.getDataPath(), PacketLocal.CONFIG_FILE);
        cn.nukkit.utils.Config yaml = new cn.nukkit.utils.Config(file, cn.nukkit.utils.Config.YAML);

        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("java-bridge.enabled", server.getPropertyBoolean("java-server", false));
        defaults.put("java-bridge.bind-address", "0.0.0.0");
        defaults.put("java-bridge.port", server.getPropertyInt("java-server-port", 25565));
        defaults.put("java-bridge.java-players-can-join", false);
        defaults.put("java-bridge.join-disabled-message", "Java Edition login is currently disabled.");
        defaults.put("java-bridge.max-connections", 64);

        defaults.put("java-bridge.default-gamemode", 2); // 0 survival, 1 creative, 2 adventure, 3 spectator
        defaults.put("java-bridge.ask-any-join", true); // true: show "joined/left the game" messages, false: hide them
        defaults.put("java-bridge.download-default-skins", true); // like Geyser: download the Java client once and use its default skins
        defaults.put("java-bridge.skin-version", "26.4.1");
        defaults.put("java-bridge.client-jar", ""); // or a path to a Java client jar you already have

        boolean changed = false;
        for (Map.Entry<String, Object> entry : defaults.entrySet()) {
            if (!yaml.exists(entry.getKey())) {
                yaml.set(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        if (changed) {
            yaml.save();
        }

        return new Config(
                yaml.getBoolean("java-bridge.enabled", false),
                yaml.getString("java-bridge.bind-address", "0.0.0.0"),
                yaml.getInt("java-bridge.port", 25565),
                yaml.getBoolean("java-bridge.java-players-can-join", false),
                yaml.getString("java-bridge.join-disabled-message", "Java Edition login is currently disabled."),
                Math.max(1, yaml.getInt("java-bridge.max-connections", 64)),
                Math.max(0, Math.min(3, yaml.getInt(yaml.exists("java-bridge.defaultgamemode")
                        ? "java-bridge.defaultgamemode" : "java-bridge.default-gamemode", 2))),
                yaml.getBoolean("java-bridge.ask-any-join", true),
                yaml.getString("java-bridge.client-jar", ""),
                yaml.getBoolean("java-bridge.download-default-skins", true),
                yaml.getString("java-bridge.skin-version", "26.4.1"));
    }
}
