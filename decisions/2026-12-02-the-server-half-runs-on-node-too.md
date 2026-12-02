# The server half runs on Node too

2026-12-02. Sentinel's server is ClojureScript on Node (groundwork-node), and the server
half was JVM-only, so its screens couldn't be rung.

`groundwork-live-updates.node` is the same bell on Node: the same channel, payload, messages
(`changed`, `missed`) and table names, so the browser half needs nothing new. Three things the
JVM gets from groundwork-postgres it does itself:

- **the deploy**: `setup-statements` writes the folder, the very `tell.sql` (inlined at
  compile time, so the two can't drift) and groundwork-postgres's three statement triggers;
- **listening**: one connection of the app's node-postgres pool, a batch window, a reconnect
  that tells `missed`;
- **the notes**: the JVM asks Postgres's planner which tables a handler read; on Node the app's
  query function hands each statement to `note-query!`, and the tables are read from the SQL.
  A table function it can't see into makes the notes `"any"` (asked again on every change):
  over-asking, never missing a change.
