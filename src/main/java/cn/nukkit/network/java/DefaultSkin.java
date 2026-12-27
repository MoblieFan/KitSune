package cn.nukkit.network.java;

import cn.nukkit.entity.data.Skin;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

/**
 * Built-in Steve / Alex style skins for Java players, so Bedrock clients always get a valid skin.
 * Like in Java Edition, the model (Steve = wide arms, Alex = slim arms) is picked by the UUID.
 */
public final class DefaultSkin {

    private static volatile Skin steve;
    private static volatile Skin alex;

    private DefaultSkin() {
    }

    /** Default skin (Steve). Used as a safety net for any skin that is missing. */
    public static Skin get() {
        return steve();
    }

    // Same list and order as GeyserMC (ProvidedSkins): 9 slim characters, then the same 9 wide ones.
    private static final String[] NAMES = {"alex", "ari", "efe", "kai", "makena", "noor", "steve", "sunny", "zuri"};
    private static final ConcurrentHashMap<Integer, Skin> LOADED = new ConcurrentHashMap<>();
    private static volatile File skinFolder;

    /**
     * Like Geyser, take the official default skins from the Java client jar. They are copied once into
     * java-data/default-skins/{wide,slim}/ (you can also put the 18 PNG files there by hand).
     */
    public static void init(File javaData, String clientJar, boolean download, String version, cn.nukkit.Server server) {
        skinFolder = new File(javaData, "default-skins");
        LOADED.clear();
        if (clientJar == null || clientJar.isBlank()) {
            if (download && !hasAllSkins()) {
                downloadClientJar(version, server);
            }
            return;
        }
        File jar = new File(clientJar);
        if (!jar.isFile()) {
            server.getLogger().warning("[Java] client-jar not found: " + clientJar);
            return;
        }
        extract(jar, server);
    }

    private static void extract(File jar, cn.nukkit.Server server) {
        try (ZipFile zip = new ZipFile(jar)) {
            int copied = 0;
            for (String variant : new String[]{"slim", "wide"}) {
                for (String name : NAMES) {
                    File target = new File(skinFolder, variant + "/" + name + ".png");
                    if (target.isFile()) {
                        continue;
                    }
                    ZipEntry entry = zip.getEntry("assets/minecraft/textures/entity/player/" + variant + "/" + name + ".png");
                    if (entry == null) {
                        continue;
                    }
                    target.getParentFile().mkdirs();
                    try (InputStream in = zip.getInputStream(entry)) {
                        Files.copy(in, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        copied++;
                    }
                }
            }
            if (copied > 0) {
                server.getLogger().info("[Java] Extracted " + copied + " default skins from " + jar.getName());
            }
        } catch (IOException e) {
            server.getLogger().warning("[Java] Could not read default skins from client jar: " + e);
        }
    }

    public static Skin get(UUID uuid) {
        if (uuid == null) {
            return steve();
        }
        int index = Math.floorMod(uuid.hashCode(), NAMES.length * 2);
        Skin loaded = LOADED.get(index);
        if (loaded == null) {
            loaded = fromFile(index);
            if (loaded != null) {
                LOADED.put(index, loaded);
            }
        }
        if (loaded != null) {
            return loaded;
        }
        return index < NAMES.length ? alex() : steve(); // fallback: drawn skins (slim = Alex style)
    }

    private static boolean hasAllSkins() {
        for (String variant : new String[]{"slim", "wide"}) {
            for (String name : NAMES) {
                if (!new File(skinFolder, variant + "/" + name + ".png").isFile()) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Same idea as Geyser's AssetUtils: fetch the official client jar from Mojang once and take the skins out of it. */
    @SuppressWarnings("unchecked")
    private static void downloadClientJar(String version, cn.nukkit.Server server) {
        Thread worker = new Thread(() -> {
            java.nio.file.Path tmp = null;
            try {
                java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                        .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                        .connectTimeout(java.time.Duration.ofSeconds(15)).build();
                com.google.gson.Gson gson = new com.google.gson.Gson();
                java.util.Map<String, Object> manifest = fetchJson(http, gson,
                        "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json");
                String wanted = version == null || version.isBlank()
                        ? String.valueOf(((java.util.Map<String, Object>) manifest.get("latest")).get("release")) : version;
                String versionUrl = null;
                for (Object item : (java.util.List<Object>) manifest.get("versions")) {
                    java.util.Map<String, Object> entry = (java.util.Map<String, Object>) item;
                    if (wanted.equals(entry.get("id"))) {
                        versionUrl = String.valueOf(entry.get("url"));
                        break;
                    }
                }
                if (versionUrl == null) {
                    server.getLogger().warning("[Java] Default skins: Minecraft version " + wanted + " not found at Mojang");
                    return;
                }
                java.util.Map<String, Object> versionJson = fetchJson(http, gson, versionUrl);
                java.util.Map<String, Object> downloads = (java.util.Map<String, Object>) versionJson.get("downloads");
                String jarUrl = String.valueOf(((java.util.Map<String, Object>) downloads.get("client")).get("url"));

                server.getLogger().info("[Java] Downloading the Java " + wanted + " client once to get its default skins...");
                tmp = Files.createTempFile("java-bridge-client", ".jar");
                java.net.http.HttpResponse<InputStream> response = http.send(
                        java.net.http.HttpRequest.newBuilder(java.net.URI.create(jarUrl)).build(),
                        java.net.http.HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = response.body()) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                }
                extract(tmp.toFile(), server);
                LOADED.clear();
            } catch (Throwable t) {
                server.getLogger().warning("[Java] Could not download the default skins (drawn skins are used instead): " + t);
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                    }
                }
            }
        }, "Java-skins");
        worker.setDaemon(true);
        worker.start();
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> fetchJson(java.net.http.HttpClient http, com.google.gson.Gson gson, String url)
            throws IOException, InterruptedException {
        java.net.http.HttpResponse<InputStream> response = http.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        try (java.io.Reader reader = new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8)) {
            return gson.fromJson(reader, java.util.Map.class);
        }
    }

    private static Skin fromFile(int index) {
        File folder = skinFolder;
        if (folder == null) {
            return null;
        }
        boolean slim = index < NAMES.length;
        String name = NAMES[index % NAMES.length];
        File file = new File(folder, (slim ? "slim/" : "wide/") + name + ".png");
        if (!file.isFile()) {
            return null;
        }
        try {
            BufferedImage image = ImageIO.read(file);
            if (image == null || image.getWidth() != 64 || image.getHeight() != 64) {
                return null;
            }
            Skin skin = new Skin();
            skin.setSkinData(image);
            skin.setGeometryData(geometry(slim));
            skin.setSkinResourcePatch(slim ? Skin.GEOMETRY_CUSTOM_SLIM : Skin.GEOMETRY_CUSTOM);
            skin.generateSkinId("java-bridge-" + (slim ? "slim-" : "wide-") + name);
            skin.setTrusted(true);
            return skin;
        } catch (IOException e) {
            return null;
        }
    }

    private static Skin steve() {
        Skin current = steve;
        if (current == null) {
            synchronized (DefaultSkin.class) {
                if (steve == null) {
                    steve = create(false);
                }
                current = steve;
            }
        }
        return current;
    }

    private static Skin alex() {
        Skin current = alex;
        if (current == null) {
            synchronized (DefaultSkin.class) {
                if (alex == null) {
                    alex = create(true);
                }
                current = alex;
            }
        }
        return current;
    }

    private static String geometry(boolean slim) {
        int arm = slim ? 3 : 4;
        return "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
                + "{\"identifier\":\"geometry.humanoid.custom" + (slim ? "Slim" : "") + "\",\"texture_width\":64,\"texture_height\":64,"
                + "\"visible_bounds_width\":2,\"visible_bounds_height\":2,\"visible_bounds_offset\":[0,1,0]},\"bones\":["
                + "{\"name\":\"root\",\"pivot\":[0,0,0]},"
                + "{\"name\":\"waist\",\"parent\":\"root\",\"pivot\":[0,12,0]},"
                + "{\"name\":\"body\",\"parent\":\"waist\",\"pivot\":[0,24,0],\"cubes\":[{\"origin\":[-4,12,-2],\"size\":[8,12,4],\"uv\":[16,16]}]},"
                + "{\"name\":\"head\",\"parent\":\"body\",\"pivot\":[0,24,0],\"cubes\":[{\"origin\":[-4,24,-4],\"size\":[8,8,8],\"uv\":[0,0]}]},"
                + "{\"name\":\"hat\",\"parent\":\"head\",\"pivot\":[0,24,0],\"cubes\":[{\"origin\":[-4,24,-4],\"size\":[8,8,8],\"uv\":[32,0],\"inflate\":0.5}]},"
                + "{\"name\":\"rightArm\",\"parent\":\"body\",\"pivot\":[-5,22,0],\"cubes\":[{\"origin\":[" + (-4 - arm) + ",12,-2],\"size\":[" + arm + ",12,4],\"uv\":[40,16]}]},"
                + "{\"name\":\"leftArm\",\"parent\":\"body\",\"pivot\":[5,22,0],\"cubes\":[{\"origin\":[4,12,-2],\"size\":[" + arm + ",12,4],\"uv\":[32,48]}]},"
                + "{\"name\":\"rightLeg\",\"parent\":\"root\",\"pivot\":[-1.9,12,0],\"cubes\":[{\"origin\":[-3.9,0,-2],\"size\":[4,12,4],\"uv\":[0,16]}]},"
                + "{\"name\":\"leftLeg\",\"parent\":\"root\",\"pivot\":[1.9,12,0],\"cubes\":[{\"origin\":[-0.1,0,-2],\"size\":[4,12,4],\"uv\":[16,48]}]},"
                + "{\"name\":\"jacket\",\"parent\":\"body\",\"pivot\":[0,24,0],\"cubes\":[{\"origin\":[-4,12,-2],\"size\":[8,12,4],\"uv\":[16,32],\"inflate\":0.25}]},"
                + "{\"name\":\"rightSleeve\",\"parent\":\"rightArm\",\"pivot\":[-5,22,0],\"cubes\":[{\"origin\":[" + (-4 - arm) + ",12,-2],\"size\":[" + arm + ",12,4],\"uv\":[40,32],\"inflate\":0.25}]},"
                + "{\"name\":\"leftSleeve\",\"parent\":\"leftArm\",\"pivot\":[5,22,0],\"cubes\":[{\"origin\":[4,12,-2],\"size\":[" + arm + ",12,4],\"uv\":[48,48],\"inflate\":0.25}]},"
                + "{\"name\":\"rightPants\",\"parent\":\"rightLeg\",\"pivot\":[-1.9,12,0],\"cubes\":[{\"origin\":[-3.9,0,-2],\"size\":[4,12,4],\"uv\":[0,32],\"inflate\":0.25}]},"
                + "{\"name\":\"leftPants\",\"parent\":\"leftLeg\",\"pivot\":[1.9,12,0],\"cubes\":[{\"origin\":[-0.1,0,-2],\"size\":[4,12,4],\"uv\":[0,48],\"inflate\":0.25}]}"
                + "]}]}";
    }

    private static Skin create(boolean slim) {
        Color skinTone = slim ? new Color(0xE0AC8A) : new Color(0xC6926F);
        Color hair = slim ? new Color(0xB5651D) : new Color(0x4A3320);
        Color shirt = slim ? new Color(0x4CAF50) : new Color(0x00A8A8);
        Color pants = slim ? new Color(0x5C4033) : new Color(0x3B3F9C);
        Color shoes = slim ? new Color(0x2E2E2E) : new Color(0x6B6B6B);
        int arm = slim ? 3 : 4;

        BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();

        // head (0,0) 8x8x8: top, bottom, right, front, left, back
        fill(g, hair, 8, 0, 8, 8);
        fill(g, skinTone, 16, 0, 8, 8);
        fill(g, skinTone, 0, 8, 8, 8);
        fill(g, hair, 0, 8, 8, 3);
        fill(g, skinTone, 8, 8, 8, 8);
        fill(g, hair, 8, 8, 8, 2);
        fill(g, skinTone, 16, 8, 8, 8);
        fill(g, hair, 16, 8, 8, 3);
        fill(g, hair, 24, 8, 8, 8);
        fill(g, Color.WHITE, 9, 12, 2, 1);
        fill(g, Color.WHITE, 13, 12, 2, 1);
        fill(g, new Color(0x3F3FBF), 10, 12, 1, 1);
        fill(g, new Color(0x3F3FBF), 13, 12, 1, 1);
        fill(g, new Color(0x7A4A3A), 10, 14, 4, 1);

        // body (16,16) 8x12x4
        fill(g, shirt, 20, 16, 16, 4);
        fill(g, shirt, 16, 20, 24, 12);

        limb(g, 40, 16, arm, shirt, skinTone, 4); // right arm
        limb(g, 32, 48, arm, shirt, skinTone, 4); // left arm
        limb(g, 0, 16, 4, pants, shoes, 2);       // right leg
        limb(g, 16, 48, 4, pants, shoes, 2);      // left leg
        g.dispose();

        Skin result = new Skin();
        result.setSkinData(image);
        result.setGeometryData(geometry(slim));
        result.setSkinResourcePatch(slim ? Skin.GEOMETRY_CUSTOM_SLIM : Skin.GEOMETRY_CUSTOM);
        result.generateSkinId(slim ? "java-bridge-alex" : "java-bridge-steve");
        result.setTrusted(true);
        return result;
    }

    /** One limb: top/bottom caps (4 high) and four sides (12 high), the lowest rows use the lower colour. */
    private static void limb(Graphics2D g, int u, int v, int w, Color upper, Color lower, int lowerRows) {
        fill(g, upper, u + 4, v, w, 4);
        fill(g, lower, u + 4 + w, v, w, 4);
        int sidesWidth = 4 + w + 4 + w;
        fill(g, upper, u, v + 4, sidesWidth, 12);
        fill(g, lower, u, v + 16 - lowerRows, sidesWidth, lowerRows);
    }

    private static void fill(Graphics2D g, Color color, int x, int y, int w, int h) {
        g.setColor(color);
        g.fillRect(x, y, w, h);
    }
}
