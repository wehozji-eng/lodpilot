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
    private double cornerSpeed = 26;   // bloki/s na zakręcie, zmiana: #zakret n
    private float course;           // zapamiętany kierunek jazdy
    private int stuck, reverse;     // wykrywanie zaklinowania i cofanie
    // pamięć podręczna terenu: nie pytamy świata o te same bloki w kółko (to ścinało grę)
    private final Long2ByteOpenHashMap terrain = new Long2ByteOpenHashMap();
    private final Long2ByteOpenHashMap penaltyCache = new Long2ByteOpenHashMap();
    private int cacheY = Integer.MIN_VALUE, cacheAge;
    private boolean showLine = true;    // czerwona linia trasy: #linia
    private boolean auto = true;         // sam startuje po wsiadaniu: #auto
    private int boardTicks;             // ile ticków siedzisz w łódce
    private static final int AUTO_DELAY = 62;   // 3,1 s
    private Search search;              // trasa liczona po kawałku w kolejnych tickach
    private int steerDir, steerHold;    // płynne, ludzkie trzymanie klawiszy skrętu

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
                case "auto" -> { auto = !auto; say("Auto-start po wsiadaniu: " + (auto ? "włączony" : "wyłączony")); }
                case "stop" -> stop(mc, "Stop.");
                default -> say("#lod, #goto x z, #speed n, #zakret n, #linia, #auto, #stop");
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
        search = null;
        steerDir = 0;
        steerHold = 0;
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

    private void autoCheck(Minecraft mc) {
        boolean inBoat = auto && mc.player != null && mc.level != null
                && mc.player.getVehicle() instanceof AbstractBoat;
        if (!inBoat) { boardTicks = 0; return; }
        if (++boardTicks == AUTO_DELAY && !active) {
            goal = null;
            start("Auto-start: jadę przed siebie.");
        }
    }

    private void tick(Minecraft mc) {
        autoCheck(mc);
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

        int iceY = findIceY(mc, pos);
        float heading = v > 0.2 ? (float) Math.toDegrees(Math.atan2(-vel.x, vel.z)) : yaw;
        if (ticks == 0) course = mc.player.getYRot();   // jedź tam, gdzie patrzysz
        if (iceY != cacheY || ++cacheAge > 200) {
            terrain.clear();
            penaltyCache.clear();
            cacheY = iceY;
            cacheAge = 0;
        }

        // po uderzeniu: cofnij kawałek, obracając się, i spróbuj jeszcze raz
        if (reverse > 0) {
            ticks++;
            if (--reverse == 0) { path = List.of(); search = null; }
            boolean toLeft = Mth.wrapDegrees(course - yaw) < 0;
            keys(mc, false, true, toLeft && turnRate > -4, !toLeft && turnRate < 4);
            return;
        }
        // ktoś dotyka łódki (inna łódka lub gracz tuż obok): to nie ściana, jedź dalej i nie cofaj
        boolean touched = !mc.level.getEntities(boat, boat.getBoundingBox().inflate(1.5),
                e -> e != mc.player && (e instanceof AbstractBoat || e instanceof net.minecraft.world.entity.player.Player)).isEmpty();
        stuck = (v < 0.05 && ticks > 60 && !touched) ? stuck + 1 : 0;
        if (stuck > (path.size() >= 3 ? 60 : 25)) { stuck = 0; reverse = 20; }

        // trasa liczona po kawałku, żeby nie robić skoku w klatkach
        if (search == null) search = new Search(pos, course, iceY);
        ticks++;
        if (search.step(mc, 600)) { path = search.build(); search = null; }

        // brak trasy (np. tuż po uderzeniu): jedź powoli przed siebie zamiast stawać
        if (path.size() < 3 && ticks < 30) {      // czekaj na pierwszą trasę
            keys(mc, false, false, false, false);
            return;
        }
        boolean limp = path.size() < 3;
        if (limp) {
            int x0 = Mth.floor(pos.x), z0 = Mth.floor(pos.z);
            double cx = -Math.sin(Math.toRadians(course)), cz = Math.cos(Math.toRadians(course));
            path = List.of(new Node(x0, z0, 0, 0, null),
                    new Node(Mth.floor(pos.x + cx * 4), Mth.floor(pos.z + cz * 4), 0, 0, null),
                    new Node(Mth.floor(pos.x + cx * 8), Mth.floor(pos.z + cz * 8), 0, 0, null));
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
        double limit = Math.min(maxSpeed / 20, cornerSpeed / 20 + drag * 1.6 * Math.max(0, clearDist - 2));
        if (limp) limit = Math.min(limit, 0.6);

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

        // łódka obrócona tyłem do kierunku jazdy: obróć ją z powrotem i nie jedź w złą stronę
        double toCourse = Mth.wrapDegrees(course - yaw);
        if (Math.abs(toCourse) > 110) {
            steerDir = 0;
            steerHold = 0;
            keys(mc, false, false, toCourse < 0 && turnRate > -10, toCourse > 0 && turnRate < 10);
            lineY = iceY + 1.2;
            return;
        }

        boolean up = Math.abs(error) < 60 && Math.hypot(ex, ez) > 0.03;
        boolean down = !up && v > limit * 1.1 && Math.abs(Mth.wrapDegrees(heading - yaw)) < 70;
        keys(mc, up, down, steer < -4 && turnRate > -8, steer > 4 && turnRate < 8);
        lineY = iceY + 1.2;
    }

    /** Wysokość lodu pod łódką; odporna na podskoki po uderzeniu. */
    private int findIceY(Minecraft mc, Vec3 pos) {
        int y0 = Mth.floor(pos.y - 0.5);
        for (int dy = 0; dy <= 2; dy++)
            if (mc.level.getBlockState(BlockPos.containing(pos.x, y0 - dy + 0.5, pos.z)).is(BlockTags.ICE))
                return y0 - dy;
        return y0;
    }

    /** Czy cała szerokość łódki przejdzie po prostej od pos do punktu n. */
    private boolean clear(Minecraft mc, Long2ByteOpenHashMap cache, Vec3 pos, Node n, int y) {
        double dx = n.x + 0.5 - pos.x, dz = n.z + 0.5 - pos.z;
        double len = Math.hypot(dx, dz);
        if (len < 1) return true;
        double px = -dz / len * 0.95, pz = dx / len * 0.95;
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

    /** Szukanie trasy rozłożone na kilka ticków (po `budget` pól na tick). */
    private final class Search {
        final Vec3 pos;
        final int sx, sz, iceY;
        final double fx, fz;
        final Long2DoubleOpenHashMap best = new Long2DoubleOpenHashMap();
        final PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::priority));
        Node result;
        double resultScore = -Double.MAX_VALUE;
        int expanded;
        boolean found;

        Search(Vec3 pos, float yaw, int iceY) {
            this.pos = pos;
            this.iceY = iceY;
            sx = Mth.floor(pos.x);
            sz = Mth.floor(pos.z);
            fx = -Math.sin(Math.toRadians(yaw));
            fz = Math.cos(Math.toRadians(yaw));
            best.defaultReturnValue(Double.MAX_VALUE);
            result = new Node(sx, sz, 0, 0, null);
            open.add(result);
            best.put(key(sx, sz), 0.0);
        }

        /** @return true, gdy trasa jest gotowa */
        boolean step(Minecraft mc, int budget) {
            Long2ByteOpenHashMap cache = terrain, penalties = penaltyCache;
            int done = 0;
            while (!open.isEmpty() && expanded < MAX_NODES && done < budget) {
                Node n = open.poll();
                if (n.cost > best.get(key(n.x, n.z))) continue;
                expanded++;
                done++;

                double dx = n.x + 0.5 - pos.x, dz = n.z + 0.5 - pos.z;
                double score = goal == null
                        ? dx * fx + dz * fz + 0.6 * Math.hypot(dx, dz)
                        : -Math.hypot(goal[0] - n.x, goal[1] - n.z);
                if (score > resultScore) { result = n; resultScore = score; }
                if (goal != null && n.x == goal[0] && n.z == goal[1]) { result = n; return true; }

                for (int ox = -1; ox <= 1; ox++) for (int oz = -1; oz <= 1; oz++) {
                    if (ox == 0 && oz == 0) continue;
                    int x = n.x + ox, z = n.z + oz;
                    if (Math.abs(x - sx) > RANGE || Math.abs(z - sz) > RANGE) continue;
                    if (!free(mc, cache, x, z, iceY)) continue;
                    if (ox != 0 && oz != 0 && (!free(mc, cache, x, n.z, iceY) || !free(mc, cache, n.x, z, iceY))) continue;
                    double tx = x + 0.5 - pos.x, tz = z + 0.5 - pos.z;
                    // nigdy nie zawracaj: bez celu trasa idzie tylko do przodu
                    if (tx * fx + tz * fz < -1.5 && (goal == null || Math.hypot(tx, tz) < 8)) continue;

                    double cost = n.cost + Math.hypot(ox, oz) + penalty(mc, cache, penalties, x, z, iceY);
                    if (cost < best.get(key(x, z))) {
                        best.put(key(x, z), cost);
                        double h = goal == null ? -0.8 * (tx * fx + tz * fz) : Math.hypot(goal[0] - x, goal[1] - z);
                        open.add(new Node(x, z, cost, cost + h, n));
                    }
                }
            }
            return open.isEmpty() || expanded >= MAX_NODES;
        }

        List<Node> build() {
            LinkedList<Node> out = new LinkedList<>();
            for (Node n = result; n != null; n = n.parent) out.addFirst(n);
            return new ArrayList<>(out);
        }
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
        for (int r = 1; r <= 3; r++)
            for (int ox = -r; ox <= r; ox++)
                for (int oz = -r; oz <= r; oz++) {
                    if (Math.max(Math.abs(ox), Math.abs(oz)) != r) continue;
                    if (!free(mc, cache, x + ox, z + oz, y)) {
                        result = (byte) (r == 1 ? 14 : r == 2 ? 6 : 2);
                        break search;
                    }
                }
        done.put(k, result);
        return result;
    }
}
