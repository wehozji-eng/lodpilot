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
    private static final int RANGE = 128;
    private static final int MAX_NODES = 3200;      // limit pracy na jedno liczenie trasy
    private static final int HORIZON = 45;          // ile ticków do przodu przewidujemy (ok. 2,2 s)
    private static final int[] SWITCH_AT = { 5, 12, 24 };
    private static final int AUTO_DELAY = 62;       // 3,1 s od wsiadnięcia
    private static final double[] LX = { -1, -1, 1, 1, 0, 0, -1, 1 };
    private static final double[] LZ = { -1, 1, -1, 1, -1, 1, 0, 0 };

    private boolean active;             // po #lod zostaje włączony aż do #stop
    private boolean paused;             // chwilowo nie siedzisz w łódce
    private int[] goal;                 // null = jedź przed siebie
    private double maxSpeed = 80;       // bloki/s, #speed n
    private double safety = 0.75;       // pół szerokości łódki z zapasem, #zapas n
    private List<Node> path = List.of();
    private int ticks;
    private float lastYaw;
    private double lineY;
    private float course;               // zapamiętany kierunek jazdy
    private int stuck, reverse;         // wykrywanie zaklinowania i cofanie
    private final Long2ByteOpenHashMap terrain = new Long2ByteOpenHashMap();
    private final Long2ByteOpenHashMap penaltyCache = new Long2ByteOpenHashMap();
    private int cacheY = Integer.MIN_VALUE, cacheAge;
    private boolean showLine = true;    // czerwona linia trasy: #linia
    private boolean auto = true;        // sam startuje po wsiadaniu: #auto
    private int boardTicks;             // ile ticków siedzisz w łódce
    private Search search;              // trasa liczona po kawałku w kolejnych tickach
    private final Map<Integer, double[]> others = new HashMap<>();   // id -> {x, z, vx, vz}
    private double[][] obstacles = new double[0][];                  // {x, z, vx, vz, promień}
    private int lastS;                  // poprzedni skręt (-1, 0, 1), żeby nie szarpać
    private boolean lastUp = true;

    // trasa jako tablice: pozycje i długość od początku
    private List<Node> routeFor = List.of();
    private double[] rx = new double[0], rz = new double[0], rs = new double[0];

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
                case "lod" -> { goal = null; start("Jadę przed siebie (działa aż do #stop)."); }
                case "goto" -> {
                    goal = new int[] { Integer.parseInt(a[1]), Integer.parseInt(a[2]) };
                    start("Cel: " + goal[0] + ", " + goal[1]);
                }
                case "speed" -> { maxSpeed = Double.parseDouble(a[1]); say("Limit: " + maxSpeed); }
                case "zapas" -> { safety = Double.parseDouble(a[1]); say("Zapas łódki: " + safety + " (domyślnie 0.75)"); }
                case "linia" -> { showLine = !showLine; say("Linia trasy: " + (showLine ? "włączona" : "wyłączona")); }
                case "auto" -> { auto = !auto; say("Auto-start po wsiadaniu: " + (auto ? "włączony" : "wyłączony")); }
                case "stop" -> stop(mc, "Stop.");
                default -> say("#lod, #goto x z, #speed n, #zapas n, #linia, #auto, #stop");
            }
        } catch (RuntimeException e) {
            say("Zła komenda. #lod, #goto x z, #speed n, #zapas n, #linia, #auto, #stop");
        }
    }

    private void start(String text) {
        active = true;
        paused = false;
        resetRun();
        say(text);
    }

    private void resetRun() {
        path = List.of();
        ticks = 0;
        stuck = 0;
        reverse = 0;
        search = null;
        lastS = 0;
        lastUp = true;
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
        boolean inBoat = mc.player != null && mc.level != null
                && mc.player.getVehicle() instanceof AbstractBoat;
        if (!inBoat) { boardTicks = 0; return; }
        boardTicks++;
        // w 3. sekundzie jeden tick klawisza W, żeby łódka złapała ruch prosto
        boolean willStart = (auto && !active) || (active && paused);
        if (willStart && boardTicks == AUTO_DELAY - 2) mc.options.keyUp.setDown(true);
        if (willStart && boardTicks == AUTO_DELAY - 1) mc.options.keyUp.setDown(false);
        if (auto && boardTicks == AUTO_DELAY && !active) {
            goal = null;
            start("Auto-start: jadę przed siebie.");
        }
    }

    private void tick(Minecraft mc) {
        autoCheck(mc);
        if (!active) return;
        if (mc.player == null || mc.level == null) return;     // zostaje włączony
        if (!(mc.player.getVehicle() instanceof AbstractBoat boat)) {
            if (!paused) { paused = true; keys(mc, false, false, false, false); }
            return;                                            // wznowi po wsiadnięciu
        }
        if (paused) {
            if (boardTicks < AUTO_DELAY) return;               // poczekaj 3,1 s od wsiadnięcia
            paused = false;
            resetRun();
        }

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
        if (ticks == 0)    // kierunek z ruchu łódki (po tapnięciu W), a gdy stoi: tam, gdzie patrzysz
            course = v > 0.02 ? (float) Math.toDegrees(Math.atan2(-vel.x, vel.z)) : mc.player.getYRot();
        if (iceY != cacheY || ++cacheAge > 200) {
            terrain.clear();
            penaltyCache.clear();
            cacheY = iceY;
            cacheAge = 0;
        }

        // po uderzeniu w ścianę: cofnij kawałek, obracając się, i spróbuj jeszcze raz
        if (reverse > 0) {
            ticks++;
            if (--reverse == 0) { path = List.of(); search = null; }
            boolean toLeft = Mth.wrapDegrees(course - yaw) < 0;
            keys(mc, false, true, toLeft && turnRate > -4, !toLeft && turnRate < 4);
            return;
        }
        // ktoś dotyka łódki (inna łódka lub gracz tuż obok): to nie ściana, jedź dalej i nie cofaj
        boolean touched = !mc.level.getEntities(boat, boat.getBoundingBox().inflate(1.5),
                e -> e != mc.player && (e instanceof AbstractBoat
                        || e instanceof net.minecraft.world.entity.player.Player)).isEmpty();
        stuck = (v < 0.05 && ticks > 60 && !touched) ? stuck + 1 : 0;
        if (stuck > (path.size() >= 3 ? 50 : 18)) { stuck = 0; reverse = 28; }

        // trasa liczona po kawałku, żeby nie robić skoku w klatkach
        if (search == null) search = new Search(pos, course, iceY);
        ticks++;
        if (search.step(mc, 600)) { path = search.build(); search = null; }

        if (path.size() < 3 && ticks < 30) {      // czekaj na pierwszą trasę
            keys(mc, false, false, false, false);
            return;
        }
        boolean limp = path.size() < 3;           // brak trasy: jedź prosto przed siebie
        if (limp) {
            int x0 = Mth.floor(pos.x), z0 = Mth.floor(pos.z);
            double cx = -Math.sin(Math.toRadians(course)), cz = Math.cos(Math.toRadians(course));
            path = List.of(new Node(x0, z0, 0, 0, null),
                    new Node(Mth.floor(pos.x + cx * 8), Mth.floor(pos.z + cz * 8), 0, 0, null),
                    new Node(Mth.floor(pos.x + cx * 16), Mth.floor(pos.z + cz * 16), 0, 0, null));
        }
        if (routeFor != path) { buildRoute(); routeFor = path; }

        // Preferuj punkt z wyższym progress gdy odległości są podobne (unika skoków na inną gałąź)
        int near = 0;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < rx.length; i++) {
            double d = Math.hypot(rx[i] - pos.x, rz[i] - pos.z);
            if (d < bestD - 0.5 || (Math.abs(d - bestD) < 0.8 && rs[i] > rs[near])) {
                bestD = d;
                near = i;
            }
        }

        // Adaptive lookahead – przy dużej prędkości lodówki trzeba patrzeć dalej
        double lookDist = Math.max(10.0, 14.0 + v * 28.0);
        double aimX = rx[Math.min(near + 1, rx.length - 1)];
        double aimZ = rz[Math.min(near + 1, rz.length - 1)];
        double accumulated = 0.0;
        for (int i = near; i < rx.length - 1; i++) {
            double seg = Math.hypot(rx[i + 1] - rx[i], rz[i + 1] - rz[i]);
            if (accumulated + seg >= lookDist) {
                double f = (lookDist - accumulated) / Math.max(0.001, seg);
                aimX = rx[i] + f * (rx[i + 1] - rx[i]);
                aimZ = rz[i] + f * (rz[i + 1] - rz[i]);
                break;
            }
            accumulated += seg;
            aimX = rx[i + 1];
            aimZ = rz[i + 1];
        }

        double aimYaw = Math.toDegrees(Math.atan2(-(aimX - pos.x), aimZ - pos.z));
        float delta = Mth.wrapDegrees((float) aimYaw - course);
        // Przy dużym kącie mocniej ograniczamy skręt – zapobiega 180° flipom
        float maxTurn = Math.abs(delta) > 70f ? 2.5f : (Math.abs(delta) > 40f ? 4.0f : 6.0f);
        course += Mth.clamp(delta, -maxTurn, maxTurn);

        updateObstacles(mc, boat);

        double toAim = Mth.wrapDegrees((float) aimYaw - yaw);
        // Duży błąd kąta: tylko steruj (ew. lekki reverse przy ~180° i prawie postoju)
        if (Math.abs(toAim) > 65.0) {
            boolean left = toAim < 0 && turnRate > -10;
            boolean right = toAim > 0 && turnRate < 10;
            boolean thrust = Math.abs(toAim) < 110 && v < 0.5;
            boolean back = Math.abs(toAim) > 150 && v < 0.12;
            keys(mc, thrust, back, left, right);
            lineY = iceY + 1.2;
            return;
        }

        // --- sterowanie: przewiduj tor łódki (z poślizgiem) i wybierz najlepszy ---
        double friction = mc.level.getBlockState(BlockPos.containing(pos.x, iceY + 0.5, pos.z))
                .getBlock().getFriction();
        double maxV = maxSpeed / 20.0;
        double bestScore = -Double.MAX_VALUE;
        int bestS = 0;
        boolean bestUp = true;
        for (int s1 = -1; s1 <= 1; s1++) for (int s2 = -1; s2 <= 1; s2++) {
            int[] switches = s1 == s2 ? new int[] { HORIZON } : SWITCH_AT;
            for (int t1 : switches) for (int u = 0; u < 2; u++) {
                boolean up = u == 0;
                double score = simulate(mc, pos.x, pos.z, vel.x, vel.z, yaw, turnRate, friction,
                        iceY, s1, t1, s2, up, maxV);
                if (s1 == lastS && up == lastUp) score += 1.5;     // bez zbędnego szarpania
                if (score > bestScore) { bestScore = score; bestS = s1; bestUp = up; }
            }
        }
        lastS = bestS;
        lastUp = bestUp;
        keys(mc, bestUp, false, bestS < 0, bestS > 0);
        lineY = iceY + 1.2;
    }

    /** Inne łódki i gracze w pobliżu, z prędkością wyliczoną z ruchu między tickami. */
    private void updateObstacles(Minecraft mc, AbstractBoat boat) {
        List<double[]> list = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        var box = boat.getBoundingBox().inflate(90);
        for (AbstractBoat b : mc.level.getEntitiesOfClass(AbstractBoat.class, box, e -> e != boat))
            addObstacle(list, seen, b.getId(), b.getX(), b.getZ(), 0.8);
        for (var p : mc.level.getEntitiesOfClass(net.minecraft.world.entity.player.Player.class, box,
                e -> e != mc.player && e.getVehicle() == null))
            addObstacle(list, seen, p.getId(), p.getX(), p.getZ(), 0.4);
        others.keySet().retainAll(seen);
        obstacles = list.toArray(new double[0][]);
    }

    private void addObstacle(List<double[]> out, Set<Integer> seen, int id, double x, double z, double r) {
        seen.add(id);
        double[] o = others.get(id);
        double vx = 0, vz = 0;
        if (o != null) {
            vx = 0.6 * o[2] + 0.4 * (x - o[0]);
            vz = 0.6 * o[3] + 0.4 * (z - o[1]);
            if (Math.hypot(vx, vz) > 4.5) { vx = 0; vz = 0; }       // teleport
        }
        others.put(id, new double[] { x, z, vx, vz });
        out.add(new double[] { x, z, vx, vz, r });
    }

    /**
     * Symulacja łódki jak w grze: tarcie lodu, obrót z bezwładnością, ciąg do przodu.
     * Zwraca ocenę: im dalej po trasie i im bezpieczniej, tym lepiej; uderzenie = wielka kara.
     */
    private double simulate(Minecraft mc, double x, double z, double vx, double vz, double yaw, double yawRate,
                            double fr, int iceY, int s1, int t1, int s2, boolean up, double maxV) {
        double soft = 0;
        for (int t = 0; t < HORIZON; t++) {
            int s = t < t1 ? s1 : s2;
            vx *= fr;
            vz *= fr;
            yawRate = yawRate * fr + s;
            yaw += yawRate;
            boolean thrust = up && Math.hypot(vx, vz) < maxV;
            double f = thrust ? 0.04 : (s != 0 ? 0.005 : 0);
            double rad = Math.toRadians(yaw);
            vx += -Math.sin(rad) * f;
            vz += Math.cos(rad) * f;
            x += vx;
            z += vz;
            if (s != 0) soft += 0.06;                       // niepotrzebne skręcanie spowalnia
            int hit = hull(mc, x, z, yaw, iceY);
            for (double[] o : obstacles) {                  // inne łódki i gracze
                double d = Math.hypot(x - (o[0] + o[2] * (t + 1)), z - (o[1] + o[3] * (t + 1)));
                double hard = 0.8 + o[4];
                if (d < hard) hit = 2;
                else if (d < hard + 1.2) { soft += 5.0; if (hit == 0) hit = 1; }
            }
            if (hit == 2) return progress(x, z) - 450 + 2 * t - soft;
            if (hit == 1) soft += 3.0;
        }
        return progress(x, z) - soft - 0.4 * Math.abs(yawRate);
    }

    /** 0 = czysto, 1 = blisko przeszkody, 2 = uderzenie. */
    private int hull(Minecraft mc, double x, double z, double yaw, int y) {
        double rad = Math.toRadians(yaw), sn = Math.sin(rad), cs = Math.cos(rad);
        if (!probe(mc, x, z, sn, cs, safety, y)) return 2;
        return probe(mc, x, z, sn, cs, safety + 0.3, y) ? 0 : 1;
    }

    private boolean probe(Minecraft mc, double x, double z, double sn, double cs, double h, int y) {
        for (int i = 0; i < 8; i++) {
            double lx = LX[i] * h, lz = LZ[i] * h;
            double px = x + lx * cs - lz * sn;
            double pz = z + lx * sn + lz * cs;
            if (!free(mc, terrain, Mth.floor(px), Mth.floor(pz), y)) return false;
        }
        return true;
    }

    private void buildRoute() {
        int n = path.size();
        rx = new double[n];
        rz = new double[n];
        rs = new double[n];
        double s = 0;
        for (int i = 0; i < n; i++) {
            rx[i] = path.get(i).x + 0.5;
            rz[i] = path.get(i).z + 0.5;
            if (i > 0) s += Math.hypot(rx[i] - rx[i - 1], rz[i] - rz[i - 1]);
            rs[i] = s;
        }
    }

    /** Ile trasy już pokonano w danym punkcie (z lekką karą za zjazd z trasy). */
    private double progress(double px, double pz) {
        int best = 0;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < rx.length; i++) {
            double dx = rx[i] - px, dz = rz[i] - pz, d = dx * dx + dz * dz;
            if (d < bd) { bd = d; best = i; }
        }
        double s = rs[best];
        if (best == rx.length - 1 && best > 0) {          // za końcem trasy: licz dalej po prostej
            double dx = rx[best] - rx[best - 1], dz = rz[best] - rz[best - 1];
            double l = Math.max(0.001, Math.hypot(dx, dz));
            s += Math.max(0, ((px - rx[best]) * dx + (pz - rz[best]) * dz) / l);
        }
        return s - 0.15 * Math.sqrt(bd);
    }

    /** Wysokość lodu pod łódką; odporna na podskoki po uderzeniu. */
    private int findIceY(Minecraft mc, Vec3 pos) {
        int y0 = Mth.floor(pos.y - 0.5);
        for (int dy = 0; dy <= 2; dy++)
            if (mc.level.getBlockState(BlockPos.containing(pos.x, y0 - dy + 0.5, pos.z)).is(BlockTags.ICE))
                return y0 - dy;
        return y0;
    }

    private void draw(WorldRenderContext ctx) {
        if (!active || paused || !showLine || path.size() < 2 || ctx.consumers() == null) return;
        PoseStack stack = ctx.matrixStack();
        Vec3 cam = ctx.camera().getPosition();
        VertexConsumer lines = ctx.consumers().getBuffer(RenderType.lines());
        stack.pushPose();
        stack.translate(-cam.x, -cam.y, -cam.z);
        PoseStack.Pose pose = stack.last();
        for (int i = 1; i < path.size(); i++) {
            Node a = path.get(i - 1), b = path.get(i);
            float nx = b.x - a.x, nz = b.z - a.z;
            float len = Math.max(0.001f, (float) Math.hypot(nx, nz));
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
                    // kara za ostre zmiany kierunku – gładsze wejścia w zakręty
                    if (n.parent != null) {
                        int pox = n.x - n.parent.x, poz = n.z - n.parent.z;
                        double turn = (pox * ox + poz * oz)
                                / (Math.hypot(pox, poz) * Math.hypot(ox, oz) + 1e-6);
                        if (turn < 0.3) cost += 1.8;   // ~90°+
                        if (turn < -0.2) cost += 3.5;  // zawracanie
                    }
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
