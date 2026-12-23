# Folia code sample

A few classes from one of my private plugins. They run on both Paper and Folia.

- `scheduler/SchedulerUtil` - wraps the Bukkit scheduler and Folia's global, region, entity and async schedulers
- `arena/ArenaRepairManager` - saves and restores arenas chunk by chunk, each chunk on the region that owns it
- `lag/LagDiagnostics` - collects data from different regions with futures and builds a lag report
- `listener/VoidProtectionListener` - async teleport to spawn when a player falls into the void

Just the classes, so it won't build into a jar on its own.
