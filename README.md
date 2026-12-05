# BedrockGuard

Anti-cheat for **Bedrock players** joining a Paper/Leaf/Folia server through **Geyser**.

Java anti-cheats (like GuardAC) false-flag Bedrock players because Geyser forwards their
movement in batches. BedrockGuard:

1. Detects Bedrock players (Geyser API, Floodgate API, or an optional name prefix).
2. Gives them GuardAC's `guardac.bypass` permission while they are online (configurable list),
   so the Java anti-cheat leaves them alone. Java players are not touched.
3. Runs its own checks with limits tuned for Bedrock:

| Check | Flags when | Action |
|---|---|---|
| Speed | over `max-bps` (9.5 b/s) for 2 one-second windows in a row (Speed effect & ice allowed) | setback |
| Fly | 30+ moves in the air without falling, nowhere near blocks/ladders/liquids | setback |
| Reach | hit from more than `max-reach` (5.2) blocks | cancel hit |
| AutoClicker | more than `max-cps` (16) hits per second | cancel hit |

Checks skip creative/spectator, flying, gliding, vehicles, riptide, levitation/slow falling,
and briefly after join, teleports and knockback. Alerts go to `bedrockguard.alerts` and the
console. Auto-punish (`punish:` in config) is **off** by default.

## Commands

- `/bguard list` - Bedrock players online and their VL
- `/bguard check <player>` - Bedrock or Java, and whether GuardAC is bypassed
- `/bguard reload` - reload config.yml

## Permissions

- `bedrockguard.admin` (op) - commands, includes alerts
- `bedrockguard.alerts` (op) - see alerts
- `bedrockguard.bypass` - skip BedrockGuard checks

## Build

```
mvn package
```

Requires Java 21. Output: `target/BedrockGuard-<version>.jar`.

Author: KhangPlayMusic
