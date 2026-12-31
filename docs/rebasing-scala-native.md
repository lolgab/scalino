# Moving to a newer Scala Native

Scalino builds Scala Native from source: `vendor/scala-native` is upstream `main` at
`SCALA_NATIVE_REF` (`versions.env`) plus `patches/scala-native-*.patch`. `build/01a-publish-scala-native.sh`
runs Scala Native's own sbt build and publishes every module the toolchain uses to `~/.ivy2/local` under
`SCALA_NATIVE_VERSION`; `build/01-fetch-deps.sh` resolves them from there. No released Scala Native jar is
involved.

## The patch series

The patches up to `unit-tests` are split by area, with disjoint file sets, so they are independent of each other; `shared-libraries` goes on top of them:

| patch | contents |
| --- | --- |
| `selfhost` | the few `nscplugin` hunks that only compile against scalino's self-hosted dotc; `01a` reverts it while sbt runs |
| `nscplugin-tagging` | SMI / pointer tagging, enum-with-explicit-nulls |
| `javalib` | SMI boxes, the glob of `Files.newDirectoryStream`, ... |
| `nir-util`, `interflow`, `codegen`, `linker`, `build-tools` | the `tools`/`nir`/`util` modules: escape analysis, SMI/pointer tagging, lower cache, incremental builds, link-time pruning, PGO |
| `runtime-scala` | `nativelib` Scala code: `SmiBox`, tagged references |
| `gc-immix-commix` | Immix/Commix: evacuation, parallel stop-the-world phases, generational minors, shared recycle pool |
| `clib-posixlib-windowslib` | Cosmopolitan libc bindings, write barriers on C atomics |
| `gc-shared-and-runtime-c` | trampoline (aarch64 resume via sigreturn), PtrTag RTTI table, Cosmopolitan runtime |
| `docs` | `gc-safepoint-trampoline.md` |
| `lldb-formatter` | `ScalaNativeLLDBFormatter.py` for `scalino debug` |
| `unit-tests` | tests of the patched behaviour that run in Scala Native's own suite |
| `shared-libraries` | `--native-target dynamic`: library constructor, exports, host-safe signal handling |

## Bumping `SCALA_NATIVE_REF`

Replaying 80-odd stacked patches one by one re-resolves the same conflicts every time upstream moves code, so
do one merge instead:

1. Clone Scala Native (full history). Make a branch `base` at the old upstream commit and apply the series
   to it, one commit, leaving out the patches upstream has merged since; make `new-base` at the new
   upstream commit, plus a merge of any open upstream PR we carry (`git fetch origin pull/N/head`).
2. `git checkout -b merged new-base && git merge --no-commit <patched branch>`, resolve the conflicts once.
   Where upstream moved code (it moved Immix/Commix shared code to `gc/immix_commix/` once), port the
   patched behaviour to the new place instead of keeping the old file.
3. Build with `sbt` (revert the `selfhost` patch first, as `01a` does) and fix what 3.x/Scala Native changed.
4. `build/tools/regen-scala-native-patches.py <clone> new-base merged patches` rewrites the series and checks
   that applying it to `new-base` gives exactly `merged`. It deletes every `scala-native-*.patch` first. If
   `new-base` carries open upstream PRs, write them as `patches/scala-native-0000-upstream-<prs>.patch` with
   `git diff --binary --no-renames <new upstream commit> new-base`; `build/00b-setup-vendor.sh` applies the series in name order.
5. Bump `SCALA_NATIVE_REF`/`SCALA_NATIVE_VERSION` (`project/ScalaNativeBuildInfo.scala`'s `baseVersion`) in
   `versions.env`, and the values in `build/selfhost/ScalaNativeBuildInfo.scala`.

Check each patched area against upstream before keeping it. Upstream has already absorbed several of our changes
(the x86_64 trampoline red-zone fix, `Path.toUri`, `Arrays.fill`, the growth-deferral constants, the
`Files` probes, interior-pointer conservative marking, the shared yieldpoint trap page, the inline module-load
fast path, the connect `SO_ERROR` check, the `\e` regex escape, the zip file system provider and provider routing in `java.nio.file` (#5822,
#5825), lock-free thread admission (#5834), returning free heap memory to the OS (#5896), inline allocation (#5876),
the dispatch-target caches of the analysis (#5871), ...).

The zip provider is upstream's now, and Scala Native loads it only when the link config asks for it:
`src/LinkDriver.scala` enables it with `withServiceProviders` for every program scalino links.

Object headers and locking are upstream's (class references relative to `__scalanative_class_base`, #5689;
lightweight locking, #5707; one 64-bit header word, #5751). Scalino adds only what its own features need:
evacuation marks a moved object with the low header bits `0b11` (`Object_IsForwarded`), objects whose address
is their identity (hash codes, inflated monitors) are pinned with `GC.noteIdentityHash`, and the instances of
captureless lambdas are in the class base, since they are allocated statically.

## Binary compatibility with libraries built for released Scala Native

The link name of an extern (`@name`) is part of its NIR global, so renaming one that already exists in a
release breaks every library compiled against that release: "Unknown extern symbol
scala.scalanative.posix.sys.socket$.socket". Upstream keeps such renames linkable with `externRedirect`
(#5190) and checks the NIR externs against the previous releases in its build (#5191), so scalino carries no
patch for it. After bumping `SCALA_NATIVE_REF`, run `tests/native-compat/run.sh`.
