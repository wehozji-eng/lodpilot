package lodpilot;

import java.util.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.phys.Vec3;

public class LodPilot implements ClientModInitializer {
    private static final int RANGE = 48;

    private boolean active;
    private int[] goal;                 // null = jedź przed siebie
    private double maxSpeed = 16;       // bloki/s
    private List<Node> path = List.of();
    private int ticks;
    private float lastYaw;
    private double lineY;

    private record Node(int x, int z, double cost, double priority, Node parent) {}

    @Override
    public void onInitializeClient() {
        ClientSendMessageEvents.ALLOW_CHAT.register(msg -> {
            if (!msg.startsWith("#")) return true;
            command(msg.substring(1).trim().split("\\s+"));
            return false;               // nie wysyłaj na serwer
        });
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(this::draw);
    }

    private void command(String[] a) {
        Minecraft mc = Minecraft.getInstance();
        try {
            switch (a[0]) {
                case "lod" -> { goal = null; start("Jadę przed siebie."); }
                case "goto" -> {
                    goal = new int[] { Integer.parseInt(a[1]), Integer.parseInt(a[2]) };
                    start("Cel: " + goal[0] + ", " + goal[1]);
                }
                case "speed" -> { maxSpeed = Double.parseDouble(a[1]); say("Limit: " + maxSpeed); }
                case "stop" -> stop(mc, "Stop.");
                default -> say("#lod, #goto x z, #speed n, #stop");
            }
        } catch (RuntimeException e) {
            say("Zła komenda. #lod, #goto x z, #speed n, #stop");
        }
    }

    private void start(String text) {
        active = true;
        path = List.of();
        ticks = 0;
        say(text);
    }

    private void say(String s) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.displayClientMessage(Component.literal("[LodPilot] " + s), false);
    }

    private void keys(Minecraft mc, boolean up, boolean down, boolean left, boolean right) {
        mc.options.keyUp.setDown(up);
        mc.options.keyDown.setDown(down);
        mc.options.keyLeft.setDown(left);
        mc.options.keyRight.setDown(right);
    }

    private void stop(Minecraft mc, String why) {
        active = false;
        path = List.of();
        keys(mc, false, false, false, false);
        say(why);
    }

    private void tick(Minecraft mc) {
        if (!active) return;
        if (mc.player == null || mc.level == null) { active = false; keys(mc, false, false, false, false); return; }
        if (!(mc.player.getVehicle() instanceof AbstractBoat boat)) { stop(mc, "Nie siedzisz w łódce."); return; }

        Vec3 pos = boat.position();
        float yaw = boat.getYRot();
        double speed = boat.getDeltaMovement().horizontalDistance() * 20;
        float turnRate = ticks == 0 ? 0 : Mth.wrapDegrees(yaw - lastYaw);
        lastYaw = yaw;

        if (goal != null && Math.hypot(goal[0] + 0.5 - pos.x, goal[1] + 0.5 - pos.z) < 3) {
            stop(mc, "Dojechałem.");
            return;
        }
        int iceY = Mth.floor(pos.y - 0.5);
        if (ticks++ % 4 == 0) path = findPath(mc, pos, yaw, iceY);

        if (path.size() < 3) {          // brak drogi: hamuj
            keys(mc, false, speed > 1, false, false);
            return;
        }

        // najbliższy punkt trasy, potem celuj kawałek dalej
        int near = 0;
        for (int i = 1; i < path.size(); i++)
            if (dist(path.get(i), pos) < dist(path.get(near), pos)) near = i;
        Node aim = path.get(Math.min(near + 4 + (int) (speed / 5), path.size() - 1));

        double wanted = Math.toDegrees(Math.atan2(-(aim.x + 0.5 - pos.x), aim.z + 0.5 - pos.z));
        double error = Mth.wrapDegrees(wanted - yaw) - turnRate * 3;   // tłumienie
        double limit = Math.abs(error) < 25 ? maxSpeed : maxSpeed * 0.5;
        if (path.size() - near < 10) limit = Math.min(limit, 5);

        keys(mc, speed < limit && Math.abs(error) < 60, speed > limit * 1.3, error < -5, error > 5);
        lineY = iceY + 1.2;
    }

    private static double dist(Node n, Vec3 p) {
        return Math.hypot(n.x + 0.5 - p.x, n.z + 0.5 - p.z);
    }

    private void draw(WorldRenderContext ctx) {
        if (!active || path.size() < 2 || ctx.consumers() == null) return;
        PoseStack stack = ctx.matrixStack();
        Vec3 cam = ctx.camera().getPosition();
        VertexConsumer lines = ctx.consumers().getBuffer(RenderType.lines());
        stack.pushPose();
        stack.translate(-cam.x, -cam.y, -cam.z);
        PoseStack.Pose pose = stack.last();
        for (int i = 1; i < path.size(); i++) {
            Node a = path.get(i - 1), b = path.get(i);
            float nx = b.x - a.x, nz = b.z - a.z;
            float len = (float) Math.hypot(nx, nz);
            for (Node n : new Node[] { a, b })
                lines.addVertex(pose, n.x + 0.5f, (float) lineY, n.z + 0.5f)
                        .setColor(0xFFFF3030)
                        .setNormal(pose, nx / len, 0, nz / len);
        }
        stack.popPose();
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    private List<Node> findPath(Minecraft mc, Vec3 pos, float yaw, int iceY) {
        int sx = Mth.floor(pos.x), sz = Mth.floor(pos.z);
        double fx = -Math.sin(Math.toRadians(yaw)), fz = Math.cos(Math.toRadians(yaw));
        Map<Long, Boolean> cache = new HashMap<>();
        Map<Long, Double> best = new HashMap<>();
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::priority));
        Node start = new Node(sx, sz, 0, 0, null), result = start;
        double resultScore = -Double.MAX_VALUE;
        open.add(start);
        best.put(key(sx, sz), 0.0);

        while (!open.isEmpty()) {
            Node n = open.poll();
            if (n.cost > best.get(key(n.x, n.z))) continue;

            double dx = n.x + 0.5 - pos.x, dz = n.z + 0.5 - pos.z;
            double score = goal == null
                    ? dx * fx + dz * fz + 0.6 * Math.hypot(dx, dz)
                    : -Math.hypot(goal[0] - n.x, goal[1] - n.z);
            if (score > resultScore) { result = n; resultScore = score; }
            if (goal != null && n.x == goal[0] && n.z == goal[1]) { result = n; break; }

            for (int ox = -1; ox <= 1; ox++) for (int oz = -1; oz <= 1; oz++) {
                if (ox == 0 && oz == 0) continue;
                int x = n.x + ox, z = n.z + oz;
                if (Math.abs(x - sx) > RANGE || Math.abs(z - sz) > RANGE) continue;
                if (!free(mc, cache, x, z, iceY)) continue;
                if (ox != 0 && oz != 0 && (!free(mc, cache, x, n.z, iceY) || !free(mc, cache, n.x, z, iceY))) continue;
                double tx = x + 0.5 - pos.x, tz = z + 0.5 - pos.z;
                if (tx * fx + tz * fz < -1.5 && Math.hypot(tx, tz) < 8) continue;   // bez zawracania w miejscu

                double cost = n.cost + Math.hypot(ox, oz) + penalty(mc, cache, x, z, iceY);
                if (cost < best.getOrDefault(key(x, z), Double.MAX_VALUE)) {
                    best.put(key(x, z), cost);
                    double h = goal == null ? 0 : Math.hypot(goal[0] - x, goal[1] - z);
                    open.add(new Node(x, z, cost, cost + h, n));
                }
            }
        }
        LinkedList<Node> out = new LinkedList<>();
        for (Node n = result; n != null; n = n.parent) out.addFirst(n);
        return new ArrayList<>(out);
    }

    /** Lód (lód, zbity, niebieski, oszroniony) i nic kolizyjnego nad nim. */
    private boolean free(Minecraft mc, Map<Long, Boolean> cache, int x, int z, int y) {
        return cache.computeIfAbsent(key(x, z), k -> {
            BlockPos ice = new BlockPos(x, y, z), above = ice.above();
            return mc.level.getBlockState(ice).is(BlockTags.ICE)
                    && mc.level.getBlockState(above).getCollisionShape(mc.level, above).isEmpty();
        });
    }

    private double penalty(Minecraft mc, Map<Long, Boolean> cache, int x, int z, int y) {
        for (int r = 1; r <= 2; r++)
            for (int ox = -r; ox <= r; ox++)
                for (int oz = -r; oz <= r; oz++)
                    if (!free(mc, cache, x + ox, z + oz, y)) return r == 1 ? 8 : 2;
        return 0;
    }
}
