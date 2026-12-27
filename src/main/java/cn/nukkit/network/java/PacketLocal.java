package cn.nukkit.network.java;

import cn.nukkit.Server;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

public final class PacketLocal {

    public static final String CONFIG_FILE = "kitsune.yml";
    public static final int PROTOCOL = Connection.PROTOCOL;
    public static final String VERSION = Connection.VERSION;

    private static volatile Bridge bridge;

    private PacketLocal() {
    }

    public static synchronized Bridge bridge(Server server) {
        if (bridge == null) {
            ensureConfig(server);
            bridge = new Bridge(server);
        }
        return bridge;
    }

    public static synchronized void start(Server server) {
        bridge(server).start();
    }

    public static void startWhenReady() {
        Thread waiter = new Thread(() -> {
            try {
                Server server = Server.getInstance();
                while (server == null || server.getTick() <= 0) {
                    Thread.sleep(200);
                    server = Server.getInstance();
                }
                if (server.isRunning()) {
                    start(server);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "Java-start");
        waiter.setDaemon(true);
        waiter.start();
    }

    public static synchronized void stop() {
        if (bridge != null) {
            bridge.stop();
            bridge = null;
        }
    }

    @Deprecated
    public static void broadcastChat(String message) {
        // no longer needed: Bedrock chat is forwarded by Events. Kept so old Server.java hooks still compile
        // (and so they cannot cause duplicate messages).
    }

    public static Config config(Server server) {
        ensureConfig(server);
        return Config.load(server);
    }

    public static Runnable connection(Server server, Config config, java.net.Socket socket) {
        return new Connection(server, config, socket);
    }

    public static File ensureConfig(Server server) {
        File target = new File(server.getDataPath(), CONFIG_FILE);
        if (target.exists()) {
            return target;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (InputStream resource = PacketLocal.class.getResourceAsStream("/" + CONFIG_FILE)) {
            if (resource != null) {
                Files.copy(resource, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } else {
                Config.load(server);
            }
        } catch (IOException e) {
            server.getLogger().error("[Java] Failed to create " + CONFIG_FILE + ": " + e.getMessage());
        }
        return target;
    }

    public static int readVarInt(InputStream in) throws IOException {
        return Packet.readVarInt(in);
    }

    public static void writeVarInt(OutputStream out, int value) throws IOException {
        Packet.writeVarInt(out, value);
    }

    public static String readString(DataInputStream in, int maxChars) throws IOException {
        return Packet.readString(in, maxChars);
    }

    public static void writeString(OutputStream out, String value) throws IOException {
        Packet.writeString(out, value);
    }

    public static byte[] readFrame(DataInputStream in, int maxLength) throws IOException {
        return Packet.readFrame(in, maxLength);
    }

    public static void writeFrame(OutputStream out, int id, byte[] body) throws IOException {
        Packet.writeFrame(out, id, body);
    }

    public static String json(String text) {
        return Packet.json(text);
    }
}
