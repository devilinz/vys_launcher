# Handoff — Ephemeral Mod Delivery (Launcher + Bootstrapper + Backend)

This folder is a **complete, self-contained handoff** for a developer who will build the launcher,
the in-memory bootstrapper, and the backend. It contains **no source code and no `.jar` of the real
mod** — and none is needed. Everything is built and tested against the included **decoy mod**.

## What's here

| Path | What it is |
|---|---|
| `SPEC.md` | **Read this first.** The full technical spec: goal, honest limits, the verified Fabric Loader internals, the hard problem and two strategies to solve it, the three components, the blob format, the API contract, the security boundary, and a milestone build order. |
| `reference/MemLoadPrototype.java` | A **verified** standalone proof (plain JDK 21, no Minecraft) that an AES-256-GCM-encrypted jar's classes **and** assets load from RAM with no disk write. This is the core mechanism of the bootstrapper. |
| `decoy-mod/` | A complete, buildable Fabric mod that mirrors the real mod's *shape* (40-style mixins → here 2, an accessWidener, GeckoLib dependency, ~35 MB of dummy assets, `main`+`client` entrypoints) with **zero real content**. Build and test the bootstrapper against this. |
| `KICKOFF_PROMPT.md` | A ready-to-paste prompt for the builder's Claude to start from. |

## The one-sentence summary

Build a launcher + in-RAM bootstrapper + invite-code backend so an invited player's game loads the
mod **from an encrypted blob in memory** (no reusable `.jar` on their disk), all tested against the
decoy — the real mod and the keys stay with the owner, who does the final integration run.

## Building the decoy

From `decoy-mod/`:

```
# copy the Gradle wrapper from the real project (or use a local Gradle 8.12):
#   gradlew, gradlew.bat, gradle/   ->  decoy-mod/
./gradlew build
# output: decoy-mod/build/libs/decoy-1.0.0.jar  (~35 MB, mostly dummy assets)
```

Sanity check: drop `decoy-1.0.0.jar` into a normal Fabric 1.21.1 `mods/` folder with Fabric API +
GeckoLib and launch — you should see `[DECOY] main entrypoint ran`, `[DECOY MIXIN] TitleScreen
init` on the title screen, and the `[DECOY] accessWidener probe = OK` line. Those are the exact
signals the bootstrapper must reproduce **without the jar being on disk**.

> The decoy mirrors a known-good build config (copied field-for-field from the real mod's working
> `build.gradle`), but build it once in your own environment to confirm — Loom's first run downloads
> and decompiles Minecraft, which can take several minutes.

## The boundary (don't cross it)

You get: this folder + the decoy. You do **not** get: the real mod jar, the encryption keys, or the
backend's real allowlist. If a test seems to need the real jar, it can be reproduced on the decoy —
raise it with the owner rather than asking for the real asset. See `SPEC.md §8`.
