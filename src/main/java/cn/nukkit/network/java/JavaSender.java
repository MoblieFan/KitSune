package cn.nukkit.network.java;

import cn.nukkit.Server;
import cn.nukkit.command.CommandSender;
import cn.nukkit.lang.CommandOutputContainer;
import cn.nukkit.lang.TextContainer;
import cn.nukkit.lang.TranslationContainer;
import cn.nukkit.permission.PermissibleBase;
import cn.nukkit.permission.Permission;
import cn.nukkit.permission.PermissionAttachment;
import cn.nukkit.permission.PermissionAttachmentInfo;
import cn.nukkit.plugin.Plugin;

import java.util.Map;

/** Lets a Java Edition player run server commands exactly like a Bedrock player (op status and permissions apply). */
final class JavaSender implements CommandSender {

    private final Server server;
    private final Connection connection;
    private final String name;
    private final PermissibleBase perm;

    JavaSender(Server server, Connection connection, String name) {
        this.server = server;
        this.connection = connection;
        this.name = name;
        this.perm = new PermissibleBase(this);
    }

    @Override
    public boolean isPermissionSet(String name) {
        return perm.isPermissionSet(name);
    }

    @Override
    public boolean isPermissionSet(Permission permission) {
        return perm.isPermissionSet(permission);
    }

    @Override
    public boolean hasPermission(String name) {
        return perm.hasPermission(name);
    }

    @Override
    public boolean hasPermission(Permission permission) {
        return perm.hasPermission(permission);
    }

    @Override
    public PermissionAttachment addAttachment(Plugin plugin) {
        return perm.addAttachment(plugin);
    }

    @Override
    public PermissionAttachment addAttachment(Plugin plugin, String name) {
        return perm.addAttachment(plugin, name);
    }

    @Override
    public PermissionAttachment addAttachment(Plugin plugin, String name, Boolean value) {
        return perm.addAttachment(plugin, name, value);
    }

    @Override
    public void removeAttachment(PermissionAttachment attachment) {
        perm.removeAttachment(attachment);
    }

    @Override
    public void recalculatePermissions() {
        perm.recalculatePermissions();
    }

    @Override
    public Map<String, PermissionAttachmentInfo> getEffectivePermissions() {
        return perm.getEffectivePermissions();
    }

    @Override
    public boolean isPlayer() {
        return false;
    }

    @Override
    public Server getServer() {
        return server;
    }

    @Override
    public void sendMessage(String message) {
        connection.chat(server.getLanguage().translateString(message));
    }

    @Override
    public void sendMessage(TextContainer message) {
        sendMessage(server.getLanguage().translate(message));
    }

    @Override
    public void sendCommandOutput(CommandOutputContainer container) {
        for (var message : container.getMessages()) {
            sendMessage(server.getLanguage().translate(new TranslationContainer(message.getMessageId(), message.getParameters())));
        }
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isOp() {
        return server.isOp(name.toLowerCase());
    }

    @Override
    public void setOp(boolean value) {
        if (value) {
            server.addOp(name);
        } else {
            server.removeOp(name);
        }
    }
}
