package lodpilot;

import java.util.*;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.KeyMapping;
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
    private static final int[] SWITCH_AT = { 4, 9, 15, 22, 30 };
    private static final double[] LX = { -1, -1, 1, 1, 0, 0, -1, 1 };
    private static final double[] LZ = { -1, 1, -1, 1, -1, 1, 0, 0 };

    private boolean active;             // włączany klawiszem (domyślnie Y) albo #lod
    private KeyMapping toggleKey;
    private double curSafety = 0.78;    // zapas użyty w tym ticku (mniejszy, gdy łódka już stoi przy ścianie)
    private double pYaw;                // kierunek trasy w ostatnio ocenianym punkcie
    private int[] goal;                 // null = jedź przed siebie
    private double maxSpeed = 80;       // bloki/s, #speed n
    private double safety = 0.78;       // pół szerokości łódki (0,6875) z zapasem, #zapas n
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
    private Search search;              // trasa liczona po kawałku w kolejnych tickach
    private final Map<Integer, double[]> others = new HashMap<>();   // id -> {x, z, vx, vz}
    private double[][] obstacles = new double[0][];                  // {x, z, vx, vz, promień}
    private int offBoat, errors;        // ile ticków poza łódką, ile błędów w ticku
    private int lastS;                  // poprzedni skręt (-1, 0, 1), żeby nie szarpać
    private boolean lastUp = true;

    // trasa jako tablice: pozycje i długość od początku
    private List<Node> routeFor = List.of();
    private double[] rx = new double[0], rz = new double[0], rs = new double[0];

    private record Node(int x, int z, double cost, double priority, Node parent, double len) {
        Node(int x, int z, double cost, double priority, Node parent) { this(x, z, cost, priority, parent, 0); }
    }

    @Override
    public void onInitializeClient() {
        ClientSendMessageEvents.ALLOW_CHAT.register(msg -> {
            if (!msg.startsWith("#")) return true;
            command(msg.substring(1).trim().split("\\s+"));
            return false;               // nie wysyłaj na serwer
        });
        // klawisz start/stop; zmienisz go w Ustawienia > Sterowanie
        toggleKey = KeyBindingHelper.registerKeyBinding(
                new KeyMapping("LodPilot start/stop", InputConstants.Type.KEYSYM, 89, "LodPilot"));   // 89 = Y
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
                case "zapas" -> { safety = Double.parseDouble(a[1]); say("Zapas łódki: " + safety + " (domyślnie 0.78)"); }
                case "linia" -> { showLine = !showLine; say("Linia trasy: " + (showLine ? "włączona" : "wyłączona")); }
                case "stop" -> stop(mc, "Stop.");
                default -> say("#lod, #goto x z, #speed n, #zapas n, #linia, #stop");
            }
        } catch (RuntimeException e) {
            say("Zła komenda. #lod, #goto x z, #speed n, #zapas n, #linia, #stop");
        }
    }

    private void start(String text) {
        active = true;
        resetRun();
        say(text);
    }

    private void resetRun() {
        path = List.of();
        ticks = 0;
        stuck = 0;
        reverse = 0;
        search = null;
        offBoat = 0;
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

    private void tick(Minecraft mc) {
        while (toggleKey.consumeClick()) {
            if (active) stop(mc, "Wyłączony.");
            else if (mc.player != null && mc.player.getVehicle() instanceof AbstractBoat) {
                goal = null;
                start("Włączony. Jadę przed siebie.");
            } else say("Najpierw wsiądź do łódki.");
        }
        if (!active) return;
        try {
            drive(mc);
        } catch (RuntimeException e) {          // błąd w jednym ticku nie może wyłączyć moda
            if (errors++ == 0) say("Błąd (działam dalej): " + e);
        }
    }

    private void drive(Minecraft mc) {
        if (mc.player == null || mc.level == null) { active = false; return; }
        if (!(mc.player.getVehicle() instanceof AbstractBoat boat)) {
            // chwilowe wypadnięcie z łódki (np. po zderzeniu): poczekaj do 3 s i wróć do jazdy
            keys(mc, false, false, false, false);
            if (++offBoat > 60) stop(mc, "Nie siedzisz w łódce, wyłączony.");
            return;
        }
        if (offBoat > 0) resetRun();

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
        if (ticks == 0)    // kierunek z ruchu łódki, a gdy stoi: tam, gdzie patrzysz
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
        stuck = (v < 0.05 && ticks > 60 && Math.abs(turnRate) < 0.5) ? stuck + 1 : 0;
        if (stuck > (touched ? 50 : 20)) { stuck = 0; reverse = 20; }

        // łódka zjechała z lodu (np. po uderzeniu): wróć do najbliższego lodu
        if (!free(mc, terrain, Mth.floor(pos.x), Mth.floor(pos.z), iceY)) {
            ticks++;
            int bx = 0, bz = 0;
            double bd = Double.MAX_VALUE;
            for (int r = 1; r <= 8 && bd == Double.MAX_VALUE; r++)
                for (int ox = -r; ox <= r; ox++) for (int oz = -r; oz <= r; oz++) {
                    if (Math.max(Math.abs(ox), Math.abs(oz)) != r) continue;
                    int qx = Mth.floor(pos.x) + ox, qz = Mth.floor(pos.z) + oz;
                    if (!free(mc, terrain, qx, qz, iceY)) continue;
                    double d = Math.hypot(qx + 0.5 - pos.x, qz + 0.5 - pos.z);
                    if (d < bd) { bd = d; bx = qx; bz = qz; }
                }
            if (bd != Double.MAX_VALUE) {
                double toIce = Mth.wrapDegrees((float) Math.toDegrees(
                        Math.atan2(-(bx + 0.5 - pos.x), bz + 0.5 - pos.z)) - yaw);
                keys(mc, Math.abs(toIce) < 50 && v < 0.6, false, toIce < -4 && turnRate > -8, toIce > 4 && turnRate < 8);
                return;
            }
        }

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

        // kierunek ogólny dla wyszukiwania trasy
        int near = 0;
        for (int i = 1; i < rx.length; i++)
            if (Math.hypot(rx[i] - pos.x, rz[i] - pos.z) < Math.hypot(rx[near] - pos.x, rz[near] - pos.z)) near = i;
        int ahead = Math.min(near + 10, rx.length - 1);
        double aimYaw = Math.toDegrees(Math.atan2(-(rx[ahead] - pos.x), rz[ahead] - pos.z));
        course += Mth.clamp(Mth.wrapDegrees((float) aimYaw - course), -6f, 6f);

        updateObstacles(mc, boat);

        // stoi (prawie) tyłem do trasy po zakręcie: najpierw obróć się w dobrą stronę
        double toAim = Mth.wrapDegrees((float) aimYaw - yaw);
        if (v < 0.2 && Math.abs(toAim) > 100) {
            keys(mc, false, false, toAim < 0 && turnRate > -8, toAim > 0 && turnRate < 8);
            lineY = iceY + 1.2;
            return;
        }

        // jeśli łódka już dotyka ściany, planuj z mniejszym zapasem, żeby mogła się wydostać
        curSafety = safety;
        if (!probe(mc, pos.x, pos.z, curSafety, iceY)) curSafety = 0.62;
        if (!probe(mc, pos.x, pos.z, curSafety, iceY)) curSafety = 0.4;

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
        var box = boat.getBoundingBox().inflate(160);
        for (AbstractBoat b : mc.level.getEntitiesOfClass(AbstractBoat.class, box, e -> e != boat))
            addObstacle(list, seen, b.getId(), b.getX(), b.getZ(), 0.6875, boat);
        for (var p : mc.level.getEntitiesOfClass(net.minecraft.world.entity.player.Player.class, box,
                e -> e != mc.player && e.getVehicle() == null))
            addObstacle(list, seen, p.getId(), p.getX(), p.getZ(), 0.3, boat);
        others.keySet().retainAll(seen);
        obstacles = list.toArray(new double[0][]);
    }

    private void addObstacle(List<double[]> out, Set<Integer> seen, int id, double x, double z, double half,
                             AbstractBoat me) {
        seen.add(id);
        double[] o = others.get(id);
        double vx = 0, vz = 0;
        if (o != null) {
            vx = 0.6 * o[2] + 0.4 * (x - o[0]);
            vz = 0.6 * o[3] + 0.4 * (z - o[1]);
            if (Math.hypot(vx, vz) > 4.5) { vx = 0; vz = 0; }       // teleport
        }
        others.put(id, new double[] { x, z, vx, vz });
        // ramki kolizji w grze są prostokątami równoległymi do osi; jeśli już się dotykamy,
        // karz tylko za dalsze zbliżanie, inaczej każdy ruch wyglądałby na uderzenie i mod by stanął
        double nominal = 0.6875 + half + 0.1;
        double cheb = Math.max(Math.abs(x - me.getX()), Math.abs(z - me.getZ()));
        double hard = Mth.clamp(cheb - 0.05, 0.2, nominal);
        out.add(new double[] { x, z, vx, vz, nominal, hard });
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
            double sn = Math.sin(rad), cs = Math.cos(rad);
            vx += -sn * f;
            vz += cs * f;
            double x0 = x, z0 = z;
            x += vx;
            z += vz;
            if (s != 0) soft += 0.06;                       // niepotrzebne skręcanie spowalnia
            int hit = hull(mc, x, z, iceY);
            if (hit != 2) {                                 // po drodze też sprawdzaj ściany (cienkie ściany przy dużej prędkości)
                int steps = (int) Math.min(6, Math.ceil(Math.hypot(vx, vz)));
                for (int k = 1; k < steps && hit != 2; k++) {
                    double fk = (double) k / steps;
                    if (!probe(mc, x0 + vx * fk, z0 + vz * fk, curSafety, iceY)) hit = 2;
                }
            }
            for (double[] o : obstacles) {                  // inne łódki i gracze: najmniejsza odległość na odcinku
                double ax = x0 - (o[0] + o[2] * t), az = z0 - (o[1] + o[3] * t);
                double bx = x - (o[0] + o[2] * (t + 1)), bz = z - (o[1] + o[3] * (t + 1));
                if (segInBox(ax, az, bx, bz, o[5])) hit = 2;
                else if (segInBox(ax, az, bx, bz, o[4] + 1.4)) { soft += 4.0; if (hit == 0) hit = 1; }
            }
            if (hit == 2) return rate(x, z, yaw) - 400 + 2 * t - soft;
            if (hit == 1) soft += 2.0;
        }
        return rate(x, z, yaw) - soft - 0.3 * Math.abs(yawRate);
    }

    /** Czy odcinek a-b (położenie względne łódek) przechodzi przez kwadrat o połowie boku h wokół początku układu. */
    private static boolean segInBox(double ax, double az, double bx, double bz, double h) {
        double t0 = 0, t1 = 1, dx = bx - ax, dz = bz - az;
        for (int axis = 0; axis < 2; axis++) {
            double a = axis == 0 ? ax : az, d = axis == 0 ? dx : dz;
            if (Math.abs(d) < 1e-9) {
                if (Math.abs(a) >= h) return false;
            } else {
                double u1 = (-h - a) / d, u2 = (h - a) / d;
                if (u1 > u2) { double tmp = u1; u1 = u2; u2 = tmp; }
                t0 = Math.max(t0, u1);
                t1 = Math.min(t1, u2);
                if (t0 > t1) return false;
            }
        }
        return true;
    }

    /** 0 = czysto, 1 = blisko przeszkody, 2 = uderzenie. Ramka łódki w grze nie obraca się z łódką. */
    private int hull(Minecraft mc, double x, double z, int y) {
        if (!probe(mc, x, z, curSafety, y)) return 2;
        return probe(mc, x, z, curSafety + 0.3, y) ? 0 : 1;
    }

    private boolean probe(Minecraft mc, double x, double z, double h, int y) {
        for (int i = 0; i < 8; i++)
            if (!free(mc, terrain, Mth.floor(x + LX[i] * h), Mth.floor(z + LZ[i] * h), y)) return false;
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

    /** Postęp po trasie, z karą za ustawienie łódki za bardzo bokiem lub tyłem do trasy. */
    private double rate(double x, double z, double yaw) {
        double p = progress(x, z);
        double off = Math.abs(Mth.wrapDegrees((float) (yaw - pYaw)));
        return p - 0.2 * Math.max(0, off - 35);
    }

    /** Ile trasy już pokonano w danym punkcie (z lekką karą za zjazd z trasy). */
    private double progress(double px, double pz) {
        int best = 0;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < rx.length; i++) {
            double dx = rx[i] - px, dz = rz[i] - pz, d = dx * dx + dz * dz;
            if (d < bd) { bd = d; best = i; }
        }
        int i0 = Math.max(0, best - 2), i1 = Math.min(rx.length - 1, best + 3);
        pYaw = Math.toDegrees(Math.atan2(-(rx[i1] - rx[i0]), rz[i1] - rz[i0]));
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
                // bez celu: wybierz miejsce najdalej na torze (długość drogi), a przód tylko rozstrzyga remisy
                double score = goal == null
                        ? n.len + 0.25 * (dx * fx + dz * fz)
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
                        double h = goal == null ? 0 : Math.hypot(goal[0] - x, goal[1] - z);
                        open.add(new Node(x, z, cost, cost + h, n, n.len + Math.hypot(ox, oz)));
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
