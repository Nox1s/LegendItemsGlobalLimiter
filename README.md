# LegendItemsGlobalLimiter 1.0.5

Paper plugin for configurable global item limits. Java 25 / Paper API 26.3 (as configured by this project).

## Build

```powershell
gradle clean build
```

Output: `build/libs/LegendItemsGlobalLimiter-1.0.5.jar`.

## Installation

1. Put the JAR in `plugins/`.
2. Start the server and edit `plugins/LegendItemsGlobalLimiter/config.yml`.
3. Restart the server or run `/ligl reload`.

## Commands and permissions

- `/ligl status` — show observed counts.
- `/ligl reconcile` — recount accessible locations and suppress excess **tagged new** items only.
- `/ligl reload` — reload configuration.
- `legenditemsgloballimiter.admin` — command access (OP by default).
- `legenditemsgloballimiter.bypass` — bypass craft/creative acquisition checks (OP by default).

## Legacy and new item policy

- Items without the plugin's persistent-data marker are treated as legacy. Reconciliation never removes or edits them.
- Items created by supported crafting and Creative-clone events are marked with a persistent-data marker. The marker is invisible and does not change the item's name, lore, enchantments, durability, or normal use; it is retained so the plugin can distinguish provenance.
- If a configured material exceeds its limit, reconciliation removes only marked items, reducing stacks where possible. Untagged legacy items are never modified.
- Online players are counted exactly once: their inventories, ender chests and cursors are scanned explicitly, and player entities are excluded from the loaded-chunk entity pass. The same exclusion is applied during suppression.
- If the scanner cannot remove enough tagged items to resolve an excess, it logs the unresolved amount instead of touching protected items.
- Example: if startup sees 9 unmarked items with a limit of 6, all 9 are preserved. Further supported creation is blocked. The plugin does not guess which of those 9 items should be deleted.
- If there are 4 legacy items with a limit of 6, up to 2 newly crafted/Creative-created items can be admitted. Any marked excess is eligible for suppression.
- Shift-click crafting for limited materials is blocked because one click may craft an uncertain number of outputs.

## Scope and limitations

The scanner covers online player inventories and ender chests, inventories in loaded chunks, inventory-holding entities, dropped item entities, item frames, armor stands, and nested shulker-box contents. It does not force-load chunks and does not parse offline player `.dat` files or unloaded region files.

Automatic marking is currently implemented for normal crafting and Creative clone events. Items issued directly by commands (`/give`), command blocks, loot systems, or third-party plugins are not universally identifiable as newly created by Bukkit events and are not automatically tagged by this version. Such integrations require explicit hooks or a plugin API. Untagged items are deliberately protected, not deleted.

SQLite (`plugins/LegendItemsGlobalLimiter/limits.db`) stores diagnostic count snapshots; it is not an item-identity ledger.
