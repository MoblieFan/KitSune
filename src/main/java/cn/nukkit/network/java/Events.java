package cn.nukkit.network.java;

import cn.nukkit.event.EventHandler;
import cn.nukkit.event.EventPriority;
import cn.nukkit.event.Listener;
import cn.nukkit.block.Block;
import cn.nukkit.event.block.BlockBreakEvent;
import cn.nukkit.event.block.BlockBurnEvent;
import cn.nukkit.event.block.BlockFromToEvent;
import cn.nukkit.event.block.LeavesDecayEvent;
import cn.nukkit.event.entity.EntityExplodeEvent;
import cn.nukkit.event.player.PlayerBucketEmptyEvent;
import cn.nukkit.event.player.PlayerBucketFillEvent;
import cn.nukkit.event.player.PlayerInteractEvent;
import cn.nukkit.event.block.BlockPlaceEvent;
import cn.nukkit.event.player.PlayerAnimationEvent;
import cn.nukkit.event.player.PlayerChatEvent;
import cn.nukkit.event.player.PlayerJoinEvent;
import cn.nukkit.event.player.PlayerPreLoginEvent;
import cn.nukkit.event.player.PlayerQuitEvent;
import cn.nukkit.event.server.DataPacketReceiveEvent;
import cn.nukkit.network.protocol.AnimatePacket;
import cn.nukkit.network.protocol.InventoryTransactionPacket;
import cn.nukkit.inventory.transaction.data.UseItemOnEntityData;

public final class Events implements Listener {

    private final Sync sync;
    private final boolean askAnyJoin;

    Events(Sync sync, boolean askAnyJoin) {
        this.sync = sync;
        this.askAnyJoin = askAnyJoin;
    }

    /** A Bedrock player may not join under the name of an online Java player (same rule as for Java players). */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPreLogin(PlayerPreLoginEvent event) {
        String name = event.getPlayer().getName();
        if (name != null && sync.has(name)) {
            event.setKickMessage("A player named " + name + " is already on the server");
            event.setCancelled();
        }
    }

    /** Bedrock chat is shown to Java players. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(PlayerChatEvent event) {
        sync.chat("<" + event.getPlayer().getDisplayName() + "> " + event.getMessage());
    }

    /** ask-any-join: false hides every "joined/left the game" line. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void hideJoinMessage(PlayerJoinEvent event) {
        if (!askAnyJoin) {
            event.setJoinMessage("");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void hideQuitMessage(PlayerQuitEvent event) {
        if (!askAnyJoin) {
            event.setQuitMessage("");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwing(PlayerAnimationEvent event) {
        if (event.getAnimationType() == AnimatePacket.Action.SWING_ARM) {
            sync.swing(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        sync.changed(event.getBlock().getFloorX(), event.getBlock().getFloorY(), event.getBlock().getFloorZ(),
                event.getBlock().getLevel());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        sync.changed(event.getBlock().getFloorX(), event.getBlock().getFloorY(), event.getBlock().getFloorZ(),
                event.getBlock().getLevel());
    }

    private void dirty(Block block) {
        if (block != null) {
            sync.changed(block.getFloorX(), block.getFloorY(), block.getFloorZ(), block.getLevel());
        }
    }

    /** Doors, levers, buttons, trapdoors, fence gates...: the state changes right after the event, so mark the area. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        Block block = event.getBlock();
        if (block == null || event.getAction() != PlayerInteractEvent.Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        for (int dy = -1; dy <= 1; dy++) {
            sync.changed(block.getFloorX(), block.getFloorY() + dy, block.getFloorZ(), block.getLevel());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLiquid(BlockFromToEvent event) {
        dirty(event.getTo());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        dirty(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDecay(LeavesDecayEvent event) {
        dirty(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent event) {
        for (Block block : event.getBlockList()) {
            dirty(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        dirty(event.getBlockClicked());
        dirty(event.getBlockClicked().getSide(event.getBlockFace()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent event) {
        dirty(event.getBlockClicked());
        dirty(event.getBlockClicked().getSide(event.getBlockFace()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPacket(DataPacketReceiveEvent event) {
        if (!(event.getPacket() instanceof InventoryTransactionPacket)) {
            return;
        }
        InventoryTransactionPacket packet = (InventoryTransactionPacket) event.getPacket();
        if (packet.transactionType != InventoryTransactionPacket.TYPE_USE_ITEM_ON_ENTITY) {
            return;
        }
        UseItemOnEntityData data = (UseItemOnEntityData) packet.transactionData;
        if (data.actionType == InventoryTransactionPacket.USE_ITEM_ON_ENTITY_ACTION_ATTACK) {
            sync.attacked(event.getPlayer(), data.entityRuntimeId);
        }
    }
}
