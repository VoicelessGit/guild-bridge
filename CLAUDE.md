# Guild Bridge

Bridges Hypixel guild chat and a Discord channel. Two programs:

- **Supervisor** (`supervisor/`): always running. Holds the ONLY Discord bot. Starts, stops and
  auto-restarts Minecraft (through HeadlessMc), watches for hangs, handles kicks, sends alert pings.
- **Mod** (`mod/`): Fabric client mod inside a real Minecraft client (HeadlessMc `-lwjgl`, parked in
  Hypixel limbo). Reads chat, reports location and disconnects, runs commands it is given.
  No Discord code, never sees the bot token.

They talk over a private TCP connection on 127.0.0.1 (core `Ipc`). The supervisor launches the game
with `-Dguildbridge.ipc.port` and `-Dguildbridge.ipc.secret` (random secret saved in `.ipc-secret`
and reused, so a new supervisor can reattach to a running game); the mod
connects, says hello with the secret, and sends a heartbeat every 20 s. Started any other way, the
mod stays idle.

## Why it is built this way

- Mineflayer and console clients reimplement the protocol and carry a known ban risk on Hypixel.
  A Fabric mod on the real client sends normal client traffic.
- Hypixel's public API does not expose guild chat, so reading chat in game is the only route.
- One bot that stays online even when the game is down, so `!start`/`!stop`/`!logs` always work and
  the status light is always accurate. Justin explicitly wanted one bot, not two.
- Never use a personal Discord account (self-botting breaks Discord ToS).

## Layout

```
core/        Plain Java (compiles at --release 21). All logic that can be tested without Minecraft or
             Discord: parsing, routing, filters, embeds, commands, IPC messages, disconnect kinds,
             alert limiting. JUnit 5. Compiled into BOTH the mod and the supervisor.
mod/         Fabric client mod (Java 25, Minecraft 26.2 unobfuscated, Mojang names). Thin.
supervisor/  Standalone app (targets Java 21), JDA bundled with Shadow -> guildbridge-supervisor.jar.
```

Rule: if a change can be tested without Minecraft or Discord, it goes in `core` with a test.

## Commands

- `./gradlew :core:test` logic tests
- `./gradlew :mod:build` -> `mod/build/libs/guildbridge-<mod_version>.jar` (version in gradle.properties)
- `./gradlew :supervisor:build` -> `supervisor/build/libs/guildbridge-supervisor.jar`
- Run: in the supervisor folder, `java -jar guildbridge-supervisor.jar` (needs Java 21+)
- GitHub Actions builds all three and uploads both jars.

## Supervisor folder

`guildbridge.json` (config, written with defaults on first run), `guildbridge-admins.txt`,
`guildbridge-welcomed.txt`, optional `guildbridge-filter.txt`, the HeadlessMc launcher
(`headlessmc-launcher*`, found automatically or set `headlessMcPath`), and `game-console.log`
(HeadlessMc output, appended), `.ipc-secret` (kept so a new supervisor can talk to a running game),
`.game.pid`, `update.sh` (written from the jar on start), `node-helper/` (networth/weight helper,
npm installs its libraries on first use; needs Node.js). The mod jars go in HeadlessMc's game folder
(`~/.minecraft/fabric-26.2/mods` on Linux, `%APPDATA%\.minecraft\fabric-26.2\mods` on Windows).
HeadlessMc must be logged in once interactively (`login`, `account select <name>`).

## Data flow

Game to Discord: mod `ChatRouter` -> `Ipc.event` -> supervisor `LoopGuard` (account from hello) ->
`DiscordEmbed.forEvent(event, filter)` (link filter, profanity filter, markdown escape) -> channel.
Welcome: announcement with `joinedMember` + `WelcomeTracker.firstTime` -> `Ipc.command(... gc welcome ...)`.

Discord to game: supervisor `MentionText` (pings as display names) -> `EmojiText` ->
`OutgoingSanitizer.toGuildCommands(name, text, filter, discordPrefix)` (one line, or two with (1/2) and
(2/2); longer is cut and gets ✂️) ->
`Ipc.command(id, cmd, checkRepeats=true, capture=false)` -> mod `GameSender.queueChat` (gap, last-3
repeat check) -> `sent`/`rejected` back (rejected -> ❌ reaction). Not connected -> ❌ right away.

Command replies (`!g online`, `!g top`, `!mc`): `capture=true`; mod `CommandCapture` collects
non-guild lines for 2.5 s after sending and returns `capture{id,text}`; supervisor replies with
`DiscordEmbed.response`. Busy -> `rejected{reason:busy}` -> ⏳. Members share a 10 s cooldown.

## Supervisor behavior

- Status light: Online "In limbo" / Idle "On Hypixel, not in limbo" / DND "Not on Hypixel" /
  Idle "Starting the game" / DND "Game stopped" / Idle "Restarting the game" /
  DND "Banned, auto-join paused". Offline only if the supervisor itself is down.
- Game process (`GameProcess`): runs `headlessmc launch fabric <ver> -lwjgl --jvm "<jvmArgs> -D...ipc..."`.
  Unexpected exit -> restart after `restartDelaySeconds`; 3 crashes in 15 min -> alert, wait 10 min.
  Stop asks the mod to quit (`stop` message -> `Minecraft.stop()`), then kills the process tree after 20 s.
- Watchdog: connected but no heartbeat for 2 min -> alert + restart. Running 5 min without the mod
  connecting -> alert + restart.
- Disconnects: mod `DisconnectWatcher` reads all text on `DisconnectedScreen` by reflection
  (title + Component fields + record components; 26.x is unobfuscated), falls back to a generic reason
  3 s after `DISCONNECT` if no screen explains it. Supervisor posts every disconnect with its real
  reason and classifies it (core `DisconnectKind`):
  - BANNED: pause auto-join until `!rejoin`, alert.
  - DUPLICATE_LOGIN: pause 10 min, alert.
  - LOGIN_FAILED: alert if 3+ in 30 min.
  - NETWORK / KICKED: rejoin normally; alert if 5+ disconnects in 30 min.
  - UNKNOWN: alert with the exact text (add a pattern + test in `DisconnectKind`).
- Outside limbo longer than `notInLimboAlertMinutes` -> alert. Discord permission failures -> alert
  (falls back to DMs when the channel itself cannot be used).
- Failed Discord posts during shutdown (JDA "Requester has been stopped") are not permission problems
  and raise no alert.
- Alerts: `alertPing` = user IDs or `role:<id>`. Only alerts can ping; everything else sends with
  mentions disabled. Same alert key pings at most once per `alertCooldownMinutes`.

## Bot commands (core `BotCommand`, never relayed)

Members: `!commands`/`!help`, `!version`, `!patch`, `!g online`, `!g top`, `!g top <1-10>`, plus the
profile and market commands below and the `/verify` and `/unlink` slash commands.
Admins (`guildbridge-admins.txt`, re-read on change): also `!say`, `!mc`, `!status`, `!uptime`,
`!start`, `!stop`, `!restart`, `!logs [1-50]`, `!rejoin`. Non-admins get ⛔.
Owner (`owner` in guildbridge.json, always an admin): `!admin add|remove <id or @mention>`, `!admin list`
(these edit guildbridge-admins.txt in place and keep hand-written lines and comments), `!links`,
`!unlink <@user|id|name>`, `/apikey <key>` (ephemeral; tests the key with Hypixel, then saves it to
guildbridge.json with `hypixelApiKeySetAt`).

## Profile and market commands (Phase 2, core `sb` package)

In game: typed in guild or officer chat, answered in the same chat in one line, never relayed to
Discord. In Discord: answered as an embed (see 0.3.x below).
Format `!command [arg] [user] [profile]`: arg is matched against the command's word list, a fruit
name is a profile, anything else is a player. No user = the sender. Item commands (`!bz`, `!ah`,
`!collection`) take free text; `!collection` peels a trailing player name if the rest is a known
collection. Spec list and parser: `PvCommands`; formatters: `PvFormat`, `MarketFormat`; level math:
`Levels` (tables from NEU repo, MIT, see THIRD_PARTY_LICENSES.txt). Tests run on a trimmed real
profile in core/src/test/resources/sb.
Supervisor side: `PvService` (fetch + format), `HypixelApi` (key from `hypixelApiKey`, caching,
rate limit), `NodeHelper` (networth via skyhelper-networth, weight via lilyweight/senitherweight),
`HelpPages` (Discord `!commands` with two buttons, gone after 30 s). Repeated in-game answers get
" (for <name>)" so Hypixel doesn't block them as duplicates.

## 0.3.x: Discord commands, linking, emoji, queue

- In-game commands wait in a FIFO queue (max 2 per player, `maxQueuedGameCommands` total) and are
  answered one at a time, `gameCommandGapSeconds` (7) apart. Discord profile commands answer right
  away (per-user `discordCommandCooldownSeconds`) as an embed; without a name they use the linked
  account, else ask for a name. Unlinked users get a /verify tip in the footer.
- Linking: `/verify <name>` (server slash command, ephemeral) issues a 6-char code (core `Verifier`,
  5 min, single use, new one replaces old). The player whispers it to the bridge; the mod emits
  `BridgeEvent.Whisper` ("From [RANK] Name: msg", never relayed); a matching code from that player
  links via core `LinkStore` (guildbridge-links.json, one-to-one, re-verify moves the link).
  `/unlink`; owner `!links`, `!unlink <@user|id|name>`. Needs applications.commands scope and the
  bridge account accepting private messages.
- Discord to game: `EmojiText` keeps single-BMP emoji as the symbol and turns the rest into
  :name: (emoji-datasource table in guildbridge/emoji.tsv).
- `!patch` (Discord) shows the newest section of guildbridge/changelog.md. Add a section per release.

## 0.3.4: API key upkeep, !election

- No production Hypixel key (application rejected), so the bot runs on development keys (3 days).
  `HypixelApi` turns a 403 / "Invalid API key" into `KeyRejectedException` and fires the "apikey"
  alert. A key set with `/apikey` gets a "apikey-expiring" alert 3 h before 72 h are up.
- `!election` (`MarketFormat.election`), Discord only (`PvCommands.discordOnly`; in game it is plain
  chat and gets relayed): all candidates, most votes first, vote share and perk titles, one per line.
  `!mayor` no longer has the `election` alias.

## 0.3.5: co-op members

- Hypixel keeps people who left a co-op in `members` (with `profile.deletion_notice`) and pending
  invites (`coop_invitation.confirmed` false). `SbProfile.currentMembers` skips both; use it for any
  co-op count or sum. `SbProfile.pick` ignores profiles the player left.
- `!bank` adds `Personal` (member `profile.bank_account`) on co-ops. Co-op bank (`banking.balance`)
  is missing when a member has the Banking API off. Solo profiles (0.3.7): the balance is in
  `bank_account` and `banking.balance` sits at 0, so solo `Bank` prefers `bank_account`.

## Updates without downtime

`update.sh` moves uploaded jars into place. Supervisor-only updates leave `.keep-game`, so the
shutdown hook detaches instead of stopping the game; the new supervisor reattaches via `.game.pid`
and the mod reconnects with the saved secret. Requires `KillMode=process` in the systemd unit
(supervisor/src/main/resources/deploy/guildbridge.service). Mod updates restart the game.

## Mod behavior

- Auto-join (`AutoJoin`): settings from the supervisor. Screen-independent: when not in a world and
  not connecting, `ConnectScreen.startConnecting`. Backoff from `autoJoinRetrySeconds` doubling to
  `autoJoinMaxRetrySeconds`, 5 s floor, reset on join. Pausable by the supervisor.
- Auto-join waits until the startup loading overlay is gone (read by reflection, 3 min fallback),
  then `firstJoinDelaySeconds` (60, from the supervisor) before the first join of a game run. Joining
  10 s after load on the e2-medium often gave a half-broken connection (Nov 28 logs); a join ~40 s
  later worked. Rejoins after a disconnect don't wait.
- Supervisor-only updates: upload ONLY guildbridge-supervisor.jar. A mod jar in ~ makes update.sh
  restart the game on purpose.
  Joining during resource loading left the connection half-broken on the slow server: incoming
  worked, nothing outgoing did, even our own disconnect.
- Limbo (`LimboTracker`): `/locraw` after every join/level change (3 s delay) and every 10 min,
  reply hidden via `ALLOW_GAME`; also recognizes Hypixel's own limbo/AFK chat lines. Unanswered
  /locraw: retry every 15 s (4 times) then every minute; after 2 misses assume a lobby and send
  `/limbo`; after 5 the connection is treated as stuck and the mod sends `stuck`, and the supervisor
  restarts the game (alert if twice in 30 min). Auto `/limbo` after `autoLimboDelaySeconds`,
  attempts at least 30 s apart, never stacked.
- `Minecraft.screen` and `getOverlay()` are not accessible in 26.x; screens are tracked via
  Fabric `ScreenEvents`. Fabric API 26.1 renamed `ClientWorldEvents` -> `ClientLevelEvents`.

## Moderation

- `ProfanityFilter`: severities 1 mild (not censored by default), 2 strong, 3 slurs and hate terms;
  `filterThreshold` default 2; both directions; same-length asterisks. Catches caps, leetspeak,
  stretched letters and common endings. A word marked `exact` only matches itself and its plural
  (for short slurs that start normal words, e.g. spic vs spicy). Justin reviewed the list (Nov 2026).
  A `guildbridge-filter.txt` next to the supervisor jar overrides the bundled list.
- `LinkFilter`: `[blocked link]`, both directions, always on.
- Attachments and stickers are never relayed (`[attachment]` / `[sticker]`).

## Hypixel chat formats (verified Nov 2026 unless noted)

```
Guild > [VIP+] ExamplePlayer [GM]: hi            Guild > BridgeBot: hey!
BridgeBot joined the guild!                   (ranked: [VIP] Name joined the guild!)
BridgeBot was kicked from the guild by [VIP+] ExamplePlayer!
You were kicked from the guild by ... / You joined NAME! / invites  -> bridge-side, handled
```
Announcement blocks sit between strikethrough bars (plain text: a long run of dashes).
Whispers to the bridge (for /verify): `From [MVP+] Name: message`.
Guild MOTD on login: a titled bar (`---- Guild: Message Of The Day ----`), the text, a closing bar.
Unverified: `Officer > ...`, exact /locraw limbo reply, the whisper format, ban texts.

## Discord setup

Bot tab: Message Content Intent ON, Public Bot OFF, token in `botToken`. Channel permissions for the
bot: View Channel, Send Messages, Embed Links, Add Reactions, Read Message History, Bypass Slowmode
(Manage Messages no longer bypasses slowmode since Feb 2026). Slowmode 5 to 10 s on the channel.

## Conventions

- NEVER let an exception escape a handler on the game thread (chat events, ticks, connection and
  screen events): Minecraft turns it into "Network Protocol Error" and disconnects. Every Fabric
  handler is wrapped. JDA throws synchronously on missing permissions, so every Discord call in the
  supervisor is wrapped too. Learned the hard way, Nov 2026.
- No em dashes in user-facing strings or docs.
- Secrets live only in the supervisor's `guildbridge.json`, never in git, never in the mod.
- No automation beyond chat relay, limbo upkeep and reconnecting.
- Bounded queues and windows everywhere; nothing grows without limit.
- When giving Justin file locations, give a ready-to-paste command that opens the file, not a bare path.
