package cn.nukkit.network.java;

import cn.nukkit.Server;
import cn.nukkit.event.HandlerList;
import cn.nukkit.plugin.InternalPlugin;
import cn.nukkit.scheduler.Task;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class Bridge {

    private final Server server;
    private ServerSocket socket;
    private ExecutorService workers;
    private ExecutorService sender;
    private Task ticker;
    private Events events;
    private final Sync sync;

    public Bridge(Server server) {
        this.server = server;
        this.sync = Sync.of(server);
    }

    void chat(String message) {
        if (!Sync.isOwnMessage()) {
            sync.chat(message);
        }
    }

    public synchronized void start() {
        if (socket != null) {
            return;
        }
        Config config = Config.load(server);
        if (!config.enabled) {
            return;
        }
        try {
            InetAddress address = InetAddress.getByName(config.bindAddress);
            socket = new ServerSocket(config.port, 50, address);
        } catch (IOException e) {
            server.getLogger().error("[Java] Failed to bind " + config.bindAddress + ":" + config.port + ": " + e.getMessage());
            return;
        }
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "Java-connection");
            thread.setDaemon(true);
            return thread;
        };
        workers = new ThreadPoolExecutor(0, config.maxConnections, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), factory);

        ExecutorService output = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "Java-sync");
            thread.setDaemon(true);
            return thread;
        });
        sender = output;
        ticker = new Task() {
            @Override
            public void onRun(int currentTick) {
                sync.tick(output);
            }
        };
        server.getScheduler().scheduleRepeatingTask(ticker, 1);

        Blocks.load(server);
        Sync.askAnyJoin = config.askAnyJoin;
        DefaultSkin.init(new java.io.File(server.getDataPath(), "java-data"), config.clientJar, config.downloadSkins, config.skinVersion, server);
        events = new Events(sync, config.askAnyJoin);
        server.getPluginManager().registerEvents(events, InternalPlugin.INSTANCE);

        ServerSocket listening = socket;
        ExecutorService pool = workers;
        Thread acceptor = new Thread(() -> accept(listening, pool, config), "Java-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        server.getLogger().info("[Java] Java Edition port " + Connection.VERSION + " opened on "
                + config.bindAddress + ":" + config.port + " (join=" + config.javaPlayersCanJoin + ")");
    }

    private void accept(ServerSocket listening, ExecutorService pool, Config config) {
        while (!listening.isClosed()) {
            Socket client = null;
            try {
                client = listening.accept();
                pool.execute(new Connection(server, config, client));
            } catch (IOException | RejectedExecutionException e) {
                if (client != null) {
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    public synchronized void stop() {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        sync.closeAll();
        if (events != null) {
            HandlerList.unregisterAll(events);
            events = null;
        }
        if (ticker != null) {
            ticker.cancel();
        }
        if (sender != null) {
            sender.shutdownNow();
        }
        if (workers != null) {
            workers.shutdownNow();
        }
        socket = null;
        workers = null;
        ticker = null;
        sender = null;
    }
}
