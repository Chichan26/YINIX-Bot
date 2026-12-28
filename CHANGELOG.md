# Changelog

## [1.4.16] - 2026-12-28
### Fixed
- Fixed double-chest hopper/minecart draining exploit, double-chest `/chest` desync, projectile/environmental storage-vehicle destruction, and off-hand theft double-counting in `ContainerProtectionService`.
- Fixed `/setlobby` silently skipping `executeUpdate()`, wired `/pvp`, unified teleport destination safety checks, flushed Survival locations on shutdown, and gated verbose teleport logs behind `join-teleport.debug`.
- Fixed `ModerationService` pending ban-review lookup (`status = 'PENDING'`), in-memory mute clearing on `/warn clear`, async `/banreview` GUI construction, deprecated `BanList` and `BookMeta#getPages` calls, `/mute` custom durations and multi-word reasons, expanded PM filtering, and Scunthorpe false positives in `ChatFilter`.
- Fixed `CrossChatService` calling `retrieveWebhooks()` per message, unlinked Discord users bypassing the chat filter, phantom Survival join embeds when `join-teleport.enabled` is true, and IO executor shutdown leaks.
- Fixed MariaDB schema and upsert compatibility (`survival_locations`, `teleport_locations`, `ip_hashes`, `yuna_memory`) and explicit migration rollback.
- Made `ConfigManager` reloads thread-safe, moved `/yinix status` DB checks async, fixed `/yinix preview discord:<key>`, added `/yinix` tab completion, and wired previously unused `linking.*`, `protection.*`, `alts.*`, and `yuna.*` config keys.
- Fixed Link Account panel duplication on restart, literal `\\n` alt alerts, invalid announcement schedule delays publishing immediately, and `discord.guild-id` scoping in `DiscordCommandRegistry`.

### Added
- Upgraded Yuna AI with Gson parsing, `x-goog-api-key` header, 429/timeout grounding retries, domain filtering, custom `yuna.base-url`, channel allow/block lists, `yinix.yuna.bypass`, Discord reply-threading + typing indicator, private in-game error routing, cross-platform + reply-chain persistent `yuna_memory` with daily cleanup, `@Yuna forget`, and token-efficiency caps/caching.
- Added Discord `/status`, `/announce create|list|cancel`, optional linked Discord role sync, and `/alts check|remove`.
- Added GitHub Actions CI, real SQLite `DatabaseManagerTest` migration coverage, expanded unit tests, and updated `README.md` / `BUILD.md`.

## [1.4.11] - 2026-12-20
### Added
- Added `/pvp` and `/survival`, additive Survival last-location storage, world-change/quit/respawn persistence, and Folia-safe destination checks. `/autojoin` remains out of scope.
- MariaDB migration behavior is untested.

## [1.4.10] - 2026-12-20
### Fixed
- Moved cross-world lobby safety checks to the destination region scheduler on Folia, preventing region-thread violations for join teleports and `/lobby`.
- Verification now targets the current `build/libs` artifact by version instead of reporting an older release filename. MariaDB migration support remains untested.

## [1.4.9] - 2026-12-20
### Added
- Added persisted lobby and PvP location storage, `/setlobby lobby|pvp`, and `/lobby` with Folia-safe async teleporting and a configurable 3-second cooldown.
- Join placement now prefers the saved lobby location and falls back to the configured lobby world spawn; unsafe saved locations are rejected. Essentials remains unchanged; use `/setspawn` separately if `/spawn` should match.
- Added `teleport_locations` as an additive migration only. MariaDB execution is untested.
- Shadow output now goes to `build/libs`; release copying is a separate, non-overwriting packaging step. `/setlobby` always includes the Essentials `/setspawn` reminder for lobby locations and adds an unsafe-location warning when applicable.

## [1.4.8] - 2026-12-20
### Added
- Added configurable delayed YINIX lobby placement on join with Folia entity scheduling, teleportAsync, one retry, startup world validation, and admin join-debug tracing.
- Added lobby `lobby`, PvP destination `pvplobby`, and Survival worlds `world`, `world_nether`, and `world_the_end` to the configuration.
- Test build default: `join-teleport.debug: true` to capture the first join ordering test. Turn it off after the test.

## [1.4.7] - 2026-12-20
### Fixed
- Corrected warning migration cleanup to keep the newest pending review, mark older duplicates SUPERSEDED without deletion, drop the invalid all-status index, and create a SQLite partial unique index for PENDING reviews only.
- Made the migration idempotent, transactional, rollback-safe, and compatible with V1, fresh databases, and previously bad-indexed databases.
- Added a MariaDB generated-column alternative for pending-review uniqueness; MariaDB support is explicitly UNTESTED and fails with a clear migration error if unsupported.
- Fixed the `link.already-player` required-placeholder mismatch; no other required/default message mismatches were found.

## [1.4.6] - 2026-12-20
### Added
- Added `/warn remove` and confirmed `/warn clear` revocation flows with separate permissions, 30-second confirmation, revocation metadata, staff-visible revoked history, audit entries, and ladder-mute source tracking.
- Added database migration V2 for warning revoke reasons, mute sources, and one pending ban review per player.

## [1.4.5] - 2026-12-20
### Added
- Added the editable original Yuna persona, configurable enable/emoticon settings, atomic persona reload, prompt-size and response-time diagnostics, and final output safety screening with one neutral retry.
- Added adversarial Yuna personality tests while preserving the existing cooldown, daily quota, chat-filter, mention-stripping, and official-message paths.

## [1.4.4] - 2026-12-20
### Fixed
- Fixed `/warn` permission and usage handling, cached Java/Floodgate player resolution, manual warning attribution, audit logging, offline join notices, and tab completion.
- Manual warnings default to no ladder mute; automated filter and theft warning behavior remains unchanged.
- Added `yinix.warn.exempt` and optional LuckPerms weight comparison. A target with that exemption or a higher LuckPerms weight cannot be manually warned.

## [1.4.3] - 2026-12-20
### Fixed
- Render public `{name}` catalog placeholders through literal MiniMessage resolvers so Minecraft messages no longer expose raw braces.
- Reject placeholders inside MiniMessage tag attributes and keep adversarial player, evidence, AI, and mention text unformatted.
- Add admin-only `/yinix debugmsg <key>` and renderer tests covering bundled defaults and hostile values.

## [1.4.2] - 2026-12-18
### Fixed
- Repair legacy `<name>` and `(name)` message tokens only when the token matches a known placeholder for that message, with per-file backup and changed-key logging.
- Validate the real packaged JAR message resources, including Yuna's reply wrapper, with sample substitutions and leftover-token checks.
- Log startup repair totals without message content, keep malformed or unbackable files unchanged, and fall back to defaults when runtime messages contain raw or unknown placeholders.

## [1.4.1] - 2026-12-18
### Fixed
- Back up and repair known legacy angle-bracket placeholders in 1.4.0 messages.yml/config.yml values without changing unrelated message entries; leave malformed files untouched and prefer an existing catalog entry over a duplicate legacy config value.
- Show explicit warning expiration and mute-end date/time values in a configurable time zone, and explain that an approved fourth-offense ban review applies a ban.
- Reject unknown or unresolved catalog placeholders with a logged default fallback, separate the fourth-offense review notice onto its own line, and use one configured `/alts` usage entry.
- Test all bundled message placeholders and configured warning date formatting.

## [1.4.0] - 2026-12-18
### Added & Changed
- Added editable Minecraft and Discord message catalogs, safe MiniMessage placeholders, command previews, asynchronous reload, additive updates, and backed-up legacy message migrations.
- Added catalog validation for required placeholders, Discord component length limits, and fallback to last-good catalogs when YAML parsing fails.
- Migrated player-facing text, Discord embeds/forms/buttons/command descriptions, and Yuna fixed replies into the catalogs.

## [1.3.1] - 2026-12-18
### Fixed
- Build plugin output with the Shadow task so project classes receive dependency relocations and runtime libraries remain bundled.
- Disable the thin `jar` task and verify required JDA, Hikari, SQLite, and MariaDB classes plus relocated Hikari linkage before a build succeeds.

## [1.3.0] - 2026-12-18
### Added & Fixed
- Configurable warning notices, expiry and mute ladder; warning counts follow persisted records and admin staff are alerted when warning saves fail.
- Serialized per-player offense counting and duplicate ban-review prevention; theft warnings remain non-muting.
- Configurable themed Survival/Duels cross-chat embeds and webhook chat with mention suppression, fallback bot relays, cached asynchronous head lookups and permission checks.
- Config defaults merge into existing server configs without replacing existing values.

## [1.2.0] - 2026-12-17
### Added
- Native Gemini API Grounding with Google Search (`GeminiGroundingProvider`) for Discord `@Yuna` current-info questions when `yuna.web-search.enabled: true`.
- Displays source links (`groundingChunks`) and Google Search suggestion links (`webSearchQueries`) as required by Google's terms, with per-user and server-wide daily limits and safe fallback.

## [1.1.2] - 2026-12-17
### Fixed
- Read `yuna.daily-quota` from `config.yml` (default `0`, disabling the per-player daily message limit).

## [1.1.1] - 2026-12-17
### Fixed
- Read `yuna.cooldown-seconds` from `config.yml` (setting `0` now disables the cooldown).

## [1.1.0] - 2026-12-17
### Added & Changed
- Added `yuna.provider: gemini` routing (`https://generativelanguage.googleapis.com/v1beta/openai/chat/completions`) and defaulted to `gemini-2.5-flash`.
- Added `yuna.allow-general-answers` (`true`/`false`) and tiered Yuna instructions (strictly knowledge-file-only for server rules/commands/events/Duels, general Minecraft/casual chat when enabled, safe refusals, and always included even when no knowledge section matches).

## [1.0.7] - 2026-12-17
### Added & Fixed
- Added non-blocking `429` / timeout retry-once (skipping early retry if `retry-after > 5s` and replying that Yuna is busy).
- Added safe AI diagnostics (model, HTTP status, response time, token usage, rate-limit headers, truncated error body; no message content or API keys).
- Added ignored-mention logging, player cooldown feedback, live `config.yml` model check, and startup Discord channel permission checks for Yuna.

## [1.0.6] - 2026-12-17
### Fixed
- Support both Discord Text Channels and Announcement/News Channels (`GuildMessageChannel`) in `AnnouncementService`, with error logging if the channel is missing or lacks permissions.

## [1.0.5] - 2026-12-17
### Fixed
- Prevent `InsufficientPermissionException` in `AccountLinkingService.registerDiscord` from aborting registration of Yuna, Moderation, and Discord slash commands (`/config`, `/announce`, `/link`).

## [1.0.4] - 2026-12-17
### Added
- Optional Yuna web search (`yuna.web-search` in `config.yml`) with per-player and server-wide daily limits, domain allow/exclude config, and safe fallback.
- Section-based `yuna-knowledge.md` matching (top 2–3 matching `##` sections + `## When Yuna Does Not Know`).

## [1.0.3] - 2026-12-17
### Fixed
- Updated default Groq model to `llama-3.3-70b-versatile` (fixing HTTP 404) and read `yuna.model` / `yuna.provider` from `config.yml`.

## [1.0.2] - 2026-12-17
### Fixed
- Batch-register `/announce`, `/link`, and `/config` on all connected Discord guilds via `guild.updateCommands()` so they appear immediately even when `discord.guild-id` is blank.
- Trigger Yuna in Discord on `@yuna` or `@YINIX Network` bot mention, relay in-game Yuna replies to Discord cross-chat, and log AI API errors to console.

## [1.0.1] - 2026-12-17
### Fixed & Changed
- Wait for `jda.awaitReady()` on startup and register slash commands on `discord.guild-id` so commands appear immediately.
- Added Discord `/config <setting> <channel>` admin slash command to configure channel IDs from Discord.
- Fixed `@Yuna` to respond in-game even without Discord channel IDs configured, and in Discord across any guild channel.
- Added **Link Account** button + username modal in `discord.channels.link-account` that sends `/link confirm|deny` to the online player in-game.

## [1.0.0] - 2026-12-17
### Added
- **Step 1 (Announcements):** Discord `/announce` slash command + modal with 8 configurable categories, scheduling, Discord timestamps, role ping whitelist, and optional in-game broadcast.
- **Step 2 (Cross-Chat):** Bidirectional Survival & Duels world-routed chat, join/leave/death relay, mass-mention & formatting stripping, outbound rate-limited queue.
- **Step 3 (Account Linking):** `/link`, `/link confirm|deny`, `/unlink`, Discord `/link <code>` with rate limiting, Java & Floodgate/Bedrock UUID support.
- **Step 4 (Alt Detection):** Keyed HMAC-SHA256 IP hashing (secret outside DB), admin alerts, household allowlist (`/alts allow`), and 90-day retention purge.
- **Step 5 (Yuna Assistant):** `@Yuna` in-game & Discord powered by Groq (`OpenAiCompatProvider`), `yuna-knowledge.md`, 30s cooldown, 15/day quota, response cache, and safe fallback.
- **Step 6 (Moderation):** Multi-language `ChatFilter` with allowlist, 4-step warning/mute/ban-review ladder, Discord Approve/Reject buttons & `/banreview` GUI, connected to Cross-Chat and Yuna.
- **Step 7 (Container Protection):** PDC-backed protection for chests, barrels, shulkers (persisting on break/re-place), dispensers, droppers, chest minecarts & chest boats; public hoppers blocked from pulling private containers; 3-in-10m theft warnings.

## [0.1.0] - 2026-12-17
### Added
- Step 0 Foundation: Folia-compatible Gradle Shadow project (`YINIXNetwork-0.1.0.jar`), DB schema, JDA lifecycle, and `/yinix` command.
