# new-special-swords (TLSS Season 3 — Fabric 1.21.11)

Server-side Fabric 1.21.11 (Java 21, Official Mojang Mappings) mod implementing three high-performance PvP swords for TLSS Season 3:

- **Dash Sword** (`customswords:dash`): Sneak + Right-Click for an 8-block omnidirectional diagonal dash using server-tracked WASD input (`ServerPlayer#getLastClientInput`), 20s cooldown, fall protection.
- **Strike Sword** (`customswords:strike`): 10% proc on melee hit for a visual lightning bolt + 2 hearts fixed true damage (`customswords:strike` + all 8 bypass tags), 15s cooldown.
- **Void Sword** (`customswords:void`): 10% proc on melee hit for 5s Darkness, 15s cooldown.

## Key Features
- **75 XP Level Forging Gate:** Atomic enforcement in `SlotMixin`, `ResultSlotMixin`, and `CraftingMenuMixin` (blocks pickup and shift-click under 75 levels, charges exactly once per craft), plus `CrafterBlockMixin` blocking redstone auto-crafters.
- **OPAC All-Claims Blocking:** `OpacClaimBridge` blocks activation, mid-dash border crossing, Strike hits, and Void hits inside all Open Parties and Claims chunks (own, ally, enemy, admin). Defaults to fail-closed when OPAC is installed and a binding/runtime error occurs.
- **Config File:** Auto-generated at `config/customswords.json` on first boot.
- **Integration Seams:** Exposes `fr.customswords.CombatStateAPI` (cleared on death) and `fr.customswords.OpacClaimBridge#isAvailable()` / `isClaimed(ServerLevel, BlockPos)` for `rank-and-kits-system-mod` and future Combat Gems.
- **Zero-Asset Vanilla Clients:** Uses `minecraft:netherite_sword` with data components and per-player EN/FR message resolution via `LangHelper`.

## Build
Pushes to `main` compile automatically via `.github/workflows/build.yml` (Temurin Java 21 + Gradle 9.2.1).
For local builds with Gradle 9.2.1 and Java 21 installed:
gradle build
Output JAR: `build/libs/new-special-swords-2.0.0.jar`.

## First-Boot Verification Notes
1. Check server logs for `[CustomSwords] OPAC claim bridge bound:` and verify no Mixin skip warnings for `CrafterBlockMixin`.
2. Confirm forging at 74 vs. 75 XP levels (click, shift-click, and auto-crafter).
3. Test all 8 WASD dash directions for equal horizontal displacement (~8 blocks) and claim-border stops.
