# Ephemeral Mod Delivery — Technical Specification (Launcher + Bootstrapper + Backend)

**Audience:** a developer (with Claude Pro) who will build the launcher, the in-memory
bootstrapper, and the small backend. This person does **not** have — and does **not need** — the
source code or the real `.jar` of the game mod this is being built for. Everything here is
mod-agnostic. Build and test everything against the **decoy mod** shipped alongside this spec
(`decoy-mod/`), which has the same *shape* as the real mod but none of its content.

**Status:** the single hardest mechanism (loading an encrypted jar's classes **and** assets from
RAM, with the plaintext never written to disk) has already been prototyped and verified — see
`reference/MemLoadPrototype.java`. Your job is to turn that proof into a production
launcher + bootstrapper + backend, and to solve the one open hard problem (registering the mod's
Mixins and accessWidener early enough — explained in §4).

---

## 1. Goal, in one paragraph

On Minecraft **Bedrock**, a player can join a server with an add-on applied and the content is used
on their client for the duration of the session without them having to download/install the add-on
themselves. We want the closest achievable equivalent on **Minecraft Java**: an invited player runs
our launcher, the mod is loaded into their game **from memory only** for that session, and when they
quit there is **no reusable `.jar` of the mod left on their disk** — only an encrypted blob that is
useless without a key our server hands out per session. This is an IP-protection measure for a
private RPG server: the owner invites players they don't want casually copying the mod.

## 2. The honest ceiling (read this first — it shapes every decision)

On Java, **the client executes the mod** (rendering, animation, models, textures, camera, Mixins —
all of it runs on the player's machine). Anything that runs on the client can, with enough effort,
be recovered from memory and decompiled. So the realistic target is **not** "impossible to copy" —
it is **"expensive and annoying enough that an invited player won't bother."** We achieve that by:

- never giving them a plaintext `.jar` on disk (in-memory load),
- encrypting the blob with a key delivered per session by the owner's server,
- gating that key behind an allowlist (only invited players get it),
- backstopping all of it with a **server-side lock already built into the mod** (the mod refuses
  to function unless it is running against the owner's own dedicated server — a hardware/host
  fingerprint check). So even a full memory-dumped copy is inert off the owner's host.

Defense in depth: four independent barriers (allowlist → key → in-RAM load → server lock). A
determined attacker who defeats one still hits the next.

## 3. Target environment (exact, non-secret)

The real mod and our test decoy both target this stack. Match it exactly:

| Thing | Value |
|---|---|
| Minecraft | `1.21.1` |
| Mod loader | Fabric Loader `0.19.5` |
| Fabric API | `0.116.11+1.21.1` |
| GeckoLib (animation lib the mod depends on) | `software.bernie.geckolib:geckolib-fabric-1.21.1:4.8.4` (Maven: `https://dl.cloudsmith.io/public/geckolib3/geckolib/maven/`) |
| Java | 21 (toolchain) |
| Loom (build only) | `fabric-loom 1.10-SNAPSHOT` |
| Mixin runtime (forced by the real profile) | `sponge-mixin 0.17.4+mixin.0.8.7`, `mixinextras-fabric 0.5.5`, `asm 9.10.1` |

**Shape of the real mod** (so you size the decoy / tests realistically — none of this is content):
~35 MB jar; **40 Mixin classes** (≈14 common + ≈26 client) in one `*.mixins.json`; **1
accessWidener** (`v2 named`, a handful of vanilla field/method entries); depends on GeckoLib;
`environment: "*"`; entrypoints `main` + `client`; the bulk of the bytes are assets (large
animation JSONs, textures, sounds), **not** classes. The decoy reproduces all of these traits.

## 4. The critical Fabric Loader internals (verified by reading loader 0.19.5 source)

This is the part that makes or breaks the bootstrapper, so it is spelled out precisely.

### 4.1 Knot's classloader is a `URLClassLoader` you can feed from RAM

Fabric's `KnotClassLoader` wraps a private `DynamicURLClassLoader extends URLClassLoader`. The
public path to add code is:

```
FabricLauncher.addToClassPath(path, allowedPrefixes...)
  -> KnotClassDelegate.addCodeSource(path)
     -> classLoader.addUrlFwd(url)
        -> urlLoader.addURL(url)      // plain URLClassLoader.addURL
```

Classes are then read via `KnotClassDelegate.getRawClassBytes(name)` which does
`url.openStream()` on whatever URL resolves the resource, and resources/assets are read via the
same loader's `getResource`/`getResourceAsStream`. **Consequence:** if we register a *custom
`URL` with an in-memory `URLStreamHandler`* (e.g. scheme `anlmem:/...`) that serves bytes out of a
decrypted-in-RAM map, both the mod's **classes and its assets** load normally and the plaintext
never touches the disk. This is exactly what `reference/MemLoadPrototype.java` proves with a plain
`URLClassLoader` + AES-GCM. The production step is to feed that same in-memory URL into *Knot's*
loader instead of a throwaway one.

### 4.2 The ordering problem (THE hard part)

`Knot.init()` runs in this order (verified):

```
1. build classpath from java.class.path
2. create KnotClassLoader
3. loader.load(); loader.freeze()         // mod discovery happens here, then is FROZEN
4. loader.loadClassTweakers()             // accessWideners are read here
5. FabricMixinBootstrap.init(...)         // Mixin configs are collected here
6. finishMixinBootstrapping()
7. classLoader.initializeTransformers()   // the Mixin/AW transformer goes live
8. provider.unlockClassPath()
9. invokeEntrypoints("preLaunch", ...)    // <-- earliest third-party entrypoint
```

So a mod loaded *at* `preLaunch` (step 9) is **too late** to contribute Mixins (step 5) or an
accessWidener (step 4): the transformer is already built and vanilla classes it targets may already
be loaded. A simple "add my jar during preLaunch" works for plain code+assets but **will not apply
the 40 Mixins or the accessWidener**, which the real mod needs for its rendering/camera.

**This is the problem to solve.** There are two viable strategies — pick one, prototype both against
the decoy if unsure:

- **Strategy A — stage0 in Jar-in-Jar, hook before step 3/4/5.** Ship a tiny stub mod normally
  (so Fabric discovers it before freeze). The stub, during the *earliest* hook it can get, (a) pulls
  the blob, (b) decrypts to RAM, (c) adds the in-memory code source to Knot, (d) programmatically
  registers the mod's Mixin configs via `Mixins.addConfiguration("decoy.mixins.json")` **before**
  `FabricMixinBootstrap.init` finishes, and (e) applies the accessWidener. This is the approach the
  **Essential Loader** uses in production (it also uses the `preLaunch` entrypoint but reaches into
  loader internals to inject earlier and to synthesize fake `ModContainer` metadata so the mod shows
  up normally). Study Essential Loader's `docs/stages.md` and `docs/platforms.md` for the pattern
  (note: its license is GPL-3 + extra terms — read before copying code; reimplement, don't lift).
- **Strategy B — custom entrypoint/tweaker or a loader plugin.** Fabric's supported transformation
  entrypoint is Mixins; a `fabric-loader`-level language-adapter or a pre-main agent can run before
  Knot. A Java agent (`-javaagent`) attached by the launcher runs before *everything*, which is the
  most reliable injection point and avoids fighting loader internals — at the cost of writing an
  agent. **Recommended to prototype this first:** the launcher controls the JVM command line anyway
  (it's our launcher), so adding `-javaagent:bootstrap-agent.jar` and a
  `-Danlmem.blobKey=...` (or better, feeding the key over a local pipe, not argv) is clean and
  version-robust.

`Mixins.addConfiguration(String)` exists in the shipped sponge-mixin (confirmed in
`0.17.4+mixin.0.8.7`) and is the API used by late-registration tools. The open question to resolve
empirically with the decoy: **can we call it early enough that the config is selected in the same
environment pass** (before `checkSelect`/`selectConfigs` runs), and do the targeted vanilla classes
get transformed. The decoy's Mixins target `TitleScreen` and `MinecraftServer`, which are loaded
*after* `preLaunch`, giving you a clear pass/fail signal (see §7).

### 4.3 Metadata / ModMenu (cosmetic, do last)

If you want the mod to appear as a normal entry (and for its `main`/`client` entrypoints to fire),
you must synthesize a `ModContainer` via loader internals (Essential's "Fake Mod" step). This is
optional and the mod can run via Mixins alone if entrypoints are invoked manually. Treat as a late
milestone.

## 5. The three components to build

### 5.1 Backend (owner-run — you write the software, the owner deploys it with real secrets)

A small HTTP service (any stack; Node/Go/Python all fine). **You never see real keys or the real
jar** — the owner generates those and runs the packaging tool (§6) and the deployment themselves.
You build and test it with dummy keys and the decoy blob.

Endpoints (TLS required in production):

```
POST /session
  body: { "invite": "<invite code>", "username": "<mc username>", "launcherVersion": "..." }
  -> 200 { "sessionId": "...", "keyToken": "<opaque>", "expiresAt": <unix>,
           "blobUrl": "https://.../anl-<ver>.anlpack", "blobSha256": "...",
           "modVersion": "1.0.1", "mcVersion": "1.21.1" }
  -> 403 if invite not on the allowlist / expired / already consumed per policy

GET /key?session=<sessionId>&keyToken=<opaque>
  -> 200 { "alg": "AES-256-GCM", "key": "<base64 32 bytes>" }   // the only real secret in flight
  -> 403/410 after expiry; rate-limited; single-fetch-per-session recommended
```

- **Allowlist (Phase 1) = invite codes.** A table of `{code, label, active, maxUses, uses}`. No
  Microsoft/Mojang dependency at all. This is what the owner wants for the first private playtest.
- The **blob is public-safe** (it's encrypted) and can sit on any static host/CDN; only `/key`
  guards the secret. Keep the key response short-lived and ideally one-shot per session.
- Leave a clean seam to later swap the invite check for real Minecraft-identity verification
  (Mojang `hasJoined` / Microsoft account) once the owner has Microsoft API approval. Don't build
  that now.

### 5.2 Launcher (what the invited player runs)

**Do not write a Minecraft launcher from scratch.** Fork/stand on an existing open-source one
(e.g. HeliosLauncher, or use a launcher library) and keep *your* custom code small:

1. Ask the player for their **invite code** and **username**.
2. `POST /session`, then `GET /key`. Download the blob from `blobUrl`, verify `blobSha256`.
3. Launch the normal Minecraft 1.21.1 + Fabric Loader 0.19.5 client, adding:
   - the bootstrapper injection (`-javaagent:bootstrap.jar`, Strategy B — recommended), and
   - the decryption key delivered to the bootstrapper **without putting it in `argv`** (argv is
     world-readable via `jps -v` / `/proc`). Use a localhost loopback socket, a stdin pipe, or an
     env var the agent reads then clears. (Fabric already scrubs `--accessToken`/`--clientId` from
     `getLaunchArguments(true)`, but your key isn't in that set — don't rely on argv at all.)
   - the blob bytes handed to the bootstrapper the same private way (or a path to the on-disk
     *encrypted* blob, which is fine to write — only the plaintext must never hit disk).
4. **Phase 1 server auth:** run the game server in **offline-mode** for the private test, gated by
   the vanilla server whitelist (by username) + our invite allowlist. This means the launcher needs
   **no Microsoft/Mojang auth** to let players join — a big scope saver for the first playtest.
   (Online-mode + real accounts is the later upgrade, tied to Microsoft approval.)
5. On exit, ensure no plaintext mod artifacts remain (the design guarantees this; verify it).

### 5.3 Bootstrapper (the in-RAM loader — the core deliverable)

Delivered as a Java agent (Strategy B) or a JiJ stub (Strategy A). Responsibilities:

1. Receive the AES-256-GCM key + encrypted blob privately from the launcher.
2. Decrypt the blob **into a `Map<String, byte[]>`** in memory (entry name -> bytes). Never write
   plaintext to disk.
3. Register a custom `URLStreamHandler` (scheme e.g. `anlmem`) serving those bytes, and add its
   base URL to Knot's classloader (`addToClassPath` / `addUrlFwd`), so classes **and** assets load
   from RAM. (`reference/MemLoadPrototype.java` is the verified core of this step.)
4. Register the mod's Mixin config(s) and accessWidener early enough to take effect (§4.2 — the
   real work).
5. (Optional, late) synthesize `ModContainer` metadata + invoke `main`/`client` entrypoints.
6. Zero the key material in memory after use where practical.

## 6. The blob format (`.anlpack`) — so the owner's packaging tool and your bootstrapper agree

Simple, versioned, authenticated:

```
offset 0: magic   "ANLP"            (4 bytes)
offset 4: version 0x01              (1 byte)
offset 5: iv                        (12 bytes, random per build/session)
offset 17: ciphertext || GCM tag    (AES-256-GCM over the raw mod .jar bytes)
```

- AES-256-GCM, 32-byte key, 12-byte IV, 128-bit tag. Key is **never** stored with the blob.
- The plaintext is the ordinary Fabric mod `.jar` (a zip). The bootstrapper unzips it in RAM after
  decrypt. (Optionally the plaintext can itself be `{ jar + a small JSON manifest }`; start with
  just the jar.)
- The **owner** runs the packaging tool (takes the real jar + a key → writes the `.anlpack`). You
  provide the tool; the owner provides the jar and key. For your own testing, run it on the decoy
  jar with a throwaway key.

A reference packager + unpackager is embedded in `reference/MemLoadPrototype.java` (the AES-GCM
encrypt/decrypt + in-RAM zip indexing are exactly these steps).

## 7. The decoy mod (`decoy-mod/`) — develop and test against THIS, never the real mod

It is a complete, buildable Fabric mod that mirrors the real mod's structure with zero real content:

- `fabric.mod.json`: id `decoy`, `environment "*"`, `main` + `client` entrypoints, one
  `decoy.mixins.json`, one `decoy.accesswidener`, depends on GeckoLib.
- `decoy.accesswidener` (v2 named): widens a vanilla field so you can *observe* that the AW took
  effect.
- `decoy.mixins.json`: a **common** mixin into `MinecraftServer` and a **client** mixin into
  `TitleScreen`. Both just log a clearly-identifiable line when they run.
- A Gradle task generates **~35 MB of dummy assets** into the built jar (to exercise large in-RAM
  loading and memory behavior realistically) — so the source tree stays tiny but the jar is fat
  like the real one.
- Build it with `./gradlew build` (copy the `gradlew`/`gradle/` wrapper from the real project, or
  use a local Gradle 8.12). Output: `build/libs/decoy-1.0.0.jar`.

**Pass/fail signals when testing the bootstrapper** (because `TitleScreen`/`MinecraftServer` load
*after* `preLaunch`):

| What you see | Meaning |
|---|---|
| `[DECOY] main entrypoint ran` | mod code loaded from RAM + entrypoint invoked |
| `[DECOY] client entrypoint ran` | client entrypoint invoked |
| `[DECOY MIXIN] TitleScreen init` on the title screen | **client Mixin registered early enough — the hard part works** |
| `[DECOY MIXIN] MinecraftServer` line | common Mixin works |
| `[DECOY] accessWidener probe = OK` | accessWidener applied |
| a dragon-sized (~35 MB) asset map loaded with no disk write | in-RAM asset path works at scale |
| **no `decoy-1.0.0.jar` anywhere under `.minecraft/mods` or temp** | the ephemeral property holds |

If all of the above pass on the decoy, the same bootstrapper will carry the real mod — the owner
does the final integration run themselves (§8).

## 8. Who holds what (security boundary — do not cross it)

| Asset | Who | Notes |
|---|---|---|
| Launcher / bootstrapper / backend **source** | you (the builder) | all mod-agnostic |
| Decoy mod | you | for all your dev + testing |
| **Real mod `.jar`** | owner only | never sent to you |
| **AES master key / per-session keys** | owner only | generated + held on the owner's backend |
| **Backend deployment with real secrets + the real allowlist** | owner only | you deliver the software; the owner runs it with real values |
| **Final integration test (real jar loads + dragons render)** | owner | owner points the finished bootstrapper at the real jar in their own dev env |

You should never need to ask for the real jar or a real key. If a test seems to require it, it can
be reproduced on the decoy — raise it with the owner instead of requesting the real asset.

## 9. Suggested build order (milestones)

1. **M0 — reproduce the proof.** Compile and run `reference/MemLoadPrototype.java`; confirm classes
   + assets load from an AES-GCM blob with no disk write. (~1 hour; it already works.)
2. **M1 — decoy builds.** Build `decoy-mod/` to `decoy-1.0.0.jar`; confirm it runs normally when
   dropped in `mods/` (sanity: the decoy itself is a valid mod).
3. **M2 — packager + backend skeleton.** `.anlpack` encrypt/decrypt tool; backend `/session` +
   `/key` with an invite-code allowlist and dummy keys; launcher fetches key + blob.
4. **M3 — in-RAM load into Knot (no Mixins yet).** Bootstrapper (start with `-javaagent`) decrypts
   to RAM, serves via `anlmem` URL, adds to Knot's classpath; decoy `main`/`client` entrypoints
   fire; assets readable. (Expect: entrypoint + asset signals pass; Mixin signals still fail.)
5. **M4 — early Mixin + accessWidener registration (the hard part).** Make
   `[DECOY MIXIN] TitleScreen init` and the accessWidener probe pass. Resolve Strategy A vs B here.
6. **M5 — scale + JiJ + metadata.** 35 MB asset map; a Jar-in-Jar nested dependency inside the
   blob; synthesize `ModContainer`; verify no plaintext on disk; memory cleanup.
7. **M6 — hardening.** Key over loopback/pipe (not argv); one-shot key per session; blob integrity
   (SHA-256 + GCM tag) enforced; graceful failure (never crash the client).
8. **Owner does the final run** against the real jar + the real server lock.

## 10. Known risks / honest notes

- **Loader-internals fragility (Strategy A):** reaching into `fabric-loader` internals breaks on
  loader updates. This is why Strategy B (`-javaagent`, which the launcher controls) is recommended
  as the primary — it depends far less on loader internals.
- **Memory:** ~35 MB plaintext + the decrypted map live in RAM; fine on any real machine, but the
  blob/plaintext buffers should be released promptly.
- **Not unbreakable:** a determined attacker can dump the JVM heap and reconstruct the jar. The
  server-side lock (owner's mod refuses to run off their host) is the backstop; the goal is raising
  cost, per §2.
- **Microsoft approval is deferred, not skipped:** Phase 1 (offline-mode + invite codes) needs no
  Microsoft API access. Real online-mode identity verification is a later upgrade.

---

*Build and validate everything against the decoy. The real mod stays with its owner.*
