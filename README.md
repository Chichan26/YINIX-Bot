<div align="center">
  <h1>YINIXNetwork</h1>
  <a href="https://github.com/realpeyaj/YINIX-Bot"><img src="https://tr7zw.github.io/uikit/social_buttons_icon/Github-Button-64.png" alt="GitHub" width="44" /></a>
  <br /><br />
  <p><strong>YINIXNetwork</strong> is an all-in-one Discord bridge, moderation, container protection, teleport, and AI assistant plugin for Paper and Folia 1.21+.</p>
</div>

<table>
  <tr>
    <td width="50%" valign="top">
      <strong>Bidirectional Cross-Chat &amp; Announcements</strong><br />
      Route Survival and Duels chat via cached Discord webhooks and schedule announcements with <code>/announce</code>.
    </td>
    <td width="50%" valign="top">
      <strong>Account Linking &amp; Alt Detection</strong><br />
      Verify Java and Floodgate/Bedrock accounts with one-time codes and monitor shared IPs via <code>/link</code> and <code>/alts</code>.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <strong>Moderation &amp; Ban Reviews</strong><br />
      Enforce chat, PM, sign, book, and anvil filters with warnings, mutes, and review queues using <code>/warn</code> and <code>/banreview</code>.
    </td>
    <td width="50%" valign="top">
      <strong>Yuna AI Assistant</strong><br />
      Answer in-game and Discord <code>@Yuna</code> questions with short-term memory and Google Search grounding in <code>yuna-knowledge.md</code>.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <strong>PDC Container Protection</strong><br />
      Protect chests, double chests, barrels, shulker boxes, and storage vehicles without database overhead across <code>Paper / Folia 1.21+</code>.
    </td>
    <td width="50%" valign="top">
      <strong>Folia-Safe Network Teleports</strong><br />
      Manage lobby, PvP, and persistent Survival return locations with countdown effects under <code>yinix.lobby</code>, <code>yinix.pvp</code>, and <code>yinix.survival</code>.
    </td>
  </tr>
</table>

<details>
<summary><strong>Quick Setup (Paper / Folia)</strong></summary>

<br />

**Requirements:** Paper or Folia `1.21.4+`, Java `25`, optional `Floodgate` and `LuckPerms`.

1. Drop `YINIXNetwork-<version>.jar` into your server's `plugins/` folder and restart.
2. Copy `plugins/YINIXNetwork/secrets.example.yml` to `secrets.yml` (or set `YINIX_DISCORD_TOKEN`, `YINIX_IP_HMAC_KEY`, `YINIX_AI_API_KEY`, `YINIX_DB_PASSWORD`), edit `config.yml`, and run `/yinix reload`.
3. Run `/yinix status` in-game or `/status` in Discord to verify database and bot connectivity.

*Supports SQLite (WAL mode) by default and MariaDB via `database.type: mariadb`. All player and Discord text is editable in `messages.yml` and `discord-messages.yml`.*

</details>

<details>
<summary><strong>Commands</strong></summary>

<br />

| Command | Description | Permission |
| :--- | :--- | :--- |
| `/yinix <status\|reload\|preview\|debugmsg>` | Check health, reload configs/messages, or preview keys | `yinix.admin` |
| `/link [confirm\|deny]` | Link a Java or Bedrock account with Discord | `yinix.link` |
| `/unlink [player]` | Unlink your account or another player's account | `yinix.unlink` / `yinix.unlink.others` |
| `/warn <add\|view\|remove\|clear>` | Manage or view player warnings | `yinix.warn.manage` |
| `/mute <player> [duration] [reason]` | Mute a player (supports `10m`, `2h`, `7d`, `perm`) | `yinix.mute` |
| `/unmute <player>` | Remove an active mute | `yinix.mute` |
| `/banreview` | Open the pending ban review GUI | `yinix.banreview` |
| `/chest <public\|private\|trust\|untrust\|info\|override>` | Manage container ownership and access | `yinix.chest` / `yinix.chest.override` |
| `/alts <check\|allow\|remove>` | Inspect shared-IP matches and manage allowlists | `yinix.alts` |
| `/setlobby <lobby\|pvp> [confirm]` | Save the Lobby or PvP teleport location | `yinix.setlobby` |
| `/lobby`, `/survival`, `/pvp` | Teleport between Lobby, Survival, and PvP | `yinix.lobby` / `yinix.survival` / `yinix.pvp` |

**Discord Slash Commands:** `/announce <create|list|cancel>`, `/link <code>`, `/config <setting> <channel>`, `/status`

</details>

<br />

<p align="center">
  <a href="https://github.com/realpeyaj/YINIX-Bot/blob/main/BUILD.md"><img src="https://img.shields.io/badge/Build-Instructions-7C4DFF?style=for-the-badge&logo=gradle&logoColor=white&labelColor=141816" alt="Build Instructions" /></a>
</p>
