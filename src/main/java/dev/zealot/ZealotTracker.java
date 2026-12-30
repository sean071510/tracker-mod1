package dev.zealot;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ZealotTracker implements ClientModInitializer {
    static class Config { int pity = 0, pityMax = 400, x = 5, y = 40; boolean hud = true; }

    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
    // item id -> display name
    private static final Map<String, String> DROPS = new LinkedHashMap<>();
    static {
        DROPS.put("SUMMONING_EYE", "Summoning Eye");
        DROPS.put("ENCHANTED_ENDER_PEARL", "Enchanted Ender Pearl");
        DROPS.put("ENDER_PEARL", "Ender Pearl");
        DROPS.put("END_HELMET", "Ender Helmet");
        DROPS.put("END_CHESTPLATE", "Ender Chestplate");
        DROPS.put("END_LEGGINGS", "Ender Leggings");
        DROPS.put("END_BOOTS", "Ender Boots");
    }
    private static final Pattern SACK_LINE = Pattern.compile("\\+([\\d,]+) (.+?) \\(");

    private final Gson gson = new Gson();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("zealot-tracker.json");
    private Config cfg = new Config();
    private final Map<String, Double> prices = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newHttpClient();

    private final String[] pieceIds = new String[4];
    private final int[] pieceKills = new int[4];
    private final int[] shownKills = {-1, -1, -1, -1};
    private Map<String, Integer> lastInv;

    private final Map<String, Integer> gained = new HashMap<>();
    private int kills, specials, ticks;
    private long activeMs, lastKillAt, lastTickAt, lastPriceAt;
    private boolean inZone, force;

    @Override
    public void onInitializeClient() {
        load();
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> { if (!overlay) chat(msg); });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("zealot-tracker", "hud"), (g, delta) -> render(g));
        ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(ClientCommands.literal("zt")
            .then(ClientCommands.literal("reset").executes(c -> {
                gained.clear(); kills = specials = 0; activeMs = lastKillAt = 0;
                c.getSource().sendFeedback(Component.literal("Session reset (pity kept)."));
                return 1; }))
            .then(ClientCommands.literal("hud").executes(c -> { cfg.hud = !cfg.hud; save(); return 1; }))
            .then(ClientCommands.literal("force").executes(c -> {
                force = !force;
                c.getSource().sendFeedback(Component.literal("Track anywhere: " + force));
                return 1; }))
            .then(ClientCommands.literal("pity").then(ClientCommands.argument("kills", IntegerArgumentType.integer(0))
                .executes(c -> { cfg.pity = IntegerArgumentType.getInteger(c, "kills"); save(); return 1; })))
            .then(ClientCommands.literal("pitymax").then(ClientCommands.argument("kills", IntegerArgumentType.integer(1))
                .executes(c -> { cfg.pityMax = IntegerArgumentType.getInteger(c, "kills"); save(); return 1; })))
            .then(ClientCommands.literal("move").then(ClientCommands.argument("x", IntegerArgumentType.integer(0))
                .then(ClientCommands.argument("y", IntegerArgumentType.integer(0)).executes(c -> {
                    cfg.x = IntegerArgumentType.getInteger(c, "x");
                    cfg.y = IntegerArgumentType.getInteger(c, "y");
                    save(); return 1; }))))));
    }

    private void tick(Minecraft mc) {
        long now = System.currentTimeMillis();
        long step = lastTickAt == 0 ? 0 : now - lastTickAt;
        lastTickAt = now;
        if (mc.player == null || mc.level == null || !onHypixel(mc)) {
            inZone = false; lastInv = null; Arrays.fill(pieceIds, null);
            return;
        }
        // Timer only runs within 2 minutes of your last kill
        if (lastKillAt != 0 && now - lastKillAt < 120_000) activeMs += step;
        if (++ticks % 20 == 0) {
            inZone = force || inZealotArea(mc);
            if (ticks % 200 == 0) save();
        }
        if (now - lastPriceAt > 300_000) { lastPriceAt = now; fetchPrices(); }
        readArmor(mc, now);
        readInventory(mc);
    }

    private static boolean onHypixel(Minecraft mc) {
        var server = mc.getCurrentServer();
        return server != null && server.ip.toLowerCase(Locale.ROOT).contains("hypixel");
    }

    private static CompoundTag tag(ItemStack stack) {
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data == null ? new CompoundTag() : data.copyTag();
    }

    private void readArmor(Minecraft mc, long now) {
        int gain = 0;
        for (int i = 0; i < 4; i++) {
            CompoundTag t = tag(mc.player.getItemBySlot(ARMOR[i]));
            if (!t.getStringOr("id", "").endsWith("FINAL_DESTINATION_" + new String[]{"HELMET", "CHESTPLATE", "LEGGINGS", "BOOTS"}[i])) {
                pieceIds[i] = null; shownKills[i] = -1;
                continue;
            }
            String id = t.getStringOr("uuid", t.getStringOr("id", ""));
            int count = t.getIntOr("eman_kills", 0);
            if (id.equals(pieceIds[i])) gain = Math.max(gain, count - pieceKills[i]);
            pieceIds[i] = id;
            pieceKills[i] = shownKills[i] = count;
        }
        // Max across pieces, so one kill is not counted four times
        if (gain > 0 && gain <= 100 && inZone) {
            kills += gain;
            cfg.pity += gain;
            lastKillAt = now;
        }
    }

    private void readInventory(Minecraft mc) {
        // Skip while a chest, bazaar, storage etc. is open
        if (!inZone || mc.player.containerMenu != mc.player.inventoryMenu) { lastInv = null; return; }
        Map<String, Integer> counts = new HashMap<>();
        var inv = mc.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) count(counts, inv.getItem(i));
        count(counts, mc.player.containerMenu.getCarried());
        if (lastInv != null) {
            counts.forEach((id, n) -> {
                int diff = n - lastInv.getOrDefault(id, 0);
                if (diff > 0) gained.merge(id, diff, Integer::sum);
            });
        }
        lastInv = counts;
    }

    private static void count(Map<String, Integer> counts, ItemStack stack) {
        if (stack.isEmpty()) return;
        String id = tag(stack).getStringOr("id", "");
        if (DROPS.containsKey(id)) counts.merge(id, stack.getCount(), Integer::sum);
    }

    private void chat(Component msg) {
        String text = msg.getString().replaceAll("§.", "").trim();
        if (text.equals("A special Zealot has spawned nearby!")) {
            specials++;
            cfg.pity = 0;
            save();
        } else if (text.startsWith("[Sacks]") && inZone) {
            Set<String> hovers = new HashSet<>();
            collectHovers(msg, hovers);
            for (String hover : hovers) {
                Matcher m = SACK_LINE.matcher(hover.replaceAll("§.", ""));
                while (m.find()) {
                    for (var drop : DROPS.entrySet()) {
                        if (drop.getValue().equals(m.group(2).trim()))
                            gained.merge(drop.getKey(), Integer.parseInt(m.group(1).replace(",", "")), Integer::sum);
                    }
                }
            }
        }
    }

    private static void collectHovers(Component c, Set<String> out) {
        if (c.getStyle().getHoverEvent() instanceof HoverEvent.ShowText show) out.add(show.value().getString());
        for (Component child : c.getSiblings()) collectHovers(child, out);
    }

    private static boolean inZealotArea(Minecraft mc) {
        Scoreboard board = mc.level.getScoreboard();
        Objective side = board.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (side == null) return false;
        for (PlayerScoreEntry entry : board.listPlayerScores(side)) {
            PlayerTeam team = board.getPlayersTeam(entry.owner());
            if (team == null) continue;
            String line = (team.getPlayerPrefix().getString() + team.getPlayerSuffix().getString())
                .replaceAll("§.", "").toLowerCase(Locale.ROOT);
            if (line.contains("dragon's nest") || line.contains("zealot bruiser")) return true;
        }
        return false;
    }

    private void fetchPrices() {
        var request = HttpRequest.newBuilder(URI.create("https://api.hypixel.net/v2/skyblock/bazaar")).build();
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenAccept(res -> {
            if (res.statusCode() != 200) return;
            JsonObject products = JsonParser.parseString(res.body()).getAsJsonObject().getAsJsonObject("products");
            for (String id : DROPS.keySet()) {
                if (products.has(id))
                    prices.put(id, products.getAsJsonObject(id).getAsJsonObject("quick_status").get("sellPrice").getAsDouble());
            }
        }).exceptionally(e -> null);
    }

    private void render(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        if (!cfg.hud || mc.player == null || !onHypixel(mc) || !(inZone || kills > 0)) return;
        double profit = 0;
        for (var e : gained.entrySet()) {
            // Ender armor is valued at NPC price
            double each = e.getKey().startsWith("END_") ? 10_000 : prices.getOrDefault(e.getKey(), 0.0);
            profit += each * e.getValue();
        }
        double hours = activeMs / 3_600_000.0;
        boolean ready = activeMs > 60_000;
        long secs = activeMs / 1000;

        List<String> lines = new ArrayList<>();
        lines.add("§5§lZealot Tracker" + (inZone ? "" : " §7(out of zone)"));
        lines.add(String.format("§fTime: §b%d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60));
        lines.add(String.format("§fProfit: §6%,.0f", profit) + (prices.isEmpty() ? " §7(loading prices)" : ""));
        lines.add("§fProfit/hr: §6" + (ready ? String.format("%,.0f", profit / hours) : "..."));
        lines.add("§fKills: §a" + kills + (ready ? String.format(" §7(%,.0f/hr)", kills / hours) : ""));
        lines.add("§fSpecials: §d" + specials + " §fEyes: §d" + gained.getOrDefault("SUMMONING_EYE", 0));
        lines.add("§fPity: §e" + cfg.pity + "/" + cfg.pityMax + " §7(" + Math.max(0, cfg.pityMax - cfg.pity) + " left)");
        String[] names = {"Helmet", "Chest", "Legs", "Boots"};
        boolean any = false;
        for (int i = 0; i < 4; i++) {
            if (shownKills[i] < 0) continue;
            any = true;
            lines.add(String.format("§7FD %s: §f%,d", names[i], shownKills[i]));
        }
        if (!any) lines.add("§cWear Final Destination to count kills");

        int y = cfg.y;
        for (String line : lines) {
            g.text(mc.font, line, cfg.x, y, 0xFFFFFFFF, true);
            y += 10;
        }
    }

    private void load() {
        try {
            if (Files.exists(file)) cfg = Objects.requireNonNullElseGet(gson.fromJson(Files.readString(file), Config.class), Config::new);
        } catch (Exception e) { cfg = new Config(); }
    }

    private void save() {
        try { Files.writeString(file, gson.toJson(cfg)); } catch (Exception ignored) { }
    }
}
