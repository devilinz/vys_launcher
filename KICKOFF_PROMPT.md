# Kickoff prompt (paste into the builder's Claude)

> I'm building three pieces of mod-agnostic tooling for a private Minecraft Java server, described
> fully in the attached `SPEC.md`. Please read `SPEC.md`, `README.md`, `reference/MemLoadPrototype.java`,
> and the `decoy-mod/` project in this folder before writing anything.
>
> Context you must respect:
> - I do **not** have the real mod's source or `.jar`, and I don't need it. I build and test
>   everything against the included **decoy mod**. Never ask me for the real jar or the real
>   encryption keys — those stay with the server owner, who does the final integration run.
> - Target stack is fixed (SPEC.md §3): Minecraft 1.21.1, Fabric Loader 0.19.5, Fabric API
>   0.116.11+1.21.1, GeckoLib 4.8.4, Java 21.
> - The goal and the honest limits are in SPEC.md §1–2. The point is raising copy-cost, not
>   achieving the impossible.
>
> Start with milestone **M0**: compile and run `reference/MemLoadPrototype.java` on a plain JDK 21
> against a throwaway jar, and confirm the "loaded from RAM, no disk write" output. Then plan M1–M6
> (SPEC.md §9) and tell me which of Strategy A (loader-internals stub) vs Strategy B (`-javaagent`)
> you recommend for the early Mixin/accessWidener registration (SPEC.md §4.2), and why.
>
> The single hardest problem is §4.2: getting the mod's Mixin configs and accessWidener registered
> early enough in `Knot.init()` to actually transform vanilla classes. The decoy's `TitleScreenMixin`
> and `MinecraftServerMixin` + accessWidener probe are the pass/fail signals (SPEC.md §7). Treat
> making those lines print — with the decoy jar loaded from an encrypted in-RAM blob, not from
> `mods/` — as the definition of success for the bootstrapper.
>
> Don't build a Minecraft launcher from scratch; fork an existing open-source one and keep the
> custom code to: invite-code auth, blob fetch + decrypt, and bootstrapper injection (SPEC.md §5.2).
> For the first playtest the server runs in offline-mode with invite codes, so no Microsoft/Mojang
> auth is needed yet.
