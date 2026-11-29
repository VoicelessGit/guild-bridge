package com.guildbridge.supervisor;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** guildbridge.json next to the supervisor jar. Written with defaults on first run. */
final class SupervisorConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    // --- Discord ---
    String botToken = "";
    String channelId = "";
    String discordPrefix = "[Discord]";
    // Your Discord user ID. The owner is always an admin and is the only one who can use
    // !admin add/remove/list. Blank = nobody can manage admins from Discord.
    String owner = "";

    // --- In-game commands (!sb, !skill, !bz ...) ---
    // Free personal key from https://developer.hypixel.net. Needed for profile commands.
    // Change it from Discord with the owner-only /apikey command.
    volatile String hypixelApiKey = "";
    // When /apikey last set the key (ms). Development keys last 3 days; the bot warns before then.
    // 0 = unknown (set by hand), no warning.
    volatile long hypixelApiKeySetAt = 0;
    // In game, answers go out one at a time this far apart; commands asked meanwhile wait in line.
    int gameCommandGapSeconds = 7;
    int maxQueuedGameCommands = 10;
    // In Discord, how often one person can use a profile command.
    int discordCommandCooldownSeconds = 3;
    // What !commands says in game.
    String commandsHint = "Full command list: type !commands in our Discord's bridge channel.";
    // Time zone for dates in !version.
    String timeZone = "America/New_York";

    // --- Guild features ---
    boolean welcomeEnabled = true;
    String welcomeMessage = "Welcome to the guild, {name}!";
    int filterThreshold = 2;

    // --- In-game behavior (sent to the mod when it connects) ---
    String autoJoinServer = "mc.hypixel.net";
    int autoJoinRetrySeconds = 10;
    int autoJoinMaxRetrySeconds = 300;
    boolean autoLimbo = true;
    int autoLimboDelaySeconds = 5;
    // After the game finishes loading, wait this long before the first join. Joining right away on
    // the slow server often left the connection half-broken (Hypixel ignored everything we sent).
    int firstJoinDelaySeconds = 60;
    long gameSendGapMillis = 1500;

    // --- Alerts ---
    // Who to ping for real problems: Discord user IDs, or "role:<role id>" for a role.
    List<String> alertPing = new ArrayList<>();
    int alertCooldownMinutes = 30;
    int notInLimboAlertMinutes = 5;

    // --- Game process ---
    // Path to the HeadlessMc launcher. Blank = look for headlessmc-launcher* next to this jar.
    String headlessMcPath = "";
    String minecraftVersion = "26.2";
    String jvmArgs = "-Xms512M -Xmx1536M -Djava.net.preferIPv4Stack=true";
    // Blank = the default HeadlessMc game folder for this OS.
    String gameLogPath = "";
    boolean autoStartGame = true;
    int restartDelaySeconds = 30;
    int ipcPort = 25599;

    boolean isOwner(String userId) {
        return userId != null && owner != null && owner.strip().matches("\\d{15,25}")
                && owner.strip().equals(userId.strip());
    }

    boolean isComplete() {
        return botToken != null && !botToken.isBlank()
                && channelId != null && channelId.strip().matches("\\d{15,25}");
    }

    static SupervisorConfig load(Path file) throws IOException {
        SupervisorConfig c = null;
        if (Files.exists(file)) c = GSON.fromJson(Files.readString(file), SupervisorConfig.class);
        if (c == null) c = new SupervisorConfig();
        if (c.alertPing == null) c.alertPing = new ArrayList<>();
        if (c.hypixelApiKey == null) c.hypixelApiKey = "";
        if (c.commandsHint == null) c.commandsHint = new SupervisorConfig().commandsHint;
        if (c.timeZone == null) c.timeZone = "America/New_York";
        if (c.owner == null) c.owner = "";
        // Rewrite so new settings appear in the file with their defaults.
        Files.writeString(file, GSON.toJson(c));
        return c;
    }

    /** Writes the current settings back to the file (used by /apikey). */
    synchronized void save(Path file) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, GSON.toJson(this));
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /** The HeadlessMc launcher to run. */
    Path headlessMc(Path dir) {
        if (headlessMcPath != null && !headlessMcPath.isBlank()) return Path.of(headlessMcPath);
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().startsWith("headlessmc-launcher"))
                    .filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().matches(".*\\.(zip|tar|gz|txt|log)$"))
                    // Prefer a native launcher over the jar when both are present.
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString().endsWith(".jar")))
                    .findFirst().orElse(dir.resolve("headlessmc-launcher"));
        } catch (IOException e) {
            return dir.resolve("headlessmc-launcher");
        }
    }

    /** The game's latest.log, for !logs. */
    Path gameLog() {
        if (gameLogPath != null && !gameLogPath.isBlank()) return Path.of(gameLogPath);
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String home = System.getProperty("user.home");
        Path mc;
        if (os.contains("win")) {
            mc = Path.of(System.getenv().getOrDefault("APPDATA", home), ".minecraft");
        } else if (os.contains("mac")) {
            mc = Path.of(home, "Library", "Application Support", "minecraft");
        } else {
            mc = Path.of(home, ".minecraft");
        }
        return mc.resolve("fabric-" + minecraftVersion).resolve("logs").resolve("latest.log");
    }
}
