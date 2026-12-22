package lodpilot;

import java.util.*;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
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
    private static final int RANGE = 80;
    private static final int MAX_NODES = 1800;   // limit pracy na jedno liczenie trasy

    private boolean active;
    private int[] goal;                 // null = jedź przed siebie
    private double maxSpeed = 80;       // bloki/s, maksimum łódki na niebieskim lodzie
    private List<Node> path = List.of();
    private int ticks;
    private float lastYaw;
    private double lineY;
    private double cornerSpeed = 30;   // bloki/s na zakręcie, zmiana: #zakret n
    private float course;           // zapamiętany kierunek jazdy
    private int stuck, reverse;     // wykrywanie zaklinowania i cofanie
    // pamięć podręczna terenu: nie pytamy świata o te same bloki w kółko (to ścinało grę)
    private final Long2ByteOpenHashMap terrain = new Long2ByteOpenHashMap();
    private final Long2ByteOpenHashMap penaltyCache = new Long2ByteOpenHashMap();
    private int cacheY = Integer.MIN_VALUE, cacheAge;
    private boolean showLine;           // czerwona linia trasy: #linia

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
                case "zakret" -> { cornerSpeed = Double.parseDouble(a[1]); say("Na zakrętach: " + cornerSpeed); }
                case "linia" -> { showLine = !showLine; say("Linia trasy: " + (showLine ? "włączona" : "wyłączona")); }
                case "stop" -> stop(mc, "Stop.");
                default -> say("#lod, #goto x z, #speed n, #zakret n, #linia, #stop");
            }
        } catch (RuntimeException e) {
            say("Zła komenda. #lod, #goto x z, #speed n, #stop");
        }
    }

    private void start(String text) {
        active = true;
        path = List.of();
        ticks = 0;
        stuck = 0;
        reverse = 0;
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
        Vec3 vel = boat.getDeltaMovement();
        double v = vel.horizontalDistance();           // bloki/tick
        float turnRate = ticks == 0 ? 0 : Mth.wrapDegrees(yaw - lastYaw);
        lastYaw = yaw;

        double goalDist = goal == null ? Double.MAX_VALUE
                : Math.hypot(goal[0] + 0.5 - pos.x, goal[1] + 0.5 - pos.z);
        if (goalDist < 4) { stop(mc, "Dojechałem."); return; }

        int iceY = Mth.floor(pos.y - 0.5);
        float heading = v > 0.2 ? (float) Math.toDegrees(Math.atan2(-vel.x, vel.z)) : yaw;
        if (ticks == 0) course = yaw;
        if (iceY != cacheY || ++cacheAge > 200) {
            terrain.clear();
            penaltyCache.clear();
            cacheY = iceY;
            cacheAge = 0;
        }

        // po uderzeniu: cofnij kawałek, obracając się, i spróbuj jeszcze raz
        if (reverse > 0) {
            ticks++;
            if (--reverse == 0) path = findPath(mc, pos, course, iceY);
            boolean toLeft = Mth.wrapDegrees(course - yaw) < 0;
            keys(mc, false, true, toLeft && turnRate > -4, !toLeft && turnRate < 4);
            return;
        }
        stuck = v < 0.04 ? stuck + 1 : 0;
        if (stuck > 30) { stuck = 0; reverse = 25; }

        boolean refresh = ticks % 10 == 0 || (path.size() < 3 && ticks % 4 == 0);
        ticks++;
        if (refresh) path = findPath(mc, pos, course, iceY);

        if (path.size() < 3) {          // brak drogi: hamuj
            keys(mc, false, true, false, false);
            return;
        }

        int near = 0;
        for (int i = 1; i < path.size(); i++)
            if (dist(path.get(i), pos) < dist(path.get(near), pos)) near = i;

        // najdalszy punkt trasy, do którego da się dojechać po prostej
        Long2ByteOpenHashMap cache = terrain;
        int far = Math.min(near + 2, path.size() - 1);
        while (far + 3 < path.size() && clear(mc, cache, pos, path.get(far + 3), iceY)) far += 3;   // grubo
        while (far + 1 < path.size() && clear(mc, cache, pos, path.get(far + 1), iceY)) far++;      // dokładnie
        double clearDist = Math.min(dist(path.get(far), pos), goalDist);

        // im mniej wolnej drogi, tym wolniej (lód wytraca prędkość bardzo powoli)
        double friction = mc.level.getBlockState(BlockPos.containing(pos.x, iceY + 0.5, pos.z))
                .getBlock().getFriction();
        double drag = friction > 0.9 ? 1 - friction : 0.02;
        double limit = Math.min(maxSpeed / 20, cornerSpeed / 20 + drag * 2.0 * Math.max(0, clearDist - 2));

        // celuj bliżej przy małej prędkości, dalej przy dużej
        double lookahead = 4 + v * 10;
        int i = near;
        while (i < far && dist(path.get(i), pos) < lookahead) i++;
        // linia wyścigowa: celuj w najdalszy widoczny punkt, czyli wchodź w zakręt wcześnie
        if (v > 0.3) i = far;
        Node aim = path.get(i);

        // ster według różnicy między chcianą a obecną prędkością (kontra na poślizg)
        double ax = aim.x + 0.5 - pos.x, az = aim.z + 0.5 - pos.z;
        double len = Math.max(0.001, Math.hypot(ax, az));
        double ex = ax / len * limit - vel.x * 0.85, ez = az / len * limit - vel.z * 0.85;
        double aimYaw = Math.toDegrees(Math.atan2(-ax, az));
        // dziób najwyżej 65° od kierunku trasy, żeby łódka nie wpadała w obroty
        double correction = Mth.wrapDegrees(Math.toDegrees(Math.atan2(-ex, ez)) - aimYaw);
        double wanted = aimYaw + Mth.clamp(correction, -65, 65);
        double error = Mth.wrapDegrees(wanted - yaw);
        course += Mth.clamp(Mth.wrapDegrees((float) aimYaw - course), -6f, 6f);
        // łódka po puszczeniu klawisza dalej się obraca, więc kontruj zawczasu
        double steer = error - turnRate - turnRate * Math.abs(turnRate) / 2;

        boolean up = Math.abs(error) < 60 && Math.hypot(ex, ez) > 0.03;
        boolean down = !up && v > limit * 1.2 && Math.abs(Mth.wrapDegrees(heading - yaw)) < 70;
        // ogranicz prędkość obrotu
        keys(mc, up, down, steer < -4 && turnRate > -8, steer > 4 && turnRate < 8);
        lineY = iceY + 1.2;
    }

    /** Czy cała szerokość łódki przejdzie po prostej od pos do punktu n. */
    private boolean clear(Minecraft mc, Long2ByteOpenHashMap cache, Vec3 pos, Node n, int y) {
        double dx = n.x + 0.5 - pos.x, dz = n.z + 0.5 - pos.z;
        double len = Math.hypot(dx, dz);
        if (len < 1) return true;
        double px = -dz / len * 0.75, pz = dx / len * 0.75;
        for (double d = 1; d <= len; d += 0.8) {
            double x = pos.x + dx * d / len, z = pos.z + dz * d / len;
            for (int side = -1; side <= 1; side++)
                if (!free(mc, cache, Mth.floor(x + px * side), Mth.floor(z + pz * side), y)) return false;
        }
        return true;
    }

    private static double dist(Node n, Vec3 p) {
        return Math.hypot(n.x + 0.5 - p.x, n.z + 0.5 - p.z);
    }

    private void draw(WorldRenderContext ctx) {
        if (!active || !showLine || path.size() < 2 || ctx.consumers() == null) return;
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
        Long2ByteOpenHashMap cache = terrain;
        Long2ByteOpenHashMap penalties = penaltyCache;
        Long2DoubleOpenHashMap best = new Long2DoubleOpenHashMap();
        best.defaultReturnValue(Double.MAX_VALUE);
        int expanded = 0;
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::priority));
        Node start = new Node(sx, sz, 0, 0, null), result = start;
        double resultScore = -Double.MAX_VALUE;
        open.add(start);
        best.put(key(sx, sz), 0.0);

        while (!open.isEmpty() && expanded < MAX_NODES) {
            Node n = open.poll();
            if (n.cost > best.get(key(n.x, n.z))) continue;
            expanded++;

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

                double cost = n.cost + Math.hypot(ox, oz) + penalty(mc, cache, penalties, x, z, iceY);
                if (cost < best.get(key(x, z))) {
                    best.put(key(x, z), cost);
                    // bez celu przeszukuj najpierw to, co przed łódką
                    double h = goal == null ? -0.8 * (tx * fx + tz * fz) : Math.hypot(goal[0] - x, goal[1] - z);
                    open.add(new Node(x, z, cost, cost + h, n));
                }
            }
        }
        LinkedList<Node> out = new LinkedList<>();
        for (Node n = result; n != null; n = n.parent) out.addFirst(n);
        return new ArrayList<>(out);
    }

    /** Lód (lód, zbity, niebieski, oszroniony) i nic kolizyjnego nad nim. */
    private boolean free(Minecraft mc, Long2ByteOpenHashMap cache, int x, int z, int y) {
        long k = key(x, z);
        byte c = cache.get(k);          // 0 = nieznane, 1 = wolne, 2 = zajęte
        if (c == 0) {
            BlockPos ice = new BlockPos(x, y, z), above = ice.above();
            c = (byte) (mc.level.getBlockState(ice).is(BlockTags.ICE)
                    && mc.level.getBlockState(above).getCollisionShape(mc.level, above).isEmpty() ? 1 : 2);
            cache.put(k, c);
        }
        return c == 1;
    }

    /** Dodatkowy koszt za jazdę blisko przeszkód, liczony raz na pole. */
    private double penalty(Minecraft mc, Long2ByteOpenHashMap cache, Long2ByteOpenHashMap done, int x, int z, int y) {
        long k = key(x, z);
        if (done.containsKey(k)) return done.get(k);
        byte result = 0;
        search:
        for (int r = 1; r <= 2; r++)
            for (int ox = -r; ox <= r; ox++)
                for (int oz = -r; oz <= r; oz++) {
                    if (Math.max(Math.abs(ox), Math.abs(oz)) != r) continue;
                    if (!free(mc, cache, x + ox, z + oz, y)) {
                        result = (byte) (r == 1 ? 12 : 3);
                        break search;
                    }
                }
        done.put(k, result);
        return result;
    }
}
