package cn.nukkit.network.java;

import cn.nukkit.Player;

final class State {

    final double x, y, z, yaw, pitch;
    final boolean onGround, sneaking, sprinting;
    final int mainHand, offHand;

    State(Player player) {
        x = player.getX();
        y = player.getY();
        z = player.getZ();
        yaw = player.getYaw();
        pitch = player.getPitch();
        onGround = player.isOnGround();
        sneaking = player.isSneaking();
        sprinting = player.isSprinting();
        mainHand = Blocks.javaItem(player.getInventory().getItemInHand());
        offHand = Blocks.javaItem(player.getOffhandInventory().getItem(0));
    }
}
